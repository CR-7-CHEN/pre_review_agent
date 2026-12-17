package dev.prreview.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.ModelSettings;
import dev.prreview.finding.*;
import dev.prreview.tools.ReviewTools;
import dev.prreview.workspace.SafeFiles;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
            Path fixture=options.containsKey("--fixture-response")?Path.of(options.get("--fixture-response")):null;
            Model liveModel=null;
            if(fixture==null) {
                String url=required("V0_MODEL_BASE_URL"),model=required("V0_MODEL_ID"),key=required("V0_MODEL_API_KEY");
                if(!url.startsWith("https://"))throw new IllegalArgumentException();
                liveModel=ModelReview.model(new ModelSettings(url,model,key));
            }
            Map<String,Object> output=execute(directory,fixture,liveModel);
            System.out.println(new ObjectMapper().writeValueAsString(output));
            return 0;
        } catch(NoRulesCli e) {
            System.err.println("本地评审未执行：未配置评审规则。");
            return 1;
        } catch(Exception e) {
            System.err.println("本地评审失败：检查参数、files.json/pr.json、模型环境变量及结构化响应。");
            return 1;
        }
    }
    static Map<String,Object> execute(Path directory,Path fixtureResponse,Model liveModel)throws Exception {
        var mapper=new ObjectMapper();
        List<ChangedFile> all=mapper.readValue(directory.resolve("files.json").toFile(),new TypeReference<List<ChangedFile>>(){});
        Map<String,Object> info=mapper.readValue(directory.resolve("pr.json").toFile(),new TypeReference<Map<String,Object>>(){});
        var selected=DiffSelection.select(all,40,4000);
        Path temporary=Files.createTempDirectory("pr-review-v0-");
        try {
            RuleWorkspace workspace=new RuleWorkspace(temporary);
            var repoRules=RepoRuleLoader.load("local/sample",loadLocalRepoRules(directory));
            RuleWorkspace.Snapshot ruleSnapshot=workspace.snapshot().withRepoRules(repoRules);
            if(ruleSnapshot.ruleIds().isEmpty())throw new NoRulesCli();
            Path source=Files.isDirectory(directory.resolve("snippets"))?directory.resolve("snippets"):Files.createDirectory(temporary.resolve("source"));
            ReviewTools tools=new ReviewTools(new SafeFiles(source,24000,50),info,selected.files(),selected.files(),all,24000);
            AtomicInteger calls=new AtomicInteger();
            var deadline=java.time.Instant.now().plus(Duration.ofMinutes(8));
            SubagentReview.Result subResult;
            if(fixtureResponse!=null) {
                subResult=new SubagentReview.Result(mapper.readValue(fixtureResponse.toFile(),Findings.class),List.of());
            } else {
                subResult=new SubagentReview(mapper).run(liveModel,tools,temporary,workspace.subagentsDirectory(),
                    ruleSnapshot,selected.files(),"v0#1",List.of(),12,Duration.ofMinutes(8),calls,new InMemoryAgentStateStore());
            }
            var filtered=new FindingFilter().filter(subResult.findings(),selected.files(),all,Set.of(),0,ruleSnapshot.ruleIds());
            var metrics=subResult.metrics();
            String failure=subResult.partialFailure();
            Map<String,Object> output=new LinkedHashMap<>();
            if(fixtureResponse==null) {
                var verified=new VerifierAgent(mapper,ModelGate.unlimited()).verify(()->liveModel,tools,temporary,ruleSnapshot,
                    subResult,filtered,12,deadline,calls,()->true);
                verified.throwIfFatal();
                filtered=verified.filtered();
                metrics=verified.metrics();
                output.put("verifications",verified.records());
                if(!verified.failure().isEmpty())failure=failure.isEmpty()?verified.failure():failure+"；"+verified.failure();
            }
            List<String> discarded=new ArrayList<>(filtered.discarded());
            discarded.addAll(subResult.discarded());
            var ruleStats=FindingFilter.mergeOutOfScope(filtered.ruleStats(),subResult.outOfScope(),ruleSnapshot.ruleIds());
            Map<String,String> skipped=new LinkedHashMap<>(selected.skipped());skipped.putAll(tools.skipped());
            output.put("lineFindings",filtered.lines().stream().map(FindingFilter.AcceptedLine::finding).toList());
            output.put("prFindings",filtered.prFindings());
            output.put("discarded",List.copyOf(discarded));
            output.put("skipped",skipped);
            output.put("modelCalls",calls.get());
            output.put("mode",fixtureResponse!=null?"fixture":"live");
            output.put("status",failure.isEmpty()?"SUCCESS":"PARTIAL");
            if(!failure.isEmpty())output.put("partialFailure",failure);
            output.put("ruleStats",ruleStats);
            output.put("subagents",metrics);
            return output;
        } finally {
            try(var paths=Files.walk(temporary)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        }
    }
    private static Map<String,String> loadLocalRepoRules(Path directory)throws IOException {
        Path root=directory.toRealPath();
        Path parent=root.resolve(".pr-review");
        Path rulesDir=parent.resolve("rules");
        if(!Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS) ||
           !Files.isDirectory(rulesDir,LinkOption.NOFOLLOW_LINKS) || !rulesDir.toRealPath().equals(rulesDir))return Map.of();
        Map<String,String> loaded=new LinkedHashMap<>();
        try(var stream=Files.newDirectoryStream(rulesDir,"*.md")) {
            for(Path file:stream) {
                if(SafeFiles.sensitive(file.getFileName().toString()))continue;
                if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>64*1024)continue;
                loaded.put(file.getFileName().toString(),Files.readString(file,StandardCharsets.UTF_8));
            }
        }
        return loaded;
    }
    private static String required(String name) {
        String value=System.getenv(name);if(value==null||value.isBlank())throw new IllegalArgumentException();return value;
    }
    private static final class NoRulesCli extends RuntimeException {}
}
