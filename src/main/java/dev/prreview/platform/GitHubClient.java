package dev.prreview.platform;

import com.fasterxml.jackson.databind.*;
import dev.prreview.admin.BoundedHttp;
import dev.prreview.finding.LineFinding;
import dev.prreview.review.*;
import org.springframework.stereotype.Component;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;

@Component
public class GitHubClient implements PlatformClient {
    private static final int PAGE_SIZE=100;
    static final int MAX_REVIEW_COMMENTS=50;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String tag;
    private final Pattern summaryMarker,inlineMarker;
    private final ObjectMapper mapper;
    private final java.util.function.Supplier<String> tokens;
    private final URI apiRoot;
    private volatile Identity identity;
    private record Identity(String token,String login) {
        @Override public String toString(){return "Identity[redacted]";}
    }
    @org.springframework.beans.factory.annotation.Autowired
    public GitHubClient(ObjectMapper mapper,dev.prreview.admin.SettingsService settings){this(mapper,(java.util.function.Supplier<String>)settings::githubToken,URI.create("https://api.github.com/"));}
    GitHubClient(ObjectMapper mapper,String token,URI apiRoot){this(mapper,(java.util.function.Supplier<String>)()->token,apiRoot);}
    GitHubClient(ObjectMapper mapper,java.util.function.Supplier<String> tokens,URI apiRoot){this(mapper,tokens,apiRoot,1);}
    GitHubClient(ObjectMapper mapper,java.util.function.Supplier<String> tokens,URI apiRoot,int spaceId){
        this.mapper=mapper;this.tokens=tokens;this.apiRoot=apiRoot;
        tag=PlatformClient.spaceTag(spaceId);summaryMarker=PlatformClient.summaryMarker(tag);inlineMarker=PlatformClient.inlineMarker(tag);
    }
    public static GitHubClient forSpace(ObjectMapper mapper,dev.prreview.admin.SettingsService settings,int spaceId) {
        return new GitHubClient(mapper,settings::githubToken,URI.create("https://api.github.com/"),spaceId);
    }
    private String token() {
        String token=tokens.get();
        if(token==null||token.isBlank())throw new PlatformException("尚未配置 GitHub 令牌，请在管理页填写");
        return token;
    }
    private HttpResponse<byte[]> send(String token,String method,String path,Object body) throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(apiRoot.resolve(path))
            .timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+token)
            .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28");
        b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if(body!=null)b.header("Content-Type","application/json");
        return BoundedHttp.send(HTTP,b.build(),4*1024*1024);
    }
    private JsonNode request(String token,String method,String path,Object body) throws Exception {return call(token,method,"repos/"+path,body);}
    private JsonNode call(String token,String method,String path,Object body) throws Exception {
        var response=send(token,method,path,body);
        if(response.statusCode()<200||response.statusCode()>=300)throw new PlatformException(response.statusCode());
        try {
            var json=mapper.readTree(response.body());
            if(json==null)throw new PlatformException(502);
            return json;
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new PlatformException(502);}
    }
    private String login(String token)throws Exception {
        Identity known=identity;
        if(known!=null&&token.equals(known.token()))return known.login();
        String name=call(token,"GET","user",null).path("login").asText("");
        if(!name.matches("[A-Za-z0-9-]{1,39}"))throw new PlatformException(502);
        identity=new Identity(token,name);
        return name;
    }
    public Info info(Pull p)throws Exception {
        JsonNode n=request(token(),"GET",p.repository()+"/pulls/"+p.number(),null);
        String head=n.path("head").path("sha").asText(), base=n.path("base").path("sha").asText();
        if(!base.matches("[a-f0-9]{40}"))throw new PlatformException(502);
        return new Info(new Pull(p.repository(),p.number(),head),base,n.path("title").asText(""),n.path("body").asText(""),
            n.path("head").path("ref").asText(),n.path("base").path("ref").asText(),
            "open".equals(n.path("state").asText()),n.path("draft").asBoolean(),
            !n.path("head").path("repo").path("full_name").asText().equalsIgnoreCase(p.repository()));
    }
    public Map<String,Long> comments(Pull p)throws Exception {
        String token=token();
        Map<String,Long> found=scan(token,p.repository()+"/pulls/"+p.number()+"/comments",inlineMarker);
        found.putAll(scan(token,p.repository()+"/issues/"+p.number()+"/comments",summaryMarker));
        return found;
    }
    private static long positiveId(JsonNode response) {
        long id=response.path("id").asLong();if(id<=0)throw new PlatformException(502);return id;
    }
    private Map<String,Long> scan(String token,String endpoint,Pattern pattern)throws Exception {
        String self=login(token);
        Map<String,Long> found=new HashMap<>();
        for(int page=1;;page++) {
            JsonNode items=request(token,"GET",endpoint+"?per_page="+PAGE_SIZE+"&page="+page,null);
            if(!items.isArray())throw new PlatformException(502);
            for(JsonNode item:items) {
                JsonNode user=item.path("user");
                if(!self.equalsIgnoreCase(user.path("login").asText()))continue;
                Matcher marker=pattern.matcher(item.path("body").asText());
                if(marker.find())found.putIfAbsent(marker.group(1),positiveId(item));
            }
            if(items.size()<PAGE_SIZE)return found;
        }
    }
    @Override
    public int linePublishBatchSize(Pull p) { return MAX_REVIEW_COMMENTS; }
    public long publishLine(Pull p,LineFinding f,String key)throws Exception {
        long[] published=new long[1];
        publishLines(p,List.of(new LineComment(f,key,null)),(c,id)->published[0]=id);
        return published[0];
    }
    @Override
    public void publishLines(Pull p,List<LineComment> comments,PublishedCallback onPublished)throws Exception {
        if(comments==null||comments.isEmpty())return;
        String token=token();
        String endpoint=p.repository()+"/pulls/"+p.number()+"/reviews";
        for(int offset=0;offset<comments.size();offset+=MAX_REVIEW_COMMENTS) {
            List<LineComment> batch=comments.subList(offset,Math.min(comments.size(),offset+MAX_REVIEW_COMMENTS));
            List<Map<String,Object>> payloadComments=batch.stream()
                .map(c->Map.<String,Object>of("path",c.finding().path(),"line",c.finding().line(),"side","RIGHT",
                    "body",PlatformClient.inlineComment(c.finding(),tag+c.marker())))
                .toList();
            JsonNode result=request(token,"POST",endpoint,
                Map.of("commit_id",p.head(),"event","COMMENT","body","自动评审","comments",payloadComments));
            Map<String,Long> created=scan(token,endpoint+"/"+positiveId(result)+"/comments",inlineMarker);
            for(LineComment c:batch) {
                Long id=created.get(c.marker());
                if(id==null)throw new PlatformException(502);
                onPublished.accept(c,id);
            }
        }
    }
    public long summary(Pull p,Long id,String text)throws Exception {
        String token=token();
        String body="<!-- pr-review-agent:"+tag+"summary -->\n"+text;
        var payload=Map.of("body",body);
        String endpoint=p.repository()+"/issues/"+p.number()+"/comments";
        if(id!=null) {
            try {return positiveId(request(token,"PATCH",p.repository()+"/issues/comments/"+id,payload));}
            catch(PlatformException e) {if(e.status!=404)throw e;}
            Long replacement=scan(token,endpoint,summaryMarker).get("summary");
            if(replacement!=null)return positiveId(request(token,"PATCH",p.repository()+"/issues/comments/"+replacement,payload));
        }
        return positiveId(request(token,"POST",endpoint,payload));
    }
    public static class PlatformException extends PlatformClient.PlatformException {
        private final int status;
        public PlatformException(int status){super(describe(status)+"（HTTP "+status+"）");this.status=status;}
        public PlatformException(String message){super(message);this.status=0;}
        private static String describe(int status) {
            return switch(status) {
                case 401->"GitHub 令牌无效或已过期";
                case 403->"GitHub 令牌权限不足，或请求被限流";
                case 404->"GitHub 令牌无权访问该仓库，或 PR 不存在";
                default->"GitHub 请求失败";
            };
        }
    }
}
