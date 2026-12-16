package dev.prreview.admin;

public record GitlabInput(String url, String token, String webhookSecret) {
    @Override public String toString() { return "GitlabInput[redacted]"; }
}
