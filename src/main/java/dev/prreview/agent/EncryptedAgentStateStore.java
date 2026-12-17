package dev.prreview.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.prreview.admin.SecretCipher;
import dev.prreview.storage.DatabaseStore;
import dev.prreview.storage.JsonStore;
import io.agentscope.core.state.*;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class EncryptedAgentStateStore implements AgentStateStore {
    private final Path root;
    private final SecretCipher cipher;
    private final JsonStore store;
    private final DatabaseStore db;
    public record Envelope(String payload) {}
    public EncryptedAgentStateStore(Path root,SecretCipher cipher,JsonStore store) {
        this(root,cipher,store,null);
    }
    public EncryptedAgentStateStore(Path root,SecretCipher cipher,JsonStore store,DatabaseStore db) {
        this.root=root.toAbsolutePath().normalize();this.cipher=cipher;this.store=store;this.db=db;
    }
    private static String encode(String text){return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));}
    private Path directory(String user,String session){return root.resolve(encode(user==null?"anonymous":user)).resolve(encode(session));}
    private Path file(String user,String session,String key){return directory(user,session).resolve(encode(key)+".json");}
    private String purpose(String user,String session,String key){return "agent:"+user+":"+session+":"+key;}
    private void write(String user,String session,String key,Object value) {
        String encrypted=cipher.encrypt(JsonUtils.getJsonCodec().toJson(value),purpose(user,session,key));
        if(db!=null) { db.saveAgentState(user,session,key,encrypted); return; }
        try {store.write(file(user,session,key),new Envelope(encrypted));}
        catch(java.io.IOException e){throw new IllegalStateException("会话状态保存失败");}
    }
    private Optional<String> read(String user,String session,String key) {
        if(db!=null) return db.loadAgentState(user,session,key).map(v->cipher.decrypt(v,purpose(user,session,key)));
        try {return store.read(file(user,session,key),Envelope.class).map(v->cipher.decrypt(v.payload(),purpose(user,session,key)));}
        catch(java.io.IOException e){throw new IllegalStateException("会话状态读取失败");}
    }
    @Override public synchronized void save(String user,String session,String key,State value){write(user,session,key,value);}
    @Override public synchronized void save(String user,String session,String key,List<? extends State> values){write(user,session,key,values);}
    @Override public synchronized <T extends State> Optional<T> get(String user,String session,String key,Class<T> type){
        return read(user,session,key).map(json->JsonUtils.getJsonCodec().fromJson(json,type));
    }
    @Override public synchronized <T extends State> List<T> getList(String user,String session,String key,Class<T> type) {
        var json=read(user,session,key);if(json.isEmpty())return List.of();
        List<Object> values=JsonUtils.getJsonCodec().fromJson(json.get(),new TypeReference<List<Object>>(){});
        return values.stream().map(v->JsonUtils.getJsonCodec().fromJson(JsonUtils.getJsonCodec().toJson(v),type)).toList();
    }
    @Override public synchronized boolean exists(String user,String session){
        if(db!=null) return db.existsAgentSession(user,session);
        return Files.isDirectory(directory(user,session));
    }
    @Override public synchronized void delete(String user,String session) {
        if(db!=null) { db.deleteAgentSession(user,session); return; }
        Path dir=directory(user,session);if(!Files.isDirectory(dir))return;
        try(var paths=Files.walk(dir)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
        catch(java.io.IOException e){throw new IllegalStateException("会话状态清理失败");}
    }
    @Override public synchronized void delete(String user,String session,String key) {
        if(db!=null) { db.deleteAgentState(user,session,key); return; }
        try{Files.deleteIfExists(file(user,session,key));}catch(java.io.IOException e){throw new IllegalStateException("会话状态清理失败");}
    }
    @Override public synchronized Set<String> listSessionIds(String user) {
        if(db!=null) return db.listAgentSessionIds(user);
        Path dir=root.resolve(encode(user==null?"anonymous":user));if(!Files.isDirectory(dir))return Set.of();
        Set<String> result=new HashSet<>();
        try(var paths=Files.list(dir)){for(Path p:paths.filter(Files::isDirectory).toList())
            result.add(new String(Base64.getUrlDecoder().decode(p.getFileName().toString()),StandardCharsets.UTF_8));}
        catch(java.io.IOException e){throw new IllegalStateException("会话状态读取失败");}
        return result;
    }
}
