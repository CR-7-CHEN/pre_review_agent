package dev.prreview.notify;

import dev.prreview.finding.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ReviewProblemTest {
    private String line(String rule,String evidence,String suggestion) {
        return ReviewProblem.line(new LineFinding("a.java",2,"P1",rule,evidence,suggestion));
    }
    @Test void preservesSpecificNaturalLanguageAsOneSentence(){
        assertEquals("捕获异常后仍向调用方返回成功",line("R1","return null;","捕获异常后仍向调用方返回成功。请将异常上抛。"));
        assertEquals("新增退款分支缺少失败场景的测试",ReviewProblem.pr(new PrFinding("P1","R5",List.of("a.java"),
            "新增退款分支缺少失败场景的测试；后续将无法防止回归。","建议")));
    }
    @Test void stripsQuotedLiteralsCodeAndIdentifiersWithoutDisclosingEvidence(){
        String result=line("R4","return \"凭据示例值\";","\u0060\u0060\u0060java\nreturn \"凭据示例值\";\n\u0060\u0060\u0060\n重复实现已有的\u0060formatSensitiveValue()\u0060工具，且写入「引用中的值」。");
        assertTrue(result.contains("重复实现已有的"));
        assertFalse(result.contains("凭据示例值")||result.contains("formatSensitiveValue")||result.contains("引用中的值")||result.contains("\n"));
    }
    @Test void refusesToReproduceChineseEvidenceOrSecretLookingPlainText(){
        String fallback=line("R4","私有代码正文","私有代码正文。");
        assertFalse(fallback.contains("私有代码正文"));
        String wrongRule=line("R1","secret()","调试凭据为未公开中文值。");
        assertFalse(wrongRule.contains("未公开中文值"));
        String raw=line("R1","return value;","用户会话未续期 TOKENabc123456789 ; \n返回错误。");
        assertFalse(raw.contains("TOKENabc123456789"));
    }
    @Test void keepsIdentifiersAndNumbersButDropsSecretLookingTokens(){
        assertEquals("getUser 在 userId 为空时返回 null，调用方第 3 步会误判成功",
            line("R1","return null;","getUser 在 userId 为空时返回 null，调用方第 3 步会误判成功。请抛出异常。"));
        String token=line("R4","x","复用 Abc123def456ghi789 生成的工具类。");
        assertTrue(token.contains("生成的工具类"));
        assertFalse(token.contains("Abc123def456ghi789"));
        String glued=line("R4","x","复用Abc123def456ghi789生成的工具类。");
        assertTrue(glued.contains("复用")&&glued.contains("生成的工具类"));
        assertFalse(glued.contains("Abc123def456ghi789"));
        assertEquals("调用getUserById2方法时未判空",line("R1","x","调用getUserById2方法时未判空。"));
    }
    @Test void r2NeverUsesFreeTextRegardlessOfShape(){
        assertEquals("代码或日志中存在疑似凭据",line("R2","SECRET","明文口令出现在此处。"));
        assertEquals("提交了疑似密钥文件",ReviewProblem.pr(new PrFinding("P0","R2",List.of("x.key"),"任何可疑材料","建议")));
    }
    @Test void asciiOnlyOrCodeLikeChineseFallsBackToRuleAndLengthIsLimited(){
        assertEquals(line("R1","",""),line("R1","unrelated","if (中文总额 > 0) { send(中文标签); }"));
        assertEquals(line("R6","",""),line("R6","","advice only"));
        assertTrue(line("R4","","已有工具".repeat(140)).codePointCount(0,line("R4","","已有工具".repeat(140)).length())<=96);
    }
}
