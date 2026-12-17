package dev.prreview.workspace;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.UnaryOperator;

public final class SafeFiles {
    public record ReadResult(String text, boolean truncated) {}
    private static final Set<String> IGNORED_DIRS = Set.of(".git", ".hg", ".svn", "node_modules", "target", "dist", "build", ".next", ".gradle", "__pycache__", ".idea", "vendor", "coverage", "generated", "generated-sources");
    private static final Set<String> BINARY_EXT = Set.of("png","jpg","jpeg","gif","webp","ico","bmp","pdf","svgz","mp3","mp4","mov","wav","woff","woff2","ttf","bin","exe","dll","so","class","jar","zip","gz","tar","7z","sqlite","db","wasm");
    private final Path root;
    private final int maxChars, maxGrepResults;
    private final Map<String,String> notices = Collections.synchronizedMap(new LinkedHashMap<>());

    public SafeFiles(Path root, int maxChars, int maxGrepResults) {
        if (maxChars < 1 || maxChars > 4_000_000 || maxGrepResults < 1) throw denied("读取限额无效");
        try { this.root = root.toRealPath(); } catch (IOException e) { throw denied("检出目录不可用"); }
        this.maxChars = maxChars;
        this.maxGrepResults = maxGrepResults;
    }

    public static boolean sensitive(String path) {
        if (path == null) return false;
        for (String name : path.toLowerCase(Locale.ROOT).replace('\\','/').split("/")) {
            if (name.equals(".env") || name.startsWith(".env.") || name.endsWith(".pem") || name.endsWith(".key") ||
                    name.endsWith(".p12") || name.endsWith(".pfx") || name.endsWith(".jks") || name.startsWith("id_rsa") ||
                    name.startsWith("id_ed25519") || name.startsWith("id_ecdsa") || name.startsWith("id_dsa") ||
                    name.equals(".ssh") || name.equals(".aws") || name.equals(".npmrc") || name.equals(".netrc") ||
                    name.equals(".pypirc") || name.equals(".git-credentials") || name.equals("credentials.json")) return true;
        }
        return false;
    }

    public static boolean excluded(String path) {
        if (!validPath(path)) return true;
        String[] parts = path.toLowerCase(Locale.ROOT).split("/");
        for (String p : parts) if (IGNORED_DIRS.contains(p)) return true;
        String name = parts[parts.length-1];
        return name.endsWith(".min.js") || name.endsWith(".min.css") || name.endsWith(".map") || name.endsWith(".lock") ||
                name.equals("package-lock.json") || name.equals("pnpm-lock.yaml") || name.endsWith(".g.dart") ||
                name.endsWith(".pb.go") || name.endsWith(".generated.cs") || BINARY_EXT.contains(name.substring(name.lastIndexOf('.')+1));
    }

    public static boolean validPath(String path) {
        if (path == null || path.isBlank() || path.length()>4096 || path.startsWith("/") ||
                path.contains("\\") || path.contains(":") || path.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String segment : path.split("/",-1)) {
            if (segment.isBlank() || segment.equals("..") || segment.equals(".") || segment.endsWith(".") || segment.endsWith(" ")) return false;
        }
        return true;
    }

    private static IllegalArgumentException denied(String message) { return new IllegalArgumentException(message); }

    private Path checked(String name) {
        if (!validPath(name)) throw denied("拒绝：路径无效或越界");
        if (sensitive(name)) throw denied("拒绝：敏感文件");
        if (excluded(name)) throw denied("拒绝：生成文件、依赖或二进制文件");
        try {
            Path path=root;
            for (String s:name.split("/")) {
                path=path.resolve(s);
                if (Files.isSymbolicLink(path)) throw denied("拒绝：符号链接");
            }
            Path real=path.toRealPath();
            if (!real.startsWith(root)) throw denied("拒绝：路径越界");
            String relative = root.relativize(real).toString().replace('\\','/');
            if (!validPath(relative) || sensitive(relative) || excluded(relative)) throw denied("拒绝：受保护的目标文件");
            if (!Files.isRegularFile(real,LinkOption.NOFOLLOW_LINKS)) throw denied("拒绝：不是普通文件");
            return real;
        } catch(IOException | InvalidPathException e) { throw denied("文件不存在或不可访问"); }
    }

