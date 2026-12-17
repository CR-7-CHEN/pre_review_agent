package dev.prreview.finding;

import java.util.List;
import java.util.regex.*;

/** 不依赖模型是否报了 R2，在输出边界按常见凭据格式打码。 */
public final class Credentials {
    private Credentials() {}
    private static final Pattern PRIVATE_KEY=Pattern.compile(
        "-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$)");
    private static final List<Pattern> TOKENS=List.of(
        Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}"),
        Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}"),
        Pattern.compile("\\bglpat-[A-Za-z0-9_-]{16,}"),
        Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}"),
        Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
        Pattern.compile("\\bAIza[0-9A-Za-z_-]{30,}"),
        Pattern.compile("\\bxox[abposr]-[A-Za-z0-9-]{10,}"),
        Pattern.compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"));
    private static final Pattern URL_PASSWORD=Pattern.compile("(://[^\\s/:@]+:)([^\\s/@]{3,})(@)");
    private static final String KEY_CHARS="[A-Za-z0-9_.-]";
    private static final String KEY="[\"']?(?<!"+KEY_CHARS+")(?="+KEY_CHARS+"*?(?i:password|passwd|pwd|secret|token|api[_-]?key|apikey|access[_-]?key|private[_-]?key|credential))"
        +KEY_CHARS+"++[\"']?\\s*+[:=]\\s*+";
    private static final Pattern QUOTED_VALUE=Pattern.compile("("+KEY+")([\"'])([^\"'\\r\\n]{6,})([\"'])");
    private static final Pattern BARE_VALUE=Pattern.compile("("+KEY+")([A-Za-z0-9+/_!@#$%^&*~-]{6,}=*)");

    public static String redact(String value) {
        if(value==null || value.isEmpty()) return value;
        String result=replace(PRIVATE_KEY,value,m->m.group().replaceAll("(?m)^([+ -]?)[^\\r\\n]+","$1[私钥内容已打码]"));
        for(Pattern token:TOKENS) result=replace(token,result,m->FindingFilter.mask(m.group()));
        result=replace(URL_PASSWORD,result,m->m.group(1)+FindingFilter.mask(m.group(2))+m.group(3));
        result=replace(QUOTED_VALUE,result,m->m.group(1)+m.group(2)+FindingFilter.mask(m.group(3))+m.group(4));
        result=replace(BARE_VALUE,result,m->m.group(2).matches(".*\\d.*")?m.group(1)+FindingFilter.mask(m.group(2)):m.group());
        return result;
    }

    private static String replace(Pattern pattern,String value,java.util.function.Function<MatchResult,String> replacement) {
        return pattern.matcher(value).replaceAll(m->Matcher.quoteReplacement(replacement.apply(m)));
    }
}
