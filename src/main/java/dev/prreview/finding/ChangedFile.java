package dev.prreview.finding;
public record ChangedFile(String path, String status, String patch, int additions, int deletions) {}
