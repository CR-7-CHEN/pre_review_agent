package dev.prreview.finding;
import java.util.List;
public record Findings(List<LineFinding> lineFindings, List<PrFinding> prFindings) {}
