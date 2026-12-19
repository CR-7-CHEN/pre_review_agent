package dev.prreview.notify;

import dev.prreview.finding.LineFinding;
import dev.prreview.finding.PrFinding;
import java.util.Map;
import java.util.regex.Pattern;

public final class ReviewProblem {
    private static final Map<String,String> LABELS=Map.of(
        "R1","补丁可能掩盖真实问题","R2","代码或日志中存在疑似凭据","R3","改动可能偏离本次目标",
        "R4","未遵循既有风格或重复实现现有工具","R5","功能或修复缺少相应测试","R6","存在多余功能或无意义注释",
        "R7","存在逻辑或边界条件缺陷","R8","异常处理或可观测性不足","R9","存在并发、事务或资源风险",
        "R10","存在性能隐患或兼容性风险");
    private static final Pattern SOURCE_TEXT=Pattern.compile("[\\p{IsHan}]{3,}");
    private static final Pattern PRIVATE=Pattern.compile("凭据|口令|密码|密钥|令牌|令牌值|token|api[ _-]?key|secret|password",Pattern.CASE_INSENSITIVE);
    private static final Pattern SECRET_LIKE=Pattern.compile("[A-Za-z0-9_.-]{41,}|(?=[A-Za-z0-9_.-]*\\d)(?=[A-Za-z0-9_.-]*[A-Za-z])[A-Za-z0-9_.-]{16,}");
    private static final Pattern SYNTAX=Pattern.compile("[{}()=<>$\\[\\]\\\\]|://|//|/\\*|->|::");
    private static final String OPEN="\"'“‘「『《";
    private static final String CLOSE="\"'”’」』》";

    private ReviewProblem() {}

    public static String line(LineFinding f) {
        if("R2".equals(f.rule()))return LABELS.get("R2");
        return extract(f.rule(),f.suggestion(),f.evidence());
    }
    public static String pr(PrFinding f) {
        if("R2".equals(f.rule()))return "提交了疑似密钥文件";
        return extract(f.rule(),f.reason(),"");
    }
    private static String extract(String rule,String raw,String evidence) {
        String fallback=LABELS.getOrDefault(rule,"发现不符合项");
        if(raw==null||raw.isBlank()||raw.length()>32000)return fallback;
        if(evidence!=null&&!evidence.isBlank())raw=raw.replace(evidence,"");
        String stripped=withoutQuotedContent(raw);
        for(String clause:stripped.split("[。！？；;!?\\r\\n]+")) {
            if(PRIVATE.matcher(clause).find()||SYNTAX.matcher(clause).find())continue;
            String safe=SECRET_LIKE.matcher(clause.replaceAll("[^\\p{IsHan}A-Za-z0-9_.，、 -]"," ")).replaceAll("")
                .replaceAll(" {2,}"," ").replaceAll("^[ ，、]+|[ ，、]+$","");
            if(safe.length()<4||!SOURCE_TEXT.matcher(safe).find())continue;
            if(evidence!=null && !evidence.isBlank()){
                var segments=SOURCE_TEXT.matcher(evidence);
                boolean repeatsSource=false;
                while(segments.find())if(safe.contains(segments.group())){repeatsSource=true;break;}
                if(repeatsSource)continue;
            }
            if(safe.codePointCount(0,safe.length())>96)safe=safe.substring(0,safe.offsetByCodePoints(0,95))+"…";
            return safe;
        }
        return fallback;
    }
    private static String withoutQuotedContent(String text) {
        StringBuilder out=new StringBuilder();
        for(int i=0;i<text.length();) {
            char ch=text.charAt(i);
            int type=OPEN.indexOf(ch);
            boolean ticks=ch==96, tildes=text.startsWith("~~~",i);
            if(!ticks&&!tildes&&type<0){out.append(ch);i++;continue;}
            int end=i+1;
            if(ticks||tildes)while(end<text.length()&&text.charAt(end)==ch)end++;
            String close=(ticks||tildes)?text.substring(i,end):String.valueOf(CLOSE.charAt(type));
            int stop=text.indexOf(close,end);
            if(stop<0)break;
            i=stop+close.length();
        }
        return out.toString();
    }
}
