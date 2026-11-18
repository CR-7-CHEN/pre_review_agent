package dev.prreview.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.ModelSettings;
import dev.prreview.finding.*;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class ReviewCli {
    private ReviewCli(){}
    public static int run(String[] args) {
        try {
            Map<String,String> options=new HashMap<>();
            for(int i=0;i<args.length;i+=2) {
                if(i+1>=args.length||!Set.of("--review-dir","--fixture-response").contains(args[i])||options.put(args[i],args[i+1])!=null)
                    throw new IllegalArgumentException();
            }
            Path directory=Path.of(Objects.requireNonNull(options.get("--review-dir"))).toAbsolutePath().normalize();
            var mapper=new ObjectMapper();
            List<ChangedFile> all=mapper.readValue(directory.resolve("files.json").toFile(),new TypeReference<List<ChangedFile>>(){});
            Map<String,Object> info=mapper.readValue(directory.resolve("pr.json").toFile(),new TypeReference<Map<String,Object>>(){});
            var selected=DiffSelection.select(all,40,4000);
            Path temporary=Files.createTempDirectory("pr-review-v0-");
            try {
                RuleWorkspace.Snapshot ruleSnapshot=new RuleWorkspace(temporary).snapshot();
                if(ruleSnapshot.ruleIds().isEmpty()){
                    System.err.println("本地评审未执行：未配置评审规则。");
                    return 1;
                }
                Path source=Files.isDirectory(directory.resolve("snippets"))?directory.resolve("snippets"):Files.createDirectory(temporary.resolve("source"));
                ReviewTools tools=new ReviewTools(new SafeFiles(source,24000,50),info,selected.files(),selected.files(),all,24000);
                AtomicInteger calls=new AtomicInteger();
                Findings findings;
                if(options.containsKey("--fixture-response")) findings=mapper.readValue(Path.of(options.get("--fixture-response")).toFile(),Findings.class);
                else {
                    String url=required("V0_MODEL_BASE_URL"),model=required("V0_MODEL_ID"),key=required("V0_MODEL_API_KEY");
                    if(!url.startsWith("https://"))throw new IllegalArgumentException();
                    findings=new ModelReview(mapper).run(ModelReview.model(new ModelSettings(url,model,key)),tools,temporary,
                        ruleSnapshot.prompt(),"v0#1",List.of(),12,Duration.ofMinutes(8),calls,new InMemoryAgentStateStore());
                }
                var filtered=new FindingFilter().filter(findings,selected.files(),all,Set.of(),0,ruleSnapshot.ruleIds());
                Map<String,String> skipped=new LinkedHashMap<>(selected.skipped());skipped.putAll(tools.skipped());
                System.out.println(mapper.writeValueAsString(Map.of("lineFindings",filtered.lines().stream().map(FindingFilter.AcceptedLine::finding).toList(),
                    "prFindings",filtered.prFindings(),"discarded",filtered.discarded(),"skipped",skipped,"modelCalls",calls.get(),
                    "mode",options.containsKey("--fixture-response")?"fixture":"live")));
            } finally {
                try(var paths=Files.walk(temporary)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
            }
            return 0;
        } catch(Exception e) {
            System.err.println("本地评审失败：检查参数、files.json/pr.json、模型环境变量及结构化响应。");
            return 1;
        }
    }
    private static String required(String name) {
        String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalArgumentException();return value;
    }
}