    private record Prefix(String text, boolean truncated) {}
    private Prefix prefix(Path file) {
        int limit=Math.max(8192,maxChars*4);
        try (InputStream stream=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes=stream.readNBytes(limit+1);
            boolean more=bytes.length>limit;
            int n=more?limit:bytes.length;
            for(int i=0;i<n;i++) if ((bytes[i]&255)<32 && bytes[i]!=9 && bytes[i]!=10 && bytes[i]!=13 && bytes[i]!=12) throw denied("拒绝：二进制文件");
            if(more) while(n>0 && (bytes[n]&0xc0)==0x80) n--;
            String body=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes,0,n)).toString();
            return new Prefix(body,more);
        } catch(CharacterCodingException e) { throw denied("拒绝：非 UTF-8 或二进制文件"); }
          catch(IOException e) { throw denied("文件不可读取"); }
    }

    public ReadResult readFile(String path,int startLine,int endLine) {
        return readFile(path,startLine,endLine,UnaryOperator.identity());
    }

    public ReadResult readFile(String path,int startLine,int endLine,UnaryOperator<String> redact) {
        if(startLine<1 || endLine<startLine) throw denied("行号范围无效");
        Prefix data=prefix(checked(path));
        StringBuilder out=new StringBuilder();
        boolean truncated=false;
        int line=0;
        for (String s:(Iterable<String>)redact.apply(data.text()).lines()::iterator) {
            if(++line<startLine) continue;
            if(line>endLine) break;
            if(!append(out,line+": "+s+"\n")) { truncated=true; break; }
        }
        truncated |= data.truncated() && line<=endLine;
        if(truncated) notices.put(path,"文件读取已截断");
        return new ReadResult(out.toString(),truncated);
    }

    private boolean append(StringBuilder out,String value) {
        int room=maxChars-out.length();
        out.append(value,0,Math.min(room,value.length()));
        return value.length()<=room;
    }

    public Map<String,String> notices() { synchronized(notices) { return Map.copyOf(notices); } }

    public ReadResult grep(String pattern,String glob) {
        return grep(pattern,glob,UnaryOperator.identity());
    }

    public ReadResult grep(String pattern,String glob,UnaryOperator<String> redact) {
        if(pattern==null || pattern.isBlank() || pattern.length()>256) throw denied("搜索词无效");
        if(glob==null || glob.length()>256 || !validPath(glob) || glob.matches(".*[{}\\[\\]].*")) throw denied("拒绝：搜索路径无效");
        if(sensitive(glob) || excluded(glob)) throw denied("拒绝：受保护的搜索路径");
        PathMatcher matcher;
        try { matcher=root.getFileSystem().getPathMatcher("glob:"+glob); }
        catch (IllegalArgumentException e) { throw denied("搜索路径无效"); }
        StringBuilder out=new StringBuilder();
        int[] count={0},visited={0};
        boolean[] truncated={false};
        try {
            Files.walkFileTree(root,Set.of(),48,new SimpleFileVisitor<>() {
                private String name(Path p) { return root.relativize(p).toString().replace('\\','/'); }
                @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes attrs) throws IOException {
                    if(Thread.currentThread().isInterrupted()) throw denied("搜索已取消");
                    if(dir.equals(root)) return FileVisitResult.CONTINUE;
                    if(sensitive(name(dir)) || excluded(name(dir)) || Files.isSymbolicLink(dir) || !dir.toRealPath().startsWith(root))
                        return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file,BasicFileAttributes attrs) {
                    if(Thread.currentThread().isInterrupted()) throw denied("搜索已取消");
                    if(++visited[0]>10000) { truncated[0]=true; return FileVisitResult.TERMINATE; }
                    String filename=name(file);
                    if(!attrs.isRegularFile() || !matcher.matches(root.relativize(file)) || sensitive(filename) || excluded(filename)) return FileVisitResult.CONTINUE;
                    Prefix data;
                    try { data=prefix(checked(filename)); }
                    catch(IllegalArgumentException e) { return FileVisitResult.CONTINUE; }
                    if(data.truncated()) { truncated[0]=true; notices.put(filename,"搜索范围已截断"); }
                    if(!data.text().contains(pattern)) return FileVisitResult.CONTINUE;
                    int line=0;
                    for(String s:(Iterable<String>)redact.apply(data.text()).lines()::iterator) {
                        line++;
                        if(!s.contains(pattern)) continue;
                        if(++count[0]>maxGrepResults || !append(out,redact.apply(filename)+":"+line+": "+s+"\n")) {
                            truncated[0]=true; notices.put(filename,"搜索结果已截断"); return FileVisitResult.TERMINATE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch(IOException e) { throw denied("检出目录搜索失败"); }
        return new ReadResult(out.toString(),truncated[0]);
    }
}
