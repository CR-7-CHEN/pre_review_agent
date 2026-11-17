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
    private static final Pattern SUMMARY=Pattern.compile("^<!-- pr-review-agent:(summary) -->");
    private static final Pattern INLINE=Pattern.compile("^<!-- pr-review-agent:([a-f0-9]{64}) -->");
    private final ObjectMapper mapper;
    private final String token;
    private final URI apiRoot;
    private volatile String login;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
    @org.springframework.beans.factory.annotation.Autowired
    public GitHubClient(ObjectMapper mapper,Policy policy){this(mapper,policy.githubToken,URI.create("https://api.github.com/"));}
    GitHubClient(ObjectMapper mapper,String token,URI apiRoot){this.mapper=mapper;this.token=token;this.apiRoot=apiRoot;}
    private HttpResponse<byte[]> send(String method,String path,Object body) throws Exception {
        HttpRequest.Builder b=HttpRequest.newBuilder(apiRoot.resolve(path))
            .timeout(Duration.ofSeconds(30)).header("Authorization","Bearer "+token)
            .header("Accept","application/vnd.github+json").header("X-GitHub-Api-Version","2022-11-28");
        b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if(body!=null)b.header("Content-Type","application/json");
        return BoundedHttp.send(http,b.build(),4*1024*1024);
    }
    private JsonNode request(String method,String path,Object body) throws Exception {return call(method,"repos/"+path,body);}
    private JsonNode call(String method,String path,Object body) throws Exception {
        var response=send(method,path,body);
        if(response.statusCode()<200||response.statusCode()>=300)throw new PlatformException(response.statusCode());
        try {
            var json=mapper.readTree(response.body());
            if(json==null)throw new PlatformException(502);
            return json;
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new PlatformException(502);}
    }
    private String login()throws Exception {
        String known=login;
        if(known!=null)return known;
        String name=call("GET","user",null).path("login").asText("");
        if(!name.matches("[A-Za-z0-9-]{1,39}"))throw new PlatformException(502);
        return login=name;
    }
    public Info info(Pull p)throws Exception {
        JsonNode n=request("GET",p.repository()+"/pulls/"+p.number(),null);
        String head=n.path("head").path("sha").asText(), base=n.path("base").path("sha").asText();
        if(!base.matches("[a-f0-9]{40}"))throw new PlatformException(502);
        return new Info(new Pull(p.repository(),p.number(),head),base,n.path("title").asText(""),n.path("body").asText(""),
            n.path("head").path("ref").asText(),n.path("base").path("ref").asText(),
            "open".equals(n.path("state").asText()),n.path("draft").asBoolean(),
            !n.path("head").path("repo").path("full_name").asText().equalsIgnoreCase(p.repository()));
    }
    public Map<String,Long> comments(Pull p)throws Exception {
        Map<String,Long> found=scan(p.repository()+"/pulls/"+p.number()+"/comments",INLINE);
        found.putAll(scan(p.repository()+"/issues/"+p.number()+"/comments",SUMMARY));
        return found;
    }
    private static long positiveId(JsonNode response) {
        long id=response.path("id").asLong();if(id<=0)throw new PlatformException(502);return id;
    }
    private Map<String,Long> scan(String endpoint,Pattern pattern)throws Exception {
        String self=login();
        Map<String,Long> found=new HashMap<>();
        for(int page=1;;page++) {
            JsonNode items=request("GET",endpoint+"?per_page="+PAGE_SIZE+"&page="+page,null);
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
    public long publishLine(Pull p,LineFinding f,String key)throws Exception {
        String body="<!-- pr-review-agent:"+key+" -->\n**["+f.severity()+"]["+f.rule()+"]** "+f.suggestion()+"\n\n证据：\n\n"+f.evidence();
        String endpoint=p.repository()+"/pulls/"+p.number()+"/reviews";
        JsonNode result=request("POST",endpoint,
            Map.of("commit_id",p.head(),"event","COMMENT","body","自动评审","comments",List.of(
                Map.of("path",f.path(),"line",f.line(),"side","RIGHT","body",body))));
        Long id=scan(endpoint+"/"+positiveId(result)+"/comments",INLINE).get(key);
        if(id==null)throw new PlatformException(502);
        return id;
    }
    public long summary(Pull p,Long id,String text)throws Exception {
        String body="<!-- pr-review-agent:summary -->\n"+text;
        var payload=Map.of("body",body);
        String endpoint=p.repository()+"/issues/"+p.number()+"/comments";
        if(id!=null) {
            try {return positiveId(request("PATCH",p.repository()+"/issues/comments/"+id,payload));}
            catch(PlatformException e) {if(e.status!=404)throw e;}
            Long replacement=scan(endpoint,SUMMARY).get("summary");
            if(replacement!=null)return positiveId(request("PATCH",p.repository()+"/issues/comments/"+replacement,payload));
        }
        return positiveId(request("POST",endpoint,payload));
    }
    public static class PlatformException extends RuntimeException {
        private final int status;
        public PlatformException(int status){super(describe(status)+"（HTTP "+status+"）");this.status=status;}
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
