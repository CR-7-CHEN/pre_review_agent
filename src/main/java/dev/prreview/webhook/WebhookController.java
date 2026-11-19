package dev.prreview.webhook;

import com.fasterxml.jackson.databind.*;
import dev.prreview.review.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
public class WebhookController {
    private final Policy policy;
    private final dev.prreview.admin.SettingsService settings;
    private final JobQueue queue;
    private final ObjectMapper mapper;
    public WebhookController(Policy policy,dev.prreview.admin.SettingsService settings,JobQueue queue,ObjectMapper mapper){this.policy=policy;this.settings=settings;this.queue=queue;this.mapper=mapper;}
    @PostMapping("/webhook/github")
    public ResponseEntity<Map<String,String>> receive(HttpServletRequest request)throws Exception {
        byte[] body=request.getInputStream().readNBytes(2*1024*1024+1);
        if(body.length>2*1024*1024)return response(413,"too_large");
        String secret=settings.webhookSecret();
        if(secret.isBlank())return response(503,"not_configured");
        String signature=request.getHeader("X-Hub-Signature-256");
        if(!verified(body,signature,secret))return response(401,"invalid_signature");
        if(!"pull_request".equals(request.getHeader("X-GitHub-Event")))return response(200,"ignored");
        String delivery=request.getHeader("X-GitHub-Delivery");
        if(delivery==null||!delivery.matches("[A-Za-z0-9-]{1,128}"))return response(400,"invalid_delivery");
        JsonNode event;
        try{event=mapper.readTree(body);}catch(com.fasterxml.jackson.core.JsonProcessingException e){return response(400,"invalid_json");}
        if(event==null)return response(400,"invalid_event");
        String repo=event.path("repository").path("full_name").asText().toLowerCase(Locale.ROOT);
        if(!settings.repositories().contains(repo))return response(200,"ignored");
        String action=event.path("action").asText();
        boolean closed="closed".equals(action);
        if(!closed&&!Set.of("opened","synchronize","reopened","ready_for_review").contains(action))return response(200,"ignored");
        var pr=event.path("pull_request");
        if(!closed&&(pr.path("draft").asBoolean()||(!policy.forks&&!repo.equals(pr.path("head").path("repo").path("full_name").asText().toLowerCase(Locale.ROOT)))))
            return response(200,"ignored");
        Pull pull;
        try{pull=new Pull(repo,event.path("number").asInt(),pr.path("head").path("sha").asText());}
        catch(IllegalArgumentException e){return response(400,"invalid_pr");}
        queue.enqueue(delivery,pull,closed);
        return response(202,"accepted");
    }
    private boolean verified(byte[] body,String value,String secret)throws Exception {
        if(value==null||!value.matches("sha256=[a-fA-F0-9]{64}"))return false;
        var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
        return MessageDigest.isEqual(mac.doFinal(body),HexFormat.of().parseHex(value.substring(7)));
    }
    private ResponseEntity<Map<String,String>> response(int status,String value){return ResponseEntity.status(status).body(Map.of("status",value));}
}
