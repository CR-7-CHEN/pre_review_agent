package dev.prreview.admin;

import dev.prreview.agent.RuleWorkspace;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.List;

@RestController
@RequestMapping("/api/admin/rules")
public class RuleController {
    public record Input(String content, String previousContent) {}
    private final RuleWorkspace rules;
    public RuleController(RuleWorkspace rules) { this.rules = rules; }

    @GetMapping
    public List<RuleWorkspace.Rule> list() throws IOException { return rules.list(); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RuleWorkspace.Rule create(@RequestBody Input input) throws IOException {
        return rules.create(input.content());
    }

    @PutMapping("/{id}")
    public RuleWorkspace.Rule update(@PathVariable String id, @RequestBody Input input) throws IOException {
        return rules.update(id, input.previousContent(), input.content());
    }

    @DeleteMapping("/{id}")
    public ProbeResult delete(@PathVariable String id, @RequestBody Input input) throws IOException {
        rules.delete(id, input.previousContent());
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
