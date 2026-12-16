package dev.prreview.notify;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record WebhookNotificationPayload(
    String event,
    String reviewId,
    String platform,
    String repository,
    int prNumber,
    String prUrl,
    String sourceBranch,
    String targetBranch,
    String headSha,
    String status,
    String statusLabel,
    String startedAt,
    long durationMs,
    Map<String, Integer> counts,
    List<ResultItem> results,
    List<SubagentItem> subagents,
    String failure,
    String summaryText
) {
    public WebhookNotificationPayload {
        counts = counts == null ? Map.of() : Map.copyOf(counts);
        results = results == null ? List.of() : List.copyOf(results);
        subagents = subagents == null ? List.of() : List.copyOf(subagents);
        failure = failure == null ? "" : failure;
        summaryText = summaryText == null ? "" : summaryText;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ResultItem(
        String scope,
        String severity,
        String rule,
        String path,
        Integer line,
        List<String> files,
        String problem,
        String suggestion,
        String evidence
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SubagentItem(
        String name,
        String label,
        String status,
        int findingCount,
        String failure
    ) {}

    public static Map<String, Integer> severityCounts(List<ResultItem> items) {
        int p0 = 0, p1 = 0, p2 = 0;
        for (ResultItem item : items) {
            if ("P0".equals(item.severity())) p0++;
            else if ("P1".equals(item.severity())) p1++;
            else if ("P2".equals(item.severity())) p2++;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("P0", p0);
        counts.put("P1", p1);
        counts.put("P2", p2);
        counts.put("total", items.size());
        return counts;
    }

    public static WebhookNotificationPayload testPayload() {
        return new WebhookNotificationPayload(
            "pr_review.test",
            "test-notification",
            "GITHUB",
            "example/pr-review-test",
            1,
            "https://github.com/example/pr-review-test/pull/1",
            "feature/test",
            "main",
            "0000000000000000000000000000000000000000",
            "SUCCESS",
            "测试通知",
            Instant.now().toString(),
            0L,
            severityCounts(List.of()),
            List.of(),
            List.of(),
            "",
            "PR 评审助手 Webhook 通知通道测试成功。"
        );
    }
}
