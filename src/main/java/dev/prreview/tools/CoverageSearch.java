package dev.prreview.tools;

import dev.prreview.finding.DiffSelection;
import java.util.*;
import java.util.regex.Pattern;

final class CoverageSearch {
    private record Hit(String path, int line) {}
    private record Read(String path, int first, int last) {
        boolean covers(Hit hit) {
            return path.equals(hit.path()) && first <= hit.line() && hit.line() <= last;
        }
    }
    private static final Pattern SYMBOL = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*");
    private static final Set<String> KEYWORDS = Set.of("return","void","public","private","protected","static",
        "class","interface","new","const","let","var","function","def","import","from","package","async","await",
        "try","catch","throw","throws","true","false","null","undefined","else","for","while","final","this",
        "int","boolean","String","string","long","Object","export","default");
    private final Map<String,List<Hit>> hits = new HashMap<>();
    private final List<Read> reads = new ArrayList<>();

    synchronized void searched(String term, String text) {
        if (term.length() < 3 || KEYWORDS.contains(term) || !SYMBOL.matcher(term).matches()) return;
        var tests = new ArrayList<Hit>();
        for (String line : text.lines().toList()) {
            var parts = line.split(":", 3);
            if (parts.length != 3) return;
            if (DiffSelection.isTest(parts[0])) tests.add(new Hit(parts[0], Integer.parseInt(parts[1])));
        }
        hits.put(term, tests);
    }

    synchronized void read(String path, int first, int last) {
        reads.add(new Read(path, first, last));
    }

    synchronized boolean checked(String proof) {
        var symbols = SYMBOL.matcher(proof);
        boolean matched = false;
        while (symbols.find()) {
            var tests = hits.get(symbols.group());
            if (tests == null) continue;
            matched = true;
            for (Hit test : tests) if (reads.stream().noneMatch(read -> read.covers(test))) return false;
        }
        return matched;
    }
}
