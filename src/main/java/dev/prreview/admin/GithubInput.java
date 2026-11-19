package dev.prreview.admin;

public record GithubInput(String token,String webhookSecret) {
    @Override public String toString() { return "GithubInput[redacted]"; }
}
