package dev.prreview.finding;

import java.util.*;
import java.util.regex.*;

public final class DiffLines {
    public static final String TRUNCATED="\n[DIFF_TRUNCATED]\n";
    private static final Pattern HUNK=Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@.*$");
    private DiffLines() {}

    public static NavigableMap<Integer,String> right(String patch) {
        return right(patch,false);
    }

    public static NavigableMap<Integer,String> added(String patch) {
        return right(patch,true);
    }

    private static NavigableMap<Integer,String> right(String patch,boolean addedOnly) {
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
            if(raw.charAt(0)=='+' || raw.charAt(0)==' ') {
                if(!addedOnly || raw.charAt(0)=='+') lines.put(line,raw.substring(1));
                line++;
                remaining--;
            }
        }
        return lines;
    }

    private static final Pattern FULL_HUNK=Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@.*$");

    public static Integer oldLine(String patch,int newLine) {
        if(patch==null) return null;
        int oldNo=-1,newNo=-1,oldLeft=0,newLeft=0;
        for(String raw:patch.split("\\R",-1)) {
            Matcher header=FULL_HUNK.matcher(raw);
            if(header.matches()) {
                try {
                    oldNo=Integer.parseInt(header.group(1)); newNo=Integer.parseInt(header.group(3));
                    oldLeft=header.group(2)==null?1:Integer.parseInt(header.group(2));
                    newLeft=header.group(4)==null?1:Integer.parseInt(header.group(4));
                } catch(NumberFormatException e) { return null; }
                continue;
            }
            if(newNo<0 || raw.isEmpty() || (oldLeft<=0 && newLeft<=0)) continue;
            switch(raw.charAt(0)) {
                case '-' -> { if(oldLeft>0) { oldNo++; oldLeft--; } }
                case '+' -> { if(newLeft>0) { if(newNo==newLine) return null; newNo++; newLeft--; } }
                case ' ' -> {
                    if(oldLeft>0 && newLeft>0) { if(newNo==newLine) return oldNo; oldNo++; newNo++; oldLeft--; newLeft--; }
                }
                default -> {}
            }
        }
        return null;
    }

    public static Integer oldLineIncludingUnchanged(String patch,int newLine) {
        if(patch==null || patch.isBlank() || newLine<=0) return null;
        boolean truncated=patch.endsWith(TRUNCATED);
        int delta=0;
        int oldNo=-1,newNo=-1,oldLeft=0,newLeft=0;
        boolean sawHunk=false;
        for(String raw:patch.split("\\R",-1)) {
            Matcher header=FULL_HUNK.matcher(raw);
            if(header.matches()) {
                if(sawHunk && (oldLeft>0 || newLeft>0)) return null;
                int oldStart,oldCount,newStart,newCount;
                try {
                    oldStart=Integer.parseInt(header.group(1));
                    oldCount=header.group(2)==null?1:Integer.parseInt(header.group(2));
                    newStart=Integer.parseInt(header.group(3));
                    newCount=header.group(4)==null?1:Integer.parseInt(header.group(4));
                } catch(NumberFormatException e) { return null; }
                if(newLine<newStart) return newLine-delta;
                oldNo=oldStart; newNo=newStart; oldLeft=oldCount; newLeft=newCount;
                delta+=(newCount-oldCount);
                sawHunk=true;
                continue;
            }
            if(newNo<0 || raw.isEmpty() || (oldLeft<=0 && newLeft<=0)) continue;
            switch(raw.charAt(0)) {
                case '-' -> { if(oldLeft>0) { oldNo++; oldLeft--; } }
                case '+' -> { if(newLeft>0) { if(newNo==newLine) return null; newNo++; newLeft--; } }
                case ' ' -> {
                    if(oldLeft>0 && newLeft>0) { if(newNo==newLine) return oldNo; oldNo++; newNo++; oldLeft--; newLeft--; }
                }
                default -> {}
            }
        }
        if(!sawHunk || truncated || oldLeft>0 || newLeft>0) return null;
        return newLine-delta;
    }
}
