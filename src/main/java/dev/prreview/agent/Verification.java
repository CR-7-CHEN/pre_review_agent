package dev.prreview.agent;

import java.util.List;

public record Verification(Candidate candidate, List<Attempt> attempts, Status status, long durationMs, boolean published) {
    public enum Status { CONFIRMED, REJECTED, SUGGESTION_FAILED, INSUFFICIENT_EVIDENCE, FAILED }
    public enum Check { PASS, FAIL, UNKNOWN }
    public record Candidate(String agent, String rule, String severity, String path, Integer line,
                            List<String> files, String problem, String evidence) {}
    public record Attempt(String suggestion, Check ruleCheck, Check factCheck, Check suggestionCheck,
                          String reason, String proof, Status status) {}

    public Verification {
        attempts = List.copyOf(attempts);
    }

    public Verification markPublished() {
        return new Verification(candidate, attempts, status, durationMs, true);
    }
}
