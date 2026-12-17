package dev.prreview.finding;

import dev.prreview.workspace.SafeFiles;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.*;

public final class FindingFilter {
    public record AcceptedLine(String key,LineFinding finding) {}
    public record RuleStat(int triggered,int discarded) {}
    public record FilterResult(List<AcceptedLine> lines,List<PrFinding> prFindings,List<String> discarded,Map<String,RuleStat> ruleStats) {
        public FilterResult {
            lines = List.copyOf(lines);
            prFindings = List.copyOf(prFindings);
            discarded = List.copyOf(discarded);
            ruleStats = ruleStats == null ? Map.of() : Map.copyOf(ruleStats);
        }
        public FilterResult(List<AcceptedLine> lines,List<PrFinding> prFindings,List<String> discarded) {
            this(lines,prFindings,discarded,Map.of());
        }
    }
    private static final Set<String> SEVERITIES=Set.of("P0","P1","P2");
    private static final Set<String> RULES=Set.of("R1","R2","R3","R4","R5","R6");
    private static final Set<String> PR_RULES=Set.of("R3","R5","R6");
    private static final Pattern SAFE_RULE_ID=Pattern.compile("(?:R[1-9][0-9]{0,8}|REPO:[A-Za-z0-9][A-Za-z0-9_-]{0,63})");

