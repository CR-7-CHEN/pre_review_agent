package dev.prreview.finding;

import dev.prreview.workspace.SafeFiles;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.*;

public final class FindingFilter {
    public record AcceptedLine(String key,LineFinding finding) {}
    public record FilterResult(List<AcceptedLine> lines,List<PrFinding> prFindings,List<String> discarded) {}
    private static final Set<String> SEVERITIES=Set.of("P0","P1","P2");
    private static final Set<String> RULES=Set.of("R1","R2","R3","R4","R5","R6");
    private static final Set<String> PR_RULES=Set.of("R3","R5","R6");

    public FilterResult filter(Findings input,List<ChangedFile> reviewDiff,List<ChangedFile> fullDiff,Set<String> publishedKeys,int commentLimit) {
        return filter(input,reviewDiff,fullDiff,publishedKeys,commentLimit,RULES);
    }
    public FilterResult filter(Findings input,List<ChangedFile> reviewDiff,List<ChangedFile> fullDiff,Set<String> publishedKeys,int commentLimit,Set<String> activeRules) {
        activeRules=Set.copyOf(activeRules);
        if(commentLimit<0) throw new IllegalArgumentException("评论上限不可为负");
        List<AcceptedLine> lines=new ArrayList<>();
        List<PrFinding> prs=new ArrayList<>();
        List<String> discarded=new ArrayList<>();
        Map<String,NavigableMap<Integer,String>> allowed=new HashMap<>();
        Map<String,ChangedFile> currentFiles=new HashMap<>();
        Map<String,Set<Integer>> currentRightLines=new HashMap<>();
        Set<String> fullPaths=new HashSet<>();
        Set<String> seen=new HashSet<>(publishedKeys);
        for(ChangedFile f:fullDiff) if(SafeFiles.validPath(f.path())) {
            fullPaths.add(f.path());
            if(!SafeFiles.sensitive(f.path()) && !SafeFiles.excluded(f.path())) currentFiles.put(f.path(),f);
            if(activeRules.contains("R2") && !"removed".equals(f.status()) && !"deleted".equals(f.status()) && SafeFiles.sensitive(f.path())) {
                prs.add(new PrFinding("P0","R2",List.of(f.path()),"提交了疑似密钥文件","移除敏感文件，并根据实际暴露情况轮换凭据"));
            }
        }
        for(ChangedFile f:reviewDiff) if(SafeFiles.validPath(f.path()) && !SafeFiles.sensitive(f.path()) && !SafeFiles.excluded(f.path()))
            allowed.put(f.path(),DiffLines.right(f.patch()));
        if(input==null || input.lineFindings()==null || input.prFindings()==null) {
            discarded.add("模型输出结构无效");
            return new FilterResult(List.of(),List.copyOf(prs),List.copyOf(discarded));
        }
        List<String> secrets=sensitiveFragments(input);
        for(LineFinding f:input.lineFindings()) {
            if(!valid(f,activeRules)) { discarded.add("行级意见格式或规则无效"); continue; }
            if(!scrub(f.path(),secrets).equals(f.path())) { discarded.add("行级定位含敏感信息"); continue; }
            NavigableMap<Integer,String> code=allowed.get(f.path());
            if(code==null || !code.containsKey(f.line())) { discarded.add("行级意见不在本次 Diff 内"); continue; }
            ChangedFile current=currentFiles.get(f.path());
            if(current==null || !currentRightLines.computeIfAbsent(f.path(),p->DiffLines.right(current.patch()).keySet()).contains(f.line())) {
                discarded.add("位置不在当前 PR 可评论的 Diff 内"); continue;
            }
            String near=String.join("\n",code.subMap(Math.max(1,f.line()-3),true,f.line()+3,true).values());
            if(!near.contains(f.evidence().strip())) { discarded.add("行级意见证据不匹配"); continue; }
            String key=key(f);
            if(!seen.add(key)) { discarded.add("行级意见重复"); continue; }
            if(commentLimit>0 && lines.size()>=commentLimit) { discarded.add("超过显式配置的评论条数上限"); continue; }
            String evidence="R2".equals(f.rule())?mask(f.evidence()):Credentials.redact(scrub(f.evidence(),secrets));
            String suggestion="R2".equals(f.rule())?"从代码和日志移除凭据，改用安全配置，并轮换已暴露凭据":Credentials.redact(scrub(f.suggestion(),secrets));
            lines.add(new AcceptedLine(key,new LineFinding(f.path(),f.line(),f.severity(),f.rule(),evidence,suggestion)));
        }
        Set<String> prSeen=new HashSet<>();
        for(PrFinding f:input.prFindings()) {
            if(!valid(f,activeRules) || !fullPaths.containsAll(f.files()) || f.files().stream().anyMatch(p->!p.equals(scrub(p,secrets)))) { discarded.add("PR 级意见规则、文件或格式无效"); continue; }
            var safe=new PrFinding(f.severity(),f.rule(),List.copyOf(f.files()),Credentials.redact(scrub(f.reason(),secrets)),Credentials.redact(scrub(f.suggestion(),secrets)));
            String key=hash(safe.toString());
            if(prSeen.add(key)) prs.add(safe);
            else discarded.add("本次 PR 级意见重复");
        }
        return new FilterResult(List.copyOf(lines),List.copyOf(prs),List.copyOf(discarded));
    }

    private static boolean text(String s) { return s!=null && !s.isBlank() && s.length()<=32000; }
    private static boolean valid(LineFinding f,Set<String> activeRules) {
        return f!=null && SafeFiles.validPath(f.path()) && f.line()>0 && f.line()<Integer.MAX_VALUE-3 && f.severity()!=null &&
                SEVERITIES.contains(f.severity()) && f.rule()!=null && activeRules.contains(f.rule()) && !"R5".equals(f.rule()) &&
                text(f.evidence()) && text(f.suggestion());
    }
    private static boolean valid(PrFinding f,Set<String> activeRules) {
        return f!=null && f.severity()!=null && SEVERITIES.contains(f.severity()) && f.rule()!=null && activeRules.contains(f.rule()) &&
                (!RULES.contains(f.rule()) || PR_RULES.contains(f.rule())) &&
                f.files()!=null && !f.files().isEmpty() && f.files().stream().allMatch(SafeFiles::validPath) && text(f.reason()) && text(f.suggestion());
    }

    public static String key(LineFinding finding) { return hash(finding.path()+"\u0000"+finding.rule()+"\u0000"+finding.evidence()); }

    private static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public static String mask(String value) {
        if(value==null || value.isEmpty()) return "";
        if(value.length()<=4) return "*".repeat(value.length());
        return value.substring(0,2)+"*".repeat(value.length()-4)+value.substring(value.length()-2);
    }

    private static List<String> sensitiveFragments(Findings input) {
        Set<String> values=new HashSet<>();
        Pattern quoted=Pattern.compile("[\"']([^\"'\\r\\n]{4,})[\"']");
        for(LineFinding line:input.lineFindings()) if(line!=null && "R2".equals(line.rule())) {
            if(text(line.evidence())) {
                values.add(line.evidence());
                Matcher m=quoted.matcher(line.evidence());
                while(m.find()) values.add(m.group(1));
                for(String token:line.evidence().split("[\\s=,:;(){}]+")) if(token.length()>=8) values.add(token);
            }
        }
        return values.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList();
    }

    private static String scrub(String value,List<String> secrets) {
        String result=value;
        for(String secret:secrets) result=result.replace(secret,mask(secret));
        return result;
    }
}
