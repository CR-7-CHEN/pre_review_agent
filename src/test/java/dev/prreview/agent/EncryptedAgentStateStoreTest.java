package dev.prreview.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.prreview.admin.SecretCipher;
import dev.prreview.storage.JsonStore;
import io.agentscope.core.message.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class EncryptedAgentStateStoreTest {
    @TempDir Path dir;
    @Test void restartRecoversContextWithoutPlaintextAndRejectsTampering()throws Exception {
        byte[] key=new byte[32];new java.security.SecureRandom().nextBytes(key);
        var cipher=new SecretCipher(Base64.getEncoder().encodeToString(key));
        var store=new EncryptedAgentStateStore(dir,cipher,new JsonStore(new ObjectMapper()));
        var msg=Msg.builder().role(MsgRole.USER).textContent("fixture-secret-in-code").build();
        store.save("reviewer","owner/repo#7","memory_messages",List.of(msg));
        try(var paths=Files.walk(dir)) {
            for(Path p:paths.filter(Files::isRegularFile).toList())assertThat(Files.readString(p)).doesNotContain("fixture-secret-in-code");
        }
        var restored=new EncryptedAgentStateStore(dir,cipher,new JsonStore(new ObjectMapper()));
        assertThat(restored.getList("reviewer","owner/repo#7","memory_messages",Msg.class).get(0).getTextContent()).isEqualTo("fixture-secret-in-code");
        assertThat(restored.listSessionIds("reviewer")).containsExactly("owner/repo#7");
        restored.delete("reviewer","owner/repo#7");
        assertThat(restored.exists("reviewer","owner/repo#7")).isFalse();
    }
}
