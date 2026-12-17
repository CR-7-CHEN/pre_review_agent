package dev.prreview.finding;

import dev.prreview.workspace.SafeFiles;
import java.util.*;

public final class DiffSelection {
    public record Selection(List<ChangedFile> files,Map<String,String> skipped) {}
    public static Selection select(List<ChangedFile> files,int maxFiles,int maxLines) {
        if(maxFiles<1 || maxLines<1) throw new IllegalArgumentException("Diff 限额必须为正数");
        List<ChangedFile> selected=new ArrayList<>();
        Map<String,String> skipped=new LinkedHashMap<>();
        long remaining=maxLines;
        List<ChangedFile> sorted=files.stream().sorted(Comparator.comparingInt((ChangedFile f)->rank(f.path()))
                .thenComparing(Comparator.comparingLong((ChangedFile f)->(long)f.additions()+f.deletions()).reversed())
                .thenComparing(ChangedFile::path)).toList();
        for(ChangedFile f:sorted) {
            String reason=null;
            if(!SafeFiles.validPath(f.path())) reason="无效路径";
            else if(SafeFiles.sensitive(f.path())) reason="敏感文件，不读取内容";
            else if(SafeFiles.excluded(f.path())) reason="生成文件、依赖或二进制文件";
            else if(f.patch()==null || f.patch().isBlank()) reason="Diff 不可用或为二进制文件";
            else if(selected.size()>=maxFiles) reason="超过 Diff 文件数上限";
            else if((long)f.additions()+f.deletions()>remaining) reason="超过 Diff 总改动行数上限";
            if(reason!=null) skipped.put(f.path(),reason);
            else { selected.add(f); remaining-=(long)f.additions()+f.deletions(); }
        }
        return new Selection(List.copyOf(selected),Collections.unmodifiableMap(skipped));
    }

    public static boolean isTest(String path) {
        String p=path.toLowerCase(Locale.ROOT);
        String base=p.substring(p.lastIndexOf('/')+1);
        return p.matches(".*(^|/)(tests?|__tests__|specs?)(/|$).*") ||
                base.matches(".*(test|tests|spec)(\\.[^.]+)?$") || base.startsWith("test_") || base.contains(".test.") || base.contains(".spec.");
    }

    private static int rank(String path) {
        String p=path.toLowerCase(Locale.ROOT);
        String base=p.substring(p.lastIndexOf('/')+1);
        if(!isTest(path) && p.matches(".*\\.(java|kt|kts|js|jsx|ts|tsx|py|go|rs|c|cc|cpp|h|hpp|cs|swift|m|mm|rb|php|vue|svelte|scala|sh|sql)$")) return 0;
        if(p.matches(".*\\.(json|ya?ml|toml|xml|ini|properties|conf|config)$") || base.equals("dockerfile") || base.equals("makefile")) return 1;
        return 2;
    }
}
