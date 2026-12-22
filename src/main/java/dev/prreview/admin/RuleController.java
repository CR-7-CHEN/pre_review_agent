package dev.prreview.admin;

import dev.prreview.agent.RuleWorkspace;
import dev.prreview.finding.FindingFilter;
import dev.prreview.review.Archive;
import dev.prreview.space.SpaceRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.*;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/admin/rules")
public class RuleController {
    public record Input(String content, String previousContent) {}
    public record RuleView(String id, String content, int triggered, int discarded) {}
    private final Supplier<RuleWorkspace> rules;
    private final Supplier<Archive> archive;

    @Autowired
    public RuleController(SpaceRegistry spaces) { rules = () -> spaces.current().rules(); archive = () -> spaces.current().archive(); }
    public RuleController(RuleWorkspace rules) { this(rules, null); }
    public RuleController(RuleWorkspace rules, Archive archive) { this.rules = () -> rules; this.archive = () -> archive; }

    @GetMapping
    public List<RuleView> list() throws IOException {
        Archive archive = this.archive.get();
        Map<String, FindingFilter.RuleStat> stats = archive == null ? Map.of() : archive.ruleStats();
        return rules.get().list().stream().map(r -> {
            var stat = stats.getOrDefault(r.id(), new FindingFilter.RuleStat(0, 0));
            return new RuleView(r.id(), r.content(), stat.triggered(), stat.discarded());
        }).toList();
    }

    @GetMapping("/stats")
    public Map<String, FindingFilter.RuleStat> stats() throws IOException {
        Archive archive = this.archive.get();
        return archive == null ? Map.of() : archive.ruleStats();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RuleWorkspace.Rule create(@RequestBody Input input) throws IOException {
        return rules.get().create(input.content());
    }

    @PutMapping("/{id}")
    public RuleWorkspace.Rule update(@PathVariable String id, @RequestBody Input input) throws IOException {
        return rules.get().update(id, input.previousContent(), input.content());
    }

    @DeleteMapping("/{id}")
    public ProbeResult delete(@PathVariable String id, @RequestBody Input input) throws IOException {
        rules.get().delete(id, input.previousContent());
        return ProbeResult.success("规则已删除。");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ProbeResult invalid(IllegalArgumentException e) { return ProbeResult.failure("INVALID_RULE",e.getMessage()); }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ProbeResult malformed() { return ProbeResult.failure("INVALID_REQUEST","请求格式错误。"); }

    @ExceptionHandler(NoSuchFileException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    ProbeResult missing() { return ProbeResult.failure("RULE_NOT_FOUND","该规则已不存在。"); }

    @ExceptionHandler(RuleWorkspace.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    ProbeResult conflict(RuleWorkspace.Conflict e) { return ProbeResult.failure("RULE_CHANGED",e.getMessage()); }

    @ExceptionHandler(IOException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    ProbeResult storage() { return ProbeResult.failure("STORAGE_ERROR","读写规则失败，请检查数据卷。"); }
}
