package dev.prreview.finding;
import java.util.List;
public record PrFinding(String severity, String rule, List<String> files, String reason, String suggestion) {}
