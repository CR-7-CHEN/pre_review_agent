package dev.prreview;

import dev.prreview.review.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import java.nio.file.*;
import java.util.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;

@SpringBootTest
@AutoConfigureMockMvc
class ApplicationTest {
    private static final dev.prreview.space.SpacePrincipal ADMIN=new dev.prreview.space.SpacePrincipal("fixture-admin","",java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")),1);
    static Path data;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props)throws Exception {
        data=Files.createTempDirectory("review-app-test-");
        props.add("APP_DATA_DIR",()->data.toString());
        props.add("APP_MASTER_KEY",()->Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME",()->"fixture-admin");
        props.add("APP_ADMIN_PASSWORD",()->"fixture-password");
        props.add("GITHUB_TOKEN",()->"fixture-token");props.add("GITHUB_WEBHOOK_SECRET",()->"fixture-secret");
    }
    @Autowired MockMvc mvc;
    @Autowired JobQueue queue;
    @AfterAll static void cleanup()throws Exception {
        try(var paths=Files.walk(data)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
    }
    @Test void fullApplicationStartsAndServesProtectedApiAndBundledUi()throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ok"));
        mvc.perform(get("/api/admin/model").secure(true)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/reviews").secure(true).with(user(ADMIN)))
            .andExpect(status().isOk()).andExpect(content().json("{\"items\":[],\"total\":0,\"page\":1,\"size\":10}"));
        mvc.perform(get("/api/admin/reviews").param("size","51").secure(true).with(user(ADMIN)))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/index.html").secure(true)).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("root")));
        mvc.perform(get("/assets/missing.js").secure(true)).andExpect(status().isNotFound());
        mvc.perform(get("/api/auth/options").secure(true)).andExpect(jsonPath("$.registration").value(false));
        mvc.perform(post("/api/auth/register").secure(true).with(csrf()).contentType("application/json")
            .content("{\"phone\":\"13812345678\",\"username\":\"someone\",\"password\":\"password-1\"}")).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/operator/accounts").secure(true).with(user(ADMIN))).andExpect(status().isForbidden());
    }
}