    public FilterResult filter(Findings input,List<ChangedFile> reviewDiff,List<ChangedFile> fullDiff,Set<String> publishedKeys,int commentLimit) {
        return filter(input,reviewDiff,fullDiff,publishedKeys,commentLimit,RULES);
    }
    public FilterResult filter(Findings input,List<ChangedFile> reviewDiff,List<ChangedFile> fullDiff,Set<String> publishedKeys,int commentLimit,Set<String> activeRules) {
        activeRules=Set.copyOf(activeRules);
        if(commentLimit<0) throw new IllegalArgumentException("评论上限不可为负");
        List<AcceptedLine> lines=new ArrayList<>();
        List<PrFinding> prs=new ArrayList<>();
        List<String> discarded=new ArrayList<>();
        Map<String,int[]> counts=new LinkedHashMap<>();
        Map<String,NavigableMap<Integer,String>> allowed=new HashMap<>();
        Map<String,ChangedFile> currentFiles=new HashMap<>();
        Map<String,Set<Integer>> reviewAdded=new HashMap<>(),currentAdded=new HashMap<>();
        Set<String> fullPaths=new HashSet<>();
        Set<String> seen=new HashSet<>(publishedKeys);
        for(ChangedFile f:fullDiff) if(SafeFiles.validPath(f.path())) {
            fullPaths.add(f.path());
            if(!SafeFiles.sensitive(f.path()) && !SafeFiles.excluded(f.path())) currentFiles.put(f.path(),f);
            if(activeRules.contains("R2") && !"removed".equals(f.status()) && !"deleted".equals(f.status()) && SafeFiles.sensitive(f.path())) {
                prs.add(new PrFinding("P0","R2",List.of(f.path()),"提交了疑似密钥文件","移除敏感文件，并根据实际暴露情况轮换凭据"));
                recordStat(counts,"R2",true);
            }
        }
        for(ChangedFile f:reviewDiff) if(SafeFiles.validPath(f.path()) && !SafeFiles.sensitive(f.path()) && !SafeFiles.excluded(f.path())) {
            allowed.put(f.path(),DiffLines.right(f.patch()));
            reviewAdded.put(f.path(),DiffLines.added(f.patch()).keySet());
        }
        if(input==null || input.lineFindings()==null || input.prFindings()==null) {
            discarded.add("模型输出结构无效");
            return new FilterResult(List.of(),prs,discarded,toRuleStats(counts));
        }
        List<String> secrets=sensitiveFragments(input);
        for(LineFinding f:input.lineFindings()) {
            String ruleId=f==null?null:f.rule();
            if(!valid(f,activeRules)) { discarded.add("行级意见格式或规则无效"); if(ruleId!=null && activeRules.contains(ruleId)) recordStat(counts,ruleId,false); continue; }
            if(!Credentials.redact(scrub(f.path(),secrets)).equals(f.path())) { discarded.add("行级定位含敏感信息"); recordStat(counts,ruleId,false); continue; }
            NavigableMap<Integer,String> code=allowed.get(f.path());
            if(code==null || !code.containsKey(f.line())) { discarded.add("行级意见不在本次 Diff 内"); recordStat(counts,ruleId,false); continue; }
            ChangedFile current=currentFiles.get(f.path());
            if(current==null || !reviewAdded.get(f.path()).contains(f.line()) ||
                    !currentAdded.computeIfAbsent(f.path(),p->DiffLines.added(current.patch()).keySet()).contains(f.line())) {
                discarded.add("位置不是本次评审和当前 PR 的新增行"); recordStat(counts,ruleId,false); continue;
            }
            String near=String.join("\n",code.subMap(Math.max(1,f.line()-3),true,f.line()+3,true).values());
            if(!near.contains(f.evidence().strip())) { discarded.add("行级意见证据不匹配"); recordStat(counts,ruleId,false); continue; }
            String key=key(f);
            if(!seen.add(key)) { discarded.add("行级意见重复"); if(!publishedKeys.contains(key)) recordStat(counts,ruleId,false); continue; }
            if(commentLimit>0 && lines.size()>=commentLimit) { discarded.add("超过显式配置的评论条数上限"); recordStat(counts,ruleId,false); continue; }
            String evidence="R2".equals(f.rule())?mask(f.evidence()):Credentials.redact(scrub(f.evidence(),secrets));
            String suggestion="R2".equals(f.rule())?"从代码和日志移除凭据，改用安全配置，并轮换已暴露凭据":Credentials.redact(scrub(f.suggestion(),secrets));
            lines.add(new AcceptedLine(key,new LineFinding(f.path(),f.line(),f.severity(),f.rule(),evidence,suggestion)));
            recordStat(counts,ruleId,true);
        }
        Set<String> prSeen=new HashSet<>();
        for(PrFinding f:input.prFindings()) {
            String ruleId=f==null?null:f.rule();
            if(!valid(f,activeRules) || !fullPaths.containsAll(f.files()) || f.files().stream().anyMatch(p->!p.equals(Credentials.redact(scrub(p,secrets))))) {
                discarded.add("PR 级意见规则、文件或格式无效");
                if(ruleId!=null && activeRules.contains(ruleId)) recordStat(counts,ruleId,false);
                continue;
            }
            var safe=new PrFinding(f.severity(),f.rule(),List.copyOf(f.files()),Credentials.redact(scrub(f.reason(),secrets)),Credentials.redact(scrub(f.suggestion(),secrets)));
            String key=hash(safe.toString());
            if(prSeen.add(key)) { prs.add(safe); recordStat(counts,ruleId,true); }
            else { discarded.add("本次 PR 级意见重复"); recordStat(counts,ruleId,false); }
        }
        return new FilterResult(lines,prs,discarded,toRuleStats(counts));
    }

    private static void recordStat(Map<String,int[]> counts,String rule,boolean accepted) {
        if(rule==null || !SAFE_RULE_ID.matcher(rule).matches()) return;
        int[] pair=counts.computeIfAbsent(rule,k->new int[2]);
        pair[accepted?0:1]++;
    }

    private static Map<String,RuleStat> toRuleStats(Map<String,int[]> counts) {
        Map<String,RuleStat> out=new LinkedHashMap<>();
        counts.forEach((k,v)->out.put(k,new RuleStat(v[0],v[1])));
        return out;
    }

    public static Map<String,RuleStat> mergeOutOfScope(Map<String,RuleStat> stats,Map<String,Integer> outOfScope,Set<String> activeRules) {
        Map<String,RuleStat> merged=new LinkedHashMap<>(stats);
        outOfScope.forEach((rule,count)->{
            if(rule==null || !activeRules.contains(rule))return;
            var current=merged.getOrDefault(rule,new RuleStat(0,0));
            merged.put(rule,new RuleStat(current.triggered(),current.discarded()+count));
        });
        return merged;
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

    public static java.util.function.UnaryOperator<String> redactor(Findings input) {
        List<String> secrets=sensitiveFragments(input);
        return value->value==null?null:Credentials.redact(scrub(value,secrets));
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
