package dev.prreview.finding;
public record LineFinding(String path, int line, String severity, String rule, String evidence, String suggestion) {}
