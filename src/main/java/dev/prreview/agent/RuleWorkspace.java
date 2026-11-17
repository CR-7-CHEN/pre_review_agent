package dev.prreview.agent;

import java.nio.file.*;
import java.io.*;
import java.util.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

public class RuleWorkspace {
    private final Path dir;
    public RuleWorkspace(Path data)throws IOException {
        dir=data.resolve("rules");Files.createDirectories(dir.resolve("skills"));
        var resolver=new PathMatchingResourcePatternResolver();
        for(String group:List.of("","skills/"))for(var resource:resolver.getResources("classpath*:workspace-default/"+group+"*.md")) {
            Path target=dir.resolve(group+Objects.requireNonNull(resource.getFilename()));
            if(!Files.exists(target))try(var in=resource.getInputStream()){Files.copy(in,target);}
        }
    }
    public String read()throws IOException {
        StringBuilder text=new StringBuilder(Files.readString(dir.resolve("AGENTS.md")));
        try(var files=Files.list(dir.resolve("skills"))) {
            var rules=files.filter(p->p.toString().endsWith(".md")).sorted().toList();
            if(rules.size()!=6)throw new IOException("六条评审规则不完整");
            for(Path rule:rules)text.append("\n").append(Files.readString(rule));
        }
        return text.toString();
    }
}
