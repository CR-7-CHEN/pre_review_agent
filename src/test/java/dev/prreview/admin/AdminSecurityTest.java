package dev.prreview.admin;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@WebMvcTest(AuthController.class)
@Import(AdminSecurity.class)
@TestPropertySource(properties="APP_ADMIN_USERNAME=admin")
class AdminSecurityTest {
    static final String credential = java.util.UUID.randomUUID().toString();
    @org.springframework.test.context.DynamicPropertySource
    static void hash(org.springframework.test.context.DynamicPropertyRegistry props) {
        props.add("APP_ADMIN_PASSWORD", () -> credential);
    }
    @Autowired MockMvc mvc;
    @Autowired LoginThrottle throttle;
    @BeforeEach void reset() { throttle.success(); }
    @Test void rejectsHttpAndAnonymousApiAccess() throws Exception {
        mvc.perform(get("/api/auth/session")).andExpect(status().isUpgradeRequired());
        mvc.perform(get("/api/auth/session").header("X-Forwarded-Proto","https")).andExpect(status().isUpgradeRequired());
        mvc.perform(get("/api/auth/session").secure(true)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/model").secure(true)).andExpect(status().isUnauthorized());
        mvc.perform(get("/unlisted").secure(true)).andExpect(status().isUnauthorized());
    }
    @Test void csrfIsRequiredEvenAtLogin() throws Exception {
        mvc.perform(post("/api/auth/login").secure(true).param("username","admin").param("password","wrong"))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/auth/csrf").secure(true)).andExpect(status().isOk()).andExpect(jsonPath("$.token").isNotEmpty());
    }
    @Test void repeatedFailuresLockTheSingleAccount() throws Exception {
        for(int i=0;i<5;i++) mvc.perform(post("/api/auth/login").secure(true).with(csrf()).param("username","admin").param("password","wrong"))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/login").secure(true).with(csrf()).param("username","admin").param("password","wrong"))
            .andExpect(status().isTooManyRequests());
    }
    @Test void validLoginCreatesSessionAndLogoutInvalidatesIt() throws Exception {
        var result=mvc.perform(post("/api/auth/login").secure(true).with(csrf()).param("username","admin").param("password",credential))
            .andExpect(status().isOk()).andReturn();
        var session=(MockHttpSession)result.getRequest().getSession(false);
        assertNotNull(session);
        mvc.perform(get("/api/auth/session").secure(true).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value("admin"));
        mvc.perform(put("/api/admin/model").secure(true).session(session).contentType("application/json").content("{}")).andExpect(status().isForbidden());
        mvc.perform(get("/unlisted").secure(true).session(session)).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/logout").secure(true).session(session).with(csrf())).andExpect(status().isOk());
        assertTrue(session.isInvalid());
    }
    @Test void frontendCanUseTheActualCsrfTokenReturnedByTheEndpoint() throws Exception {
        var tokenResponse=mvc.perform(get("/api/auth/csrf").secure(true)).andExpect(status().isOk()).andReturn();
        var csrf=new com.fasterxml.jackson.databind.ObjectMapper().readTree(tokenResponse.getResponse().getContentAsString());
        var session=(MockHttpSession)tokenResponse.getRequest().getSession(false);
        mvc.perform(post("/api/auth/login").secure(true).session(session).header(csrf.path("headerName").asText(),csrf.path("token").asText())
            .param("username","admin").param("password",credential)).andExpect(status().isOk());
    }
}
