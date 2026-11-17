package dev.prreview.finding;

import java.util.*;
import java.util.regex.*;

public final class DiffLines {
    public static final String TRUNCATED="\n[DIFF_TRUNCATED]\n";
    private static final Pattern HUNK=Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@.*$");
    private DiffLines() {}

    public static NavigableMap<Integer,String> right(String patch) {
        NavigableMap<Integer,String> lines=new TreeMap<>();
        if(patch==null) return lines;
        int line=-1,remaining=0;
        for(String raw:patch.split("\\R",-1)) {
            Matcher header=HUNK.matcher(raw);
            if(header.matches()) {
                try { line=Integer.parseInt(header.group(1)); remaining=header.group(2)==null?1:Integer.parseInt(header.group(2)); }
                catch(NumberFormatException e) { return new TreeMap<>(); }
                continue;
            }
            if(line<0 || remaining<=0 || raw.isEmpty()) continue;
            if(raw.charAt(0)=='+' || raw.charAt(0)==' ') { lines.put(line++,raw.substring(1)); remaining--; }
        }
        return lines;
    }
}
