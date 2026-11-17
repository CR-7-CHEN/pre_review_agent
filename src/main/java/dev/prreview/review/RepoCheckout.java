package dev.prreview.review;

import dev.prreview.finding.ChangedFile;
import dev.prreview.workspace.SafeFiles;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.diff.*;
import org.eclipse.jgit.patch.FileHeader;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.*;
import org.eclipse.jgit.transport.*;
import java.nio.file.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class RepoCheckout implements ReviewSource {
    private final Path directory, code;
    private final Git git;
    public final Map<String,String> skipped=new LinkedHashMap<>();
    private final Set<ObjectId> protectedObjects=new HashSet<>();
    public RepoCheckout(Policy policy,Pull pull,String base,String token)throws Exception {
        Files.createDirectories(policy.data.resolve("checkouts"));
        directory=Files.createTempDirectory(policy.data.resolve("checkouts"),"review-");
        code=Files.createDirectory(directory.resolve("code"));
        Git opened=null;
        try {
            opened=Git.init().setBare(true).setDirectory(directory.resolve("objects.git").toFile()).call();
            opened.fetch().setRemote("https://github.com/"+pull.repository()+".git")
                .setCredentialsProvider(new UsernamePasswordCredentialsProvider("x-access-token",token))
                .setRefSpecs(new RefSpec("+refs/pull/"+pull.number()+"/head:refs/review/head"), new RefSpec("+"+base+":refs/review/base"))
                .setTimeout(60).call();
            if(!opened.getRepository().resolve("refs/review/head").name().equals(pull.head()))throw new StalePull();
            git=opened;
        } catch(Exception e) { if(opened!=null)opened.close();remove(directory);throw e; }
    }
    RepoCheckout(Path directory,Git git) throws IOException {
        this.directory=directory;this.git=git;code=Files.createDirectories(directory.resolve("code"));
    }
    public Path root(){return code;}
    public Map<String,String> skipped(){return Collections.unmodifiableMap(skipped);}
    public String mergeBase(String base,String head)throws IOException {
        try(RevWalk walk=new RevWalk(git.getRepository())) {
            walk.setRevFilter(RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(ObjectId.fromString(base)));
            walk.markStart(walk.parseCommit(ObjectId.fromString(head)));
            RevCommit merge=walk.next();if(merge==null)throw new IOException("无共同提交");
            return merge.name();
        }
    }
    public boolean ancestor(String old,String head) {
        if(old==null)return false;
        try(RevWalk walk=new RevWalk(git.getRepository())) {
            return walk.isMergedInto(walk.parseCommit(ObjectId.fromString(old)),walk.parseCommit(ObjectId.fromString(head)));
        }catch(IOException|IllegalArgumentException e){return false;}
    }
    public List<ChangedFile> diff(String base,String head,int maxChars)throws IOException {
        Repository repo=git.getRepository();
        protect(base);protect(head);
        List<ChangedFile> files=new ArrayList<>();
        try(RevWalk walk=new RevWalk(repo);DiffFormatter scan=new DiffFormatter(OutputStream.nullOutputStream())) {
            scan.setRepository(repo);scan.setDetectRenames(false);
            for(DiffEntry entry:scan.scan(walk.parseCommit(ObjectId.fromString(base)).getTree(),walk.parseCommit(ObjectId.fromString(head)).getTree())) {
                String path=entry.getChangeType()==DiffEntry.ChangeType.DELETE?entry.getOldPath():entry.getNewPath();
                String status=switch(entry.getChangeType()){case ADD->"added";case DELETE->"removed";default->"modified";};
                if(SafeFiles.sensitive(path)||SafeFiles.sensitive(entry.getOldPath())) {
                    files.add(new ChangedFile(path,status,"",0,0));continue;
                }
                if(protectedObjects.contains(entry.getOldId().toObjectId())||protectedObjects.contains(entry.getNewId().toObjectId())) {
                    skipped.put(path,"内容与敏感文件相同，不读取");files.add(new ChangedFile(path,status,"",0,0));continue;
                }
                if(SafeFiles.excluded(path)||
                    entry.getNewMode()==FileMode.SYMLINK||entry.getOldMode()==FileMode.SYMLINK||
                    entry.getNewMode()==FileMode.GITLINK||entry.getOldMode()==FileMode.GITLINK) {
                    skipped.put(path,"依赖、生成文件或符号链接");files.add(new ChangedFile(path,status,"",0,0));continue;
                }
                if(large(repo,entry.getNewId())||large(repo,entry.getOldId())) {
                    skipped.put(path,"文件超过 2 MiB");files.add(new ChangedFile(path,status,"",0,0));continue;
                }
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                try(DiffFormatter formatter=new DiffFormatter(out)) {
                    formatter.setRepository(repo);
                    FileHeader header=formatter.toFileHeader(entry);
                    if(header.getPatchType()!=FileHeader.PatchType.UNIFIED){skipped.put(path,"二进制文件");files.add(new ChangedFile(path,status,"",0,0));continue;}
                    formatter.format(header);
                    String patch=out.toString(StandardCharsets.UTF_8);
                    int additions=0,deletions=0;
                    for(Edit edit:header.toEditList()){additions+=edit.getLengthB();deletions+=edit.getLengthA();}
                    if(patch.length()>maxChars) {
                        int end=patch.lastIndexOf('\n',maxChars);patch=patch.substring(0,Math.max(0,end))+"\n[DIFF_TRUNCATED]\n";
                        skipped.put(path,"diff 已截断");
                    }
                    files.add(new ChangedFile(path,status,patch,additions,deletions));
                }
            }
        }
        return files;
    }
    private boolean large(Repository repo,AbbreviatedObjectId id)throws IOException {
        return id!=null&&!id.toObjectId().equals(ObjectId.zeroId())&&repo.open(id.toObjectId()).getSize()>2*1024*1024;
    }
    private void protect(String commit)throws IOException {
        try(RevWalk walk=new RevWalk(git.getRepository());TreeWalk tree=new TreeWalk(git.getRepository())) {
            tree.addTree(walk.parseCommit(ObjectId.fromString(commit)).getTree());tree.setRecursive(true);
            while(tree.next())if(SafeFiles.sensitive(tree.getPathString()))protectedObjects.add(tree.getObjectId(0).copy());
        }
    }
    public void export(String head)throws IOException {
        protect(head);
        Repository repo=git.getRepository();
        long total=0;
        try(RevWalk walk=new RevWalk(repo);TreeWalk tree=new TreeWalk(repo)) {
            tree.addTree(walk.parseCommit(ObjectId.fromString(head)).getTree());tree.setRecursive(true);
            while(tree.next()) {
                String path=tree.getPathString();
                if(SafeFiles.sensitive(path)||SafeFiles.excluded(path))continue;
                if(protectedObjects.contains(tree.getObjectId(0))){skipped.put(path,"内容与敏感文件相同，不读取");continue;}
                if(!tree.getFileMode(0).equals(FileMode.REGULAR_FILE)&&!tree.getFileMode(0).equals(FileMode.EXECUTABLE_FILE)){skipped.put(path,"非普通文件");continue;}
                ObjectLoader object=repo.open(tree.getObjectId(0));
                if(object.getSize()>2*1024*1024||total+object.getSize()>100*1024*1024){skipped.put(path,"检出容量上限");continue;}
                byte[] bytes=object.getBytes();
                if(RawText.isBinary(bytes)){skipped.put(path,"二进制文件");continue;}
                Path destination=code.resolve(path).normalize();
                if(!destination.startsWith(code)||path.contains("\\")||path.contains(":")){skipped.put(path,"不安全路径");continue;}
                Files.createDirectories(destination.getParent());Files.write(destination,bytes);total+=bytes.length;
            }
        }
    }
    public void close()throws IOException{git.close();remove(directory);}
    public static void cleanStale(Path data)throws IOException {
        Path root=data.resolve("checkouts").toAbsolutePath().normalize();
        if(!Files.exists(root))return;
        if(Files.isSymbolicLink(root))throw new IOException("检出目录不允许符号链接");
        try(var paths=Files.newDirectoryStream(root,"review-*")) {
            for(Path path:paths) {
                if(Files.isSymbolicLink(path)) {Files.delete(path);continue;}
                if(!path.toRealPath().startsWith(root.toRealPath()))throw new IOException("检出路径越界");
                remove(path);
            }
        }
    }
    private static void remove(Path path)throws IOException {
        try(var paths=Files.walk(path)){for(Path item:paths.sorted(Comparator.reverseOrder()).toList()) {
            if(!Files.isSymbolicLink(item)&&Files.getFileAttributeView(item,java.nio.file.attribute.DosFileAttributeView.class)!=null)
                Files.setAttribute(item,"dos:readonly",false,LinkOption.NOFOLLOW_LINKS);
            Files.deleteIfExists(item);
        }}
    }
    public static class StalePull extends RuntimeException {}
}
