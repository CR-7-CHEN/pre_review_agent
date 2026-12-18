package dev.prreview.review;

import dev.prreview.agent.Verification;
import dev.prreview.finding.FindingFilter.RuleStat;

import java.time.Instant;
import java.util.*;

final class RecordIndex {
    private record VerificationRow(int index, String agent, String rule, String severity, String path, Integer line,
                                   List<String> files, String status, boolean published, long durationMs) {
        static VerificationRow from(int index, Verification v) {
            var c = v.candidate();
            return new VerificationRow(index, c.agent(), c.rule(), c.severity(), c.path(), c.line(),
                c.files(), v.status().name(), v.published(), v.durationMs());
        }

        boolean matches(String query, boolean scoped) {
            return contains(rule, query) || contains(path, query) || (!scoped && contains(agent, query))
                || files.stream().anyMatch(file -> contains(file, query));
        }

        Map<String,Object> item(Map<String,Object> parent) {
            Map<String,Object> item = new LinkedHashMap<>(parent);
            item.put("reviewId", parent.get("id"));
            item.put("id", parent.get("id") + "/" + index);
            item.put("index", index);
            item.put("agent", agent);
            item.put("rule", rule);
            item.put("severity", severity);
            item.put("path", path);
            item.put("line", line);
            item.put("files", files);
            item.put("status", status);
            item.put("published", published);
            item.put("durationMs", durationMs);
            return item;
        }
    }

    private record Entry(Instant started, String prKey, String prState, Map<String,Object> header, List<VerificationRow> rows,
                         Map<String,RuleStat> stats) {
        static Entry from(Archive.Record r) {
            Map<String,Object> item = new LinkedHashMap<>();
            item.put("id", r.id());
            item.put("repository", r.repository());
            item.put("number", r.number());
            item.put("head", r.head());
            item.put("platform", r.platform());
            if (r.gitlabOrigin() != null) item.put("gitlabOrigin", r.gitlabOrigin());
            if (r.sourceBranch() != null) item.put("sourceBranch", r.sourceBranch());
            if (r.targetBranch() != null) item.put("targetBranch", r.targetBranch());
            item.put("status", r.status());
            item.put("startedAt", r.startedAt());
            item.put("durationMs", r.durationMs());
            item.put("modelCalls", r.modelCalls());
            item.put("findingCount", r.findingCount());
            item.put("failure", r.failure());
            item.put("verificationCount", r.verifications().size());
            List<VerificationRow> rows = new ArrayList<>();
            for (var v : r.verifications()) rows.add(VerificationRow.from(rows.size(), v));
            return new Entry(Instant.parse(r.startedAt()), Archive.prKey(r), r.prState(), Collections.unmodifiableMap(item), List.copyOf(rows), r.ruleStats());
        }

        boolean matches(String query) {
            if (query.isEmpty()) return true;
            for (String key : SEARCH_FIELDS) if (contains(header.get(key), query)) return true;
            return false;
        }
    }

    private static final List<String> SEARCH_FIELDS = List.of("repository", "sourceBranch", "targetBranch", "number", "head", "failure");
    private final Map<String,Entry> byId = new HashMap<>();
    private final Map<String,String> prStates = new HashMap<>();
    private List<Entry> sorted;

    void setPrStates(Map<String,String> states) {
        prStates.clear();
        if (states != null) prStates.putAll(states);
    }

    void setPrState(String key, String state) {
        if (key != null && state != null) prStates.put(key, state);
    }

    void put(Archive.Record record) {
        byId.put(record.id(), Entry.from(record));
        sorted = null;
    }

    void remove(String id) {
        byId.remove(id);
        sorted = null;
    }

    private List<Entry> entries(String reviewId) {
        if (reviewId != null) {
            Entry entry = byId.get(reviewId);
            return entry == null ? List.of() : List.of(entry);
        }
        if (sorted == null) {
            sorted = byId.values().stream()
                .sorted(Comparator.comparing(Entry::started).reversed().thenComparing(e -> e.header().get("id").toString()))
                .toList();
        }
        return sorted;
    }

    private static boolean contains(Object value, String query) {
        return value != null && value.toString().toLowerCase(Locale.ROOT).contains(query);
    }

    Map<String,Object> page(int page, int size, String status, String keyword, boolean verifications, String reviewId) {
        String query = keyword.strip().toLowerCase(Locale.ROOT);
        long offset = (long)(page - 1) * size;
        List<Map<String,Object>> items = new ArrayList<>(size);
        Map<String,Integer> counts = new LinkedHashMap<>();
        int total = 0;
        for (var entry : entries(reviewId)) {
            boolean match = query.isEmpty() || (reviewId == null && entry.matches(query));
            if (!verifications) {
                if ("CANCELLED".equals(entry.header().get("status"))) continue;
                if (!match || !("ALL".equals(status) || status.equals(entry.header().get("status")))) continue;
                if (total++ >= offset && items.size() < size) {
                    Map<String,Object> row = new LinkedHashMap<>(entry.header());
                    row.put("prState", prStates.getOrDefault(entry.prKey(), entry.prState()));
                    items.add(row);
                }
                continue;
            }
            for (var row : entry.rows()) {
                if (!match && !row.matches(query, reviewId != null)) continue;
                counts.merge(row.status(), 1, Integer::sum);
                if (!"ALL".equals(status) && !status.equals(row.status())) continue;
                if (total++ >= offset && items.size() < size) items.add(row.item(entry.header()));
            }
        }
        return Map.of("items", items, "total", total, "page", page, "size", size, "counts", counts);
    }

    Map<String,RuleStat> ruleStats() {
        Map<String,RuleStat> totals = new LinkedHashMap<>();
        for (var entry : entries(null)) {
            entry.stats().forEach((rule, stat) -> totals.merge(rule, stat,
                (a, b) -> new RuleStat(a.triggered() + b.triggered(), a.discarded() + b.discarded())));
        }
        return Map.copyOf(totals);
    }
}
