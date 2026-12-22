package dev.prreview.review;

import dev.prreview.finding.ChangedFile;
import dev.prreview.outbound.OutboundGuard;
import dev.prreview.platform.Platform;
import dev.prreview.workspace.SafeFiles;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.diff.*;
import org.eclipse.jgit.patch.FileHeader;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.revwalk.filter.RevFilter;
import org.eclipse.jgit.treewalk.*;
import org.eclipse.jgit.transport.*;
import org.eclipse.jgit.transport.http.*;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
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
        this(policy,pull,base,null,token,"https://gitlab.com");
    }
    public RepoCheckout(Policy policy,Pull pull,String base,String targetBranch,String token,String gitlabUrl)throws Exception {
        this(policy,pull,base,targetBranch,token,gitlabUrl,OutboundGuard.UNRESTRICTED);
    }
    public RepoCheckout(Policy policy,Pull pull,String base,String targetBranch,String token,String gitlabUrl,OutboundGuard outbound)throws Exception {
        this(policy,pull,base,targetBranch,token,remoteUrl(pull,gitlabUrl),true,outbound);
    }
    static RepoCheckout openRemote(Policy policy,Pull pull,String base,String targetBranch,String token,String remoteUrl)throws Exception {
        return new RepoCheckout(policy,pull,base,targetBranch,token,remoteUrl,false,OutboundGuard.UNRESTRICTED);
    }
    private RepoCheckout(Policy policy,Pull pull,String base,String targetBranch,String token,String remote,boolean requireHttps,OutboundGuard outbound)throws Exception {
        Files.createDirectories(policy.data.resolve("checkouts"));
        directory=Files.createTempDirectory(policy.data.resolve("checkouts"),"review-");
        code=Files.createDirectory(directory.resolve("code"));
        Git opened=null;
        try {
            opened=Git.init().setBare(true).setDirectory(directory.resolve("objects.git").toFile()).call();
            StoredConfig config=opened.getRepository().getConfig();
            config.setEnum("http",null,"followRedirects",HttpConfig.HttpRedirectMode.FALSE);
            URI remoteUri=URI.create(remote);
            boolean httpRemote=isHttp(remoteUri);
            if(httpRemote) {
                if(requireHttps && !"https".equalsIgnoreCase(remoteUri.getScheme()))
                    throw new IllegalArgumentException("检出地址必须使用 HTTPS");
                if(remoteUri.getHost()==null || remoteUri.getRawAuthority()==null)
                    throw new IllegalArgumentException("检出地址无效");
                String origin=remoteUri.getScheme()+"://"+remoteUri.getRawAuthority();
                config.setEnum("http",origin,"followRedirects",HttpConfig.HttpRedirectMode.FALSE);
                config.setEnum("http",remote,"followRedirects",HttpConfig.HttpRedirectMode.FALSE);
            } else if(requireHttps) {
                throw new IllegalArgumentException("检出地址必须使用 HTTPS");
            }
            config.save();
            String user=pull.platform()==Platform.GITLAB?"oauth2":"x-access-token";
            var fetch=opened.fetch().setRemote(remote)
                .setCredentialsProvider(httpRemote
                    ?scopedCredentials(remoteUri,user,token,requireHttps)
                    :new UsernamePasswordCredentialsProvider(user,""))
                .setRefSpecs(fetchRefSpecs(pull,base,targetBranch))
                .setTimeout(60);
            if(httpRemote) {
                fetch.setTransportConfigCallback(transport->{
                    if(transport instanceof TransportHttp http) {
                        HttpConnectionFactory baseFactory=http.getHttpConnectionFactory();
                        http.setHttpConnectionFactory(pinnedHttpFactory(
                            baseFactory==null?new JDKHttpConnectionFactory():baseFactory,
                            remoteUri,requireHttps,outbound));
                    }
                });
            }
            fetch.call();
            ObjectId resolvedHead=opened.getRepository().resolve("refs/review/head");
            if(resolvedHead==null||!resolvedHead.name().equals(pull.head()))throw new StalePull();
            if(base!=null&&base.matches("[a-f0-9]{40}")&&!opened.getRepository().getObjectDatabase().has(ObjectId.fromString(base)))
                throw new StalePull();
            git=opened;
        } catch(Exception e) { if(opened!=null)opened.close();remove(directory);throw e; }
    }
    private static boolean isHttp(URI uri) {
        String scheme=uri.getScheme();
        return "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
    }
    private static int effectivePort(String scheme,int port) {
        if(port>0) return port;
        if("https".equalsIgnoreCase(scheme)) return 443;
        if("http".equalsIgnoreCase(scheme)) return 80;
        return -1;
    }
    static boolean matchesOrigin(URI expected,String scheme,String host,int port,boolean requireHttps) {
        if(expected==null || scheme==null || host==null || expected.getScheme()==null || expected.getHost()==null) return false;
        if(requireHttps && !"https".equalsIgnoreCase(scheme)) return false;
        return expected.getScheme().equalsIgnoreCase(scheme)
            && expected.getHost().equalsIgnoreCase(host)
            && effectivePort(expected.getScheme(),expected.getPort())==effectivePort(scheme,port);
    }
    static CredentialsProvider scopedCredentials(URI expected,String user,String token,boolean requireHttps) {
        UsernamePasswordCredentialsProvider delegate=new UsernamePasswordCredentialsProvider(user,token==null?"":token);
        return new CredentialsProvider() {
            @Override public boolean isInteractive() { return false; }
            @Override public boolean supports(CredentialItem... items) { return delegate.supports(items); }
            @Override public boolean get(URIish uri,CredentialItem... items) {
                if(uri==null || !matchesOrigin(expected,uri.getScheme(),uri.getHost(),uri.getPort(),requireHttps)) return false;
                return delegate.get(uri,items);
            }
        };
    }
    private static HttpConnectionFactory pinnedHttpFactory(HttpConnectionFactory delegate,URI expected,boolean requireHttps,OutboundGuard outbound) {
        return new HttpConnectionFactory() {
            private void verify(URL url) throws IOException {
                if(url==null || !matchesOrigin(expected,url.getProtocol(),url.getHost(),url.getPort(),requireHttps))
                    throw new IOException("拒绝跨主机或非预期协议的检出请求");
            }
            @Override public HttpConnection create(URL url) throws IOException {
                verify(url);
                return delegate.create(outbound.guarded(url));
            }
            @Override public HttpConnection create(URL url,Proxy proxy) throws IOException {
                verify(url);
                return delegate.create(outbound.guarded(url),proxy);
            }
        };
    }
    private static String remoteUrl(Pull pull,String gitlabUrl) {
        if(pull.platform()==Platform.GITLAB) {
            if (pull.gitlabOrigin()==null || !pull.gitlabOrigin().equals(gitlabUrl))
                throw new IllegalArgumentException("检出凭据与 GitLab 实例不匹配");
            URI uri=URI.create(pull.gitlabOrigin());
            if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null)
                throw new IllegalArgumentException("GitLab 检出地址必须为 HTTPS");
            return pull.gitlabOrigin()+"/"+pull.repository()+".git";
        }
        return "https://github.com/"+pull.repository()+".git";
    }
    static List<RefSpec> fetchRefSpecs(Pull pull,String base,String targetBranch) {
        boolean gitlab=pull.platform()==Platform.GITLAB;
        String headRef=gitlab
            ?"+refs/merge-requests/"+pull.number()+"/head:refs/review/head"
            :"+refs/pull/"+pull.number()+"/head:refs/review/head";
        String baseRef;
        if(gitlab&&targetBranch!=null&&!targetBranch.isBlank()&&Repository.isValidRefName("refs/heads/"+targetBranch)) {
            baseRef="+refs/heads/"+targetBranch+":refs/review/base";
        } else {
            baseRef="+"+base+":refs/review/base";
        }
        return List.of(new RefSpec(headRef),new RefSpec(baseRef));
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
    public Map<String,String> targetRules(String baseCommit)throws IOException {
        if(baseCommit==null||baseCommit.isBlank())return Map.of();
        protect(baseCommit);
        Repository repo=git.getRepository();
        Map<String,String> loaded=new LinkedHashMap<>();
        try(RevWalk walk=new RevWalk(repo);TreeWalk tree=new TreeWalk(repo)) {
            tree.addTree(walk.parseCommit(ObjectId.fromString(baseCommit)).getTree());
            tree.setRecursive(true);
            tree.setFilter(org.eclipse.jgit.treewalk.filter.PathFilter.create(".pr-review/rules"));
            while(tree.next()) {
                String path=tree.getPathString();
                if(!path.startsWith(".pr-review/rules/"))continue;
                if(SafeFiles.sensitive(path)||protectedObjects.contains(tree.getObjectId(0)))continue;
                String name=path.substring(".pr-review/rules/".length());
                if(name.contains("/")||!name.endsWith(".md"))continue;
                if(!tree.getFileMode(0).equals(FileMode.REGULAR_FILE)&&!tree.getFileMode(0).equals(FileMode.EXECUTABLE_FILE))continue;
                ObjectLoader object=repo.open(tree.getObjectId(0));
                if(object.getSize()>64*1024)continue;
                byte[] bytes=object.getBytes();
                if(RawText.isBinary(bytes))continue;
                loaded.put(name,new String(bytes,StandardCharsets.UTF_8));
            }
        }
        return Collections.unmodifiableMap(loaded);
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
