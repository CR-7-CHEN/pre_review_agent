package dev.prreview.platform;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.prreview.finding.LineFinding;
import dev.prreview.review.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class GitHubClientTest {
    static final String ROOT="/repos/owner/repo/";
    final ObjectMapper mapper=new ObjectMapper();
    final Queue<Step> script=new ConcurrentLinkedQueue<>();
    final List<Call> calls=new CopyOnWriteArrayList<>();
    final Pull pull=new Pull("owner/repo",3,"a".repeat(40));
    final String key="c".repeat(64);
    record Step(String method,String path,int status,Object result) {}
    record Call(String method,String path,JsonNode json,String auth) {}
    static final String BOT="review-user";
    static final String TOKEN="fixture-token";
    void me(){step("GET","/user",200,Map.of("login",BOT));}
    HttpServer server; GitHubClient client;
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",e->{
            var step=script.poll(); var path=e.getRequestURI().toString();
            var body=e.getRequestBody().readAllBytes();
            calls.add(new Call(e.getRequestMethod(),path,body.length==0?null:mapper.readTree(body),e.getRequestHeaders().getFirst("Authorization")));
            boolean ok=step!=null&&step.method().equals(e.getRequestMethod())&&step.path().equals(path);
            byte[] result=mapper.writeValueAsBytes(ok?step.result():Map.of("message","unexpected mocked request"));
            e.sendResponseHeaders(ok?step.status():500,result.length);
            try(var out=e.getResponseBody()) { out.write(result); }
        });
        server.start();
        client=new GitHubClient(mapper,TOKEN,URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"));
    }
    @AfterEach void stop() { server.stop(0); }
    void step(String method,String path,int status,Object json) { script.add(new Step(method,path,status,json)); }
    Map<String,Object> comment(int id,String login,String marker) {
        return Map.of("id",id,"user",Map.of("id",7,"login",login,"type","User"),"body","<!-- pr-review-agent:"+marker+" -->\nissue");
    }
    @Test void tokenChangesOnThePageApplyToTheNextRequestAndTheCachedLoginFollowsTheToken() throws Exception {
        var token=new java.util.concurrent.atomic.AtomicReference<>("first-token");
        var live=new GitHubClient(mapper,(java.util.function.Supplier<String>)token::get,URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"));
        step("GET","/user",200,Map.of("login","first-user"));
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=1",200,List.of());
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of());
        live.comments(pull);
        token.set("second-token");
        step("GET","/user",200,Map.of("login","second-user"));
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=1",200,List.of(comment(5,"second-user",key)));
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of());
        assertEquals(Map.of(key,5L),live.comments(pull));
        assertEquals("Bearer first-token",calls.get(0).auth());
        assertEquals("Bearer second-token",calls.get(calls.size()-1).auth());
        assertEquals(2,calls.stream().filter(c->"/user".equals(c.path())).count());
    }
    @Test void aStartedCommentPublicationKeepsItsCredentialsAcrossRotation() throws Exception {
        var requests=new java.util.concurrent.atomic.AtomicInteger();
        var live=new GitHubClient(mapper,()->requests.getAndIncrement()==0?"first-token":"second-token",
            URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"));
        step("POST",ROOT+"pulls/3/reviews",200,Map.of("id",101));
        step("GET","/user",200,Map.of("login","first-user"));
        step("GET",ROOT+"pulls/3/reviews/101/comments?per_page=100&page=1",200,List.of(comment(201,"first-user",key)));
        assertEquals(201,live.publishLine(pull,new LineFinding("A.java",4,"P1","R1","evidence","建议"),key));
        assertEquals(List.of("Bearer first-token","Bearer first-token","Bearer first-token"),
            calls.stream().map(Call::auth).toList());
        step("GET","/user",200,Map.of("login","second-user"));
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=1",200,List.of(comment(202,"second-user",key)));
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of());
        assertEquals(Map.of(key,202L),live.comments(pull));
        assertTrue(calls.subList(3,calls.size()).stream().allMatch(c->"Bearer second-token".equals(c.auth())));
    }
    @Test void missingTokenFailsWithAClearMessageAndNeverCallsGithub() {
        var none=new GitHubClient(mapper,(java.util.function.Supplier<String>)()->"",URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"));
        var error=assertThrows(GitHubClient.PlatformException.class,()->none.info(pull));
        assertTrue(error.getMessage().contains("尚未配置 GitHub 令牌"),error.getMessage());
        assertTrue(calls.isEmpty());
    }
    @Test void everySeverityCreatesCommentReviewAndReturnsActualInlineCommentId() throws Exception {
        for(int n=0;n<3;n++){
            String level="P"+n;
            step("POST",ROOT+"pulls/3/reviews",200,Map.of("id",101+n));
            if(n==0)me();
            step("GET",ROOT+"pulls/3/reviews/"+(101+n)+"/comments?per_page=100&page=1",200,List.of(comment(201+n,BOT,key)));
            assertEquals(201+n,client.publishLine(pull,new LineFinding("A.java",4,level,"R1","evidence","建议"),key));
            var request=calls.stream().filter(c->"POST".equals(c.method())).reduce((x,y)->y).get().json();
            assertEquals("COMMENT",request.path("event").asText()); assertEquals(pull.head(),request.path("commit_id").asText());
            var first=request.path("comments").get(0); assertEquals(4,first.path("line").asInt()); assertEquals("RIGHT",first.path("side").asText());
            assertTrue(first.path("body").asText().contains("["+level+"]"));
        }
        assertTrue(script.isEmpty());
    }
    @Test void scansAllPagesAndIgnoresOtherAuthorsAndUnmarkedText() throws Exception {
        List<Object> first=new ArrayList<>();
        for(int i=0;i<100;i++)first.add(Map.of("id",i+1,"user",Map.of("id",8,"login","someone","type","User"),"body",("<!-- pr-review-agent:"+key+" -->")+"x".repeat(8192)));
        me();
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=1",200,first);
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=2",200,List.of(comment(90,BOT,key)));
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of(comment(87,"someone","summary"),comment(91,BOT,"summary")));
        assertEquals(Map.of("summary",91L,key,90L),client.comments(pull));
        assertTrue(script.isEmpty());
    }
    @Test void replacesDeletedSummaryOnceOrUpdatesAnotherOwnedSummaryDiscoveredDuringRecovery() throws Exception {
        step("PATCH",ROOT+"issues/comments/44",404,Map.of());
        me();
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of(comment(44,"someone","summary")));
        step("POST",ROOT+"issues/3/comments",201,Map.of("id",45));
        assertEquals(45,client.summary(pull,44L,"summary"));
        step("PATCH",ROOT+"issues/comments/45",404,Map.of());
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of(comment(46,BOT,"summary")));
        step("PATCH",ROOT+"issues/comments/46",200,Map.of("id",46));
        assertEquals(46,client.summary(pull,45L,"latest"));
        assertEquals(1,calls.stream().filter(c->"POST".equals(c.method())).count());
        assertTrue(script.isEmpty());
    }
    @Test void everyRequestCarriesTheConfiguredToken() throws Exception {
        step("GET",ROOT+"pulls/3",200,Map.of("head",Map.of("sha","a".repeat(40),"ref","f","repo",Map.of("full_name","owner/repo")),
            "base",Map.of("sha","b".repeat(40),"ref","main"),"state","open","draft",false,"title","t","body","b"));
        client.info(pull);
        step("PATCH",ROOT+"issues/comments/44",200,Map.of("id",44));
        client.summary(pull,44L,"summary");
        assertEquals(2,calls.size());
        assertTrue(calls.stream().allMatch(c->("Bearer "+TOKEN).equals(c.auth())));
    }
    @Test void rejectedTokenFailsWithoutRetry() {
        step("PATCH",ROOT+"issues/comments/44",401,Map.of());
        assertThrows(GitHubClient.PlatformException.class,()->client.summary(pull,44L,"summary"));
        assertEquals(1,calls.size());
    }
    @Test void onlyCommentsFromTheTokenOwnerAreTrusted() throws Exception {
        me();
        step("GET",ROOT+"pulls/3/comments?per_page=100&page=1",200,List.of());
        step("GET",ROOT+"issues/3/comments?per_page=100&page=1",200,List.of(comment(1,"review-app","summary"),comment(2,"other-user","summary"),comment(3,BOT,"summary")));
        assertEquals(Map.of("summary",3L),client.comments(pull));
        assertEquals(1,calls.stream().filter(c->c.path().equals("/user")).count());
    }
    @Test void failuresAreReportedByCategoryWithoutCredentials() {
        var expected=new LinkedHashMap<Integer,String>();
        expected.put(401,"令牌无效或已过期");expected.put(403,"权限不足");expected.put(404,"无权访问该仓库");expected.put(500,"HTTP 500");
        expected.forEach((status,text)->{
            step("GET",ROOT+"pulls/3",status,Map.of());
            var error=assertThrows(GitHubClient.PlatformException.class,()->client.info(pull));
            assertTrue(error.getMessage().contains(text),error.getMessage());
            assertFalse(error.getMessage().contains("Bearer"));
        });
    }
    @Test void uncertainPatchFailureNeverFallsBackToCreatingAnExtraComment() {
        step("PATCH",ROOT+"issues/comments/44",503,Map.of());
        assertThrows(GitHubClient.PlatformException.class,()->client.summary(pull,44L,"summary"));
        assertEquals(1,calls.size());
    }
    @Test void publishLinesBatchesMultipleFindingsIntoOneReviewAndWrapsEvidenceInDynamicFence() throws Exception {
        String k1="1".repeat(64),k2="2".repeat(64),k3="3".repeat(64);
        var items=List.of(
            new PlatformClient.LineComment(new LineFinding("A.java",4,"P1","R1","List<String> list = null;","避免返回 null"),k1,null),
            new PlatformClient.LineComment(new LineFinding("B.java",9,"P2","R4","String md = \"```\\nhi\\n```\";","复用模板工具"),k2,null),
            new PlatformClient.LineComment(new LineFinding("C.java",12,"P0","R2","to**en","移除硬编码密钥"),k3,null)
        );
        step("POST",ROOT+"pulls/3/reviews",200,Map.of("id",501));
        me();
        step("GET",ROOT+"pulls/3/reviews/501/comments?per_page=100&page=1",200,
            List.of(comment(601,BOT,k1),comment(602,BOT,k2),comment(603,BOT,k3)));
        Map<String,Long> ids=new LinkedHashMap<>();
        client.publishLines(pull,items,(c,id)->ids.put(c.marker(),id));
        assertEquals(Map.of(k1,601L,k2,602L,k3,603L),ids);
        assertEquals(1,calls.stream().filter(c->"POST".equals(c.method())).count());
        var posted=calls.stream().filter(c->"POST".equals(c.method())).findFirst().get().json().path("comments");
        assertEquals(3,posted.size());
        assertTrue(posted.get(0).path("body").asText().contains("```\nList<String> list = null;\n```"));
        assertTrue(posted.get(1).path("body").asText().contains("````\nString md = \"```\\nhi\\n```\";\n````"));
        assertTrue(script.isEmpty());
    }
    @Test void publishLinesChunksReviewsWhenExceedingSingleReviewBatchSize() throws Exception {
        int total=GitHubClient.MAX_REVIEW_COMMENTS+2;
        List<PlatformClient.LineComment> items=new ArrayList<>();
        List<Object> firstReply=new ArrayList<>(),secondReply=new ArrayList<>();
        for(int i=0;i<total;i++) {
            String marker=String.format("%064x",i+1);
            items.add(new PlatformClient.LineComment(new LineFinding("A.java",i+1,"P2","R6","code"+i,"建议"+i),marker,null));
            if(i<GitHubClient.MAX_REVIEW_COMMENTS) firstReply.add(comment(1000+i,BOT,marker));
            else secondReply.add(comment(1000+i,BOT,marker));
        }
        step("POST",ROOT+"pulls/3/reviews",200,Map.of("id",701));
        me();
        step("GET",ROOT+"pulls/3/reviews/701/comments?per_page=100&page=1",200,firstReply);
        step("POST",ROOT+"pulls/3/reviews",200,Map.of("id",702));
        step("GET",ROOT+"pulls/3/reviews/702/comments?per_page=100&page=1",200,secondReply);
        Map<String,Long> ids=new LinkedHashMap<>();
        client.publishLines(pull,items,(c,id)->ids.put(c.marker(),id));
        assertEquals(total,ids.size());
        var posts=calls.stream().filter(c->"POST".equals(c.method())).toList();
        assertEquals(2,posts.size());
        assertEquals(GitHubClient.MAX_REVIEW_COMMENTS,posts.get(0).json().path("comments").size());
        assertEquals(2,posts.get(1).json().path("comments").size());
        assertTrue(script.isEmpty());
    }
}
