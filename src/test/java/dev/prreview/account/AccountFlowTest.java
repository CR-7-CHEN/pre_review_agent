package dev.prreview.account;

import com.fasterxml.jackson.databind.*;
import dev.prreview.admin.*;
import dev.prreview.platform.Platform;
import dev.prreview.review.*;
import dev.prreview.space.*;
import dev.prreview.storage.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 个人注册、登录、改密、注销和平台运维，全部走真实的安全链和会话。 */
@SpringBootTest
@AutoConfigureMockMvc
class AccountFlowTest {
    private static final String OPERATOR = "ops_admin", OPERATOR_PASSWORD = "ops-password-1";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    static Path data;
    static TestDatabase database;
    @AfterAll static void dropDatabase() throws Exception { database.close(); }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        data = Files.createTempDirectory("review-account-test-");
        database = new TestDatabase();
        props.add("APP_DATA_DIR", () -> data.toString());
        props.add("APP_MASTER_KEY", () -> Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME", () -> OPERATOR);
        props.add("APP_ADMIN_PASSWORD", () -> OPERATOR_PASSWORD);
        props.add("APP_REGISTRATION_ENABLED", () -> "true");
        props.add("GITHUB_TOKEN", () -> "deployer-token");
        props.add("DB_URL", database::url);
        props.add("DB_USERNAME", database::username);
        props.add("DB_PASSWORD", database::password);
    }

    @Autowired MockMvc mvc;
    @Autowired SpaceRegistry spaces;
    @Autowired AccountService accounts;
    @Autowired DatabaseStore db;
    final ObjectMapper mapper = new ObjectMapper();
    String ip, phone, name;

    @BeforeEach void freshVisitor() {
        int n = SEQUENCE.incrementAndGet();
        ip = "203.0.113." + n;
        phone = String.format("138%08d", n);
        name = "用户_" + n;
    }

    private JdbcTemplate sql() { return new JdbcTemplate(database.source()); }
    private MockHttpServletRequestBuilder from(String address, MockHttpServletRequestBuilder request) {
        return request.secure(true).with(csrf()).with(r -> { r.setRemoteAddr(address); return r; });
    }
    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return from(ip, request).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body));
    }
    private ResultActions register(String phone, String username, String password) throws Exception {
        return mvc.perform(json(post("/api/auth/register"), Map.of("phone", phone, "username", username, "password", password)));
    }
    private MockHttpSession registered() throws Exception {
        return (MockHttpSession) register(phone, name, "password-1").andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
    private ResultActions login(String address, String username, String password) throws Exception {
        return mvc.perform(from(address, post("/api/auth/login")).param("username", username).param("password", password));
    }
    private MockHttpSession session(String username, String password) throws Exception {
        return (MockHttpSession) login(ip, username, password).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
    private int spaceOf(String username) { return accounts.findByLogin(username).orElseThrow().spaceId(); }
    private int idOf(String username) { return accounts.findByLogin(username).orElseThrow().id(); }

    @Test void registeringLogsInToAnEmptySpaceOfItsOwn() throws Exception {
        mvc.perform(get("/api/auth/options").secure(true)).andExpect(jsonPath("$.registration").value(true));
        var session = registered();
        mvc.perform(get("/api/auth/session").secure(true).session(session)).andExpect(jsonPath("$.username").value(name))
            .andExpect(jsonPath("$.operator").value(false)).andExpect(jsonPath("$.selfManaged").value(true))
            .andExpect(jsonPath("$.mustChangePassword").value(false));
        mvc.perform(get("/api/admin/github").secure(true).session(session)).andExpect(jsonPath("$.tokenConfigured").value(false));
        mvc.perform(get("/api/admin/model").secure(true).session(session)).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(get("/api/admin/repositories").secure(true).session(session)).andExpect(jsonPath("$.repositories").isEmpty());
        assertThat(spaceOf(name)).isGreaterThan(1);
        for (String login : List.of(phone, name, name.toUpperCase(Locale.ROOT))) login(ip, login, "password-1").andExpect(status().isOk());
    }

    @Test void theSessionIdChangesWhenRegisteringSoAPlantedSessionIsUseless() throws Exception {
        var planted = (MockHttpSession) mvc.perform(get("/api/auth/csrf").secure(true)).andReturn().getRequest().getSession(false);
        String before = planted.getId();
        mvc.perform(json(post("/api/auth/register"), Map.of("phone", phone, "username", name, "password", "password-1")).session(planted)).andExpect(status().isOk());
        assertThat(planted.getId()).isNotEqualTo(before);
        mvc.perform(post("/api/auth/register").secure(true).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
    }

    @Test void invalidPhonesNamesAndPasswordsAreRefusedWithoutLeavingAnything() throws Exception {
        int before = sql().queryForObject("SELECT COUNT(*) FROM spaces", Integer.class);
        for (String bad : List.of("1381234567", "138123456789", "1381234567a", "12812345678", "１３８１２３４５６７８", ""))
            register(bad, name, "password-1").andExpect(status().isBadRequest());
        for (String bad : List.of("a", "a".repeat(21), "12345", "a b", "a@b", "<b>x</b>")) register(phone, bad, "password-1").andExpect(status().isBadRequest());
        register(phone, "name_" + phone.substring(8), "1234567").andExpect(status().isBadRequest());
        register(phone, "Same_name", "same_NAME").andExpect(status().isBadRequest());
        register(phone, name, phone).andExpect(status().isBadRequest());
        register(phone, name, "密".repeat(25)).andExpect(status().isBadRequest());
        mvc.perform(json(post("/api/auth/register"), List.of())).andExpect(status().isBadRequest());
        assertThat(sql().queryForObject("SELECT COUNT(*) FROM spaces", Integer.class)).isEqualTo(before);
    }

    @Test void phoneAndNameAreUniqueIgnoringCaseAndTheDeployerNameIsReserved() throws Exception {
        String latin = "Name_" + phone.substring(8);
        register(phone, latin, "password-1").andExpect(status().isOk());
        String other = "139" + phone.substring(3);
        int before = sql().queryForObject("SELECT COUNT(*) FROM spaces", Integer.class);
        register(phone, name, "password-1").andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("手机号已注册"));
        register(other, "OPS_admin", "password-1").andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("用户名已被使用"));
        register(other, latin.toUpperCase(Locale.ROOT), "password-1").andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("用户名已被使用"));
        assertThatThrownBy(() -> db.accounts().createWithSpace(new AccountStore.NewAccount(name, "x", accountsPhoneHash(), "x"), name, SpaceStore.Type.PERSONAL)).isInstanceOf(AccountStore.Duplicate.class);
        assertThat(sql().queryForObject("SELECT COUNT(*) FROM spaces", Integer.class)).isEqualTo(before);
    }
    private String accountsPhoneHash() { return sql().queryForObject("SELECT phone_hash FROM accounts WHERE username_key LIKE ?", String.class, "name_" + phone.substring(8)); }

    @Test void onlyOneOfManySimultaneousRegistrationsOfTheSamePhoneSucceeds() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String username = name + "_" + i;
                results.add(pool.submit(() -> register(phone, username, "password-1").andReturn().getResponse().getStatus()));
            }
            List<Integer> codes = new ArrayList<>();
            for (var result : results) codes.add(result.get());
            assertThat(codes).containsOnlyOnce(200).allMatch(code -> code == 200 || code == 409);
        } finally { pool.shutdownNow(); }
    }

    @Test void registrationsPerAddressAreLimited() throws Exception {
        for (int i = 0; i < 5; i++) register(String.format("15%d%08d", i, SEQUENCE.get()), name + i, "password-1").andExpect(status().isOk());
        register(phone, name, "password-1").andExpect(status().isTooManyRequests());
        ip = "198.51.100." + SEQUENCE.get();
        register(phone, name, "password-1").andExpect(status().isOk());
        for (int i = 0; i < 29; i++) register(phone, name + "x", "password-1").andExpect(status().isConflict());
        register(phone, name + "x", "password-1").andExpect(status().isTooManyRequests());
    }

    @Test void loginFailuresLookTheSameWhetherOrNotTheAccountExists() throws Exception {
        registered();
        String known = login(ip, name, "wrong").andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String unknown = login(ip, name + "none", "wrong").andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertThat(known).isEqualTo(unknown);
        db.accounts().setActive(idOf(name), false);
        assertThat(login(ip, name, "wrong").andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString()).isEqualTo(unknown);
        login(ip, name, "password-1").andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
    }

    @Test void lockingOneAccountFromOneAddressLeavesEveryoneElseAlone() throws Exception {
        registered();
        for (int i = 0; i < 5; i++) login(ip, i % 2 == 0 ? phone : name, "wrong").andExpect(status().isUnauthorized());
        login(ip, name, "password-1").andExpect(status().isTooManyRequests());
        login(ip, phone, "password-1").andExpect(status().isTooManyRequests());
        login("198.51.100.200", name, "password-1").andExpect(status().isOk());
        login(ip, OPERATOR, OPERATOR_PASSWORD).andExpect(status().isOk());
        for (int i = 0; i < 15; i++) login(ip, "nobody" + i, "wrong").andExpect(status().isUnauthorized());
        login(ip, OPERATOR, OPERATOR_PASSWORD).andExpect(status().isTooManyRequests());
    }

    @Test void changingThePasswordEndsOtherLoginsButKeepsThisOne() throws Exception {
        var here = registered();
        var elsewhere = session(name, "password-1");
        mvc.perform(json(post("/api/auth/password"), Map.of("currentPassword", "wrong", "newPassword", "password-2")).session(here))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("WRONG_PASSWORD"));
        mvc.perform(json(post("/api/auth/password"), Map.of("currentPassword", "password-1", "newPassword", "password-1")).session(here)).andExpect(status().isBadRequest());
        String before = here.getId();
        mvc.perform(json(post("/api/auth/password"), Map.of("currentPassword", "password-1", "newPassword", "password-2")).session(here)).andExpect(status().isOk());
        assertThat(here.getId()).isNotEqualTo(before);
        mvc.perform(get("/api/admin/model").secure(true).session(here)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/model").secure(true).session(elsewhere)).andExpect(status().isUnauthorized());
        assertThat(elsewhere.isInvalid()).isTrue();
        login(ip, name, "password-1").andExpect(status().isUnauthorized());
        login(ip, name, "password-2").andExpect(status().isOk());
        var operator = session(OPERATOR, OPERATOR_PASSWORD);
        mvc.perform(json(post("/api/auth/password"), Map.of("currentPassword", OPERATOR_PASSWORD, "newPassword", "password-2")).session(operator))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DEPLOYER_ACCOUNT"));
    }

    @Test void aResetPasswordOnlyAllowsChangingIt() throws Exception {
        var user = registered();
        var operator = session(OPERATOR, OPERATOR_PASSWORD);
        String temporary = mapper.readTree(mvc.perform(json(post("/api/admin/operator/accounts/" + idOf(name) + "/reset-password"), Map.of()).session(operator))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("temporaryPassword").asText();
        assertThat(temporary).hasSize(12);
        assertThat(sql().queryForList("SELECT * FROM accounts").toString()).doesNotContain(temporary);
        mvc.perform(get("/api/admin/model").secure(true).session(user)).andExpect(status().isUnauthorized());
        login(ip, name, "password-1").andExpect(status().isUnauthorized());
        var limited = session(name, temporary);
        mvc.perform(get("/api/auth/session").secure(true).session(limited)).andExpect(jsonPath("$.mustChangePassword").value(true));
        mvc.perform(get("/api/admin/model").secure(true).session(limited)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"));
        mvc.perform(json(post("/api/auth/password"), Map.of("currentPassword", temporary, "newPassword", "password-3")).session(limited)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/model").secure(true).session(limited)).andExpect(status().isOk());
    }

    @Test void onlyTheOperatorManagesAccountsAndDisablingTakesEffectImmediately() throws Exception {
        var user = registered();
        int id = idOf(name), space = spaceOf(name);
        for (var request : List.of(get("/api/admin/operator/accounts"), put("/api/admin/operator/accounts/" + id + "/status"),
            put("/api/admin/operator/spaces/" + space + "/status"), post("/api/admin/operator/accounts/" + id + "/reset-password")))
            mvc.perform(json(request, Map.of("active", false)).session(user)).andExpect(status().isForbidden());

        var operator = session(OPERATOR, OPERATOR_PASSWORD);
        String listed = mvc.perform(get("/api/admin/operator/accounts").param("keyword", phone).secure(true).session(operator)).andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].username").value(name))
            .andExpect(jsonPath("$.items[0].phone").value("138****" + phone.substring(7))).andReturn().getResponse().getContentAsString();
        assertThat(listed).doesNotContain(phone).doesNotContain("$2a$");
        mvc.perform(get("/api/admin/operator/accounts").param("keyword", "%").secure(true).session(operator)).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/admin/operator/accounts").param("keyword", "用户_").param("size", "2").secure(true).session(operator))
            .andExpect(jsonPath("$.items.length()").value(org.hamcrest.Matchers.lessThanOrEqualTo(2)));

        mvc.perform(json(put("/api/admin/operator/accounts/" + id + "/status"), Map.of("active", false)).session(operator)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/model").secure(true).session(user)).andExpect(status().isUnauthorized());
        assertThat(spaces.isActive(space)).isTrue();
        mvc.perform(json(put("/api/admin/operator/accounts/" + id + "/status"), Map.of("active", true)).session(operator)).andExpect(status().isOk());
        var again = session(name, "password-1");
        mvc.perform(json(put("/api/admin/operator/spaces/" + space + "/status"), Map.of("active", false)).session(operator)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/model").secure(true).session(again)).andExpect(status().isUnauthorized());
        login(ip, name, "password-1").andExpect(status().isForbidden());
        mvc.perform(json(put("/api/admin/operator/spaces/" + space + "/status"), Map.of("active", true)).session(operator)).andExpect(status().isOk());
        login(ip, name, "password-1").andExpect(status().isOk());
        mvc.perform(json(put("/api/admin/operator/spaces/1/status"), Map.of("active", false)).session(operator)).andExpect(status().isBadRequest());
        mvc.perform(json(put("/api/admin/operator/spaces/99999/status"), Map.of("active", false)).session(operator)).andExpect(status().isNotFound());
        mvc.perform(json(put("/api/admin/operator/accounts/99999/status"), Map.of("active", false)).session(operator)).andExpect(status().isNotFound());
    }

    @Test void creatingATeamMakesTheCreatorItsAdministrator() throws Exception {
        for (String bad : List.of("", "一", "x".repeat(31)))
            mvc.perform(json(post("/api/auth/register"), Map.of("type", "CREATE_TEAM", "phone", phone, "username", name, "password", "password-1", "teamName", bad))).andExpect(status().isBadRequest());
        var session = (MockHttpSession) mvc.perform(json(post("/api/auth/register"), Map.of("type", "CREATE_TEAM", "phone", phone, "username", name,
            "password", "password-1", "teamName", " 研发一组 "))).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        mvc.perform(get("/api/auth/session").secure(true).session(session)).andExpect(jsonPath("$.team").value(true)).andExpect(jsonPath("$.admin").value(true))
            .andExpect(jsonPath("$.spaceName").value("研发一组"));
        mvc.perform(get("/api/admin/model").secure(true).session(session)).andExpect(jsonPath("$.configured").value(false));
        mvc.perform(json(post("/api/auth/register"), Map.of("type", "UNKNOWN", "phone", phone, "username", name, "password", "password-1"))).andExpect(status().isBadRequest());
    }

    @Test void theDatabaseHoldsNoReadablePhoneOrPassword() throws Exception {
        registered();
        String stored = sql().queryForList("SELECT * FROM accounts").toString() + sql().queryForList("SELECT * FROM spaces");
        assertThat(stored).contains(name).doesNotContain(phone).doesNotContain("password-1");
    }

    @Test void deletingAnAccountErasesItsSpaceAndNothingElse() throws Exception {
        var user = registered();
        int space = spaceOf(name);
        Space mine = spaces.get(space);
        mine.settings().addRepository(Platform.GITHUB, "team/mine");
        mine.archive().record(new Archive.Record(UUID.randomUUID().toString(), "team/mine", 3, "a".repeat(40), "SUCCESS", "2026-12-20T00:00:00Z",
            1, 1, 0, "", List.of(), List.of(), Map.of("R1", new dev.prreview.finding.FindingFilter.RuleStat(1, 0)), List.of(), "GITHUB", null, "f", "main", List.of()));
        mine.archive().setPrState(new Pull("team/mine", 3, "a".repeat(40)), true);
        spaces.first().settings().addRepository(Platform.GITHUB, "team/first");
        assertThat(Files.isDirectory(mine.policy().data)).isTrue();

        mvc.perform(json(delete("/api/auth/account"), Map.of("currentPassword", "wrong")).session(user)).andExpect(status().isBadRequest());
        mvc.perform(json(delete("/api/auth/account"), Map.of("currentPassword", "password-1")).session(user)).andExpect(status().isOk());
        assertThat(user.isInvalid()).isTrue();
        login(ip, name, "password-1").andExpect(status().isUnauthorized());
        for (int i = 0; i < 100 && !spaces.deleted().isEmpty(); i++) Thread.sleep(50);
        for (String table : List.of("review_records", "pr_states", "review_rules", "pr_sessions", "agent_states", "notification_outbox", "accounts"))
            assertThat(sql().queryForObject("SELECT COUNT(*) FROM " + table + " WHERE space_id = ?", Integer.class, space)).as(table).isZero();
        for (String table : List.of("app_settings", "job_queue_state"))
            assertThat(sql().queryForObject("SELECT COUNT(*) FROM " + table + " WHERE id = ?", Integer.class, space)).as(table).isZero();
        assertThat(sql().queryForObject("SELECT COUNT(*) FROM review_rule_stats", Integer.class)).isZero();
        assertThat(sql().queryForList("SELECT * FROM spaces").toString()).doesNotContain(name);
        assertThat(Files.exists(mine.policy().data)).isFalse();
        assertThat(spaces.first().settings().repositories()).contains("team/first");
        assertThat(spaces.first().rules().list()).isNotEmpty();
        register(phone, name, "password-1").andExpect(status().isOk());
        assertThat(spaceOf(name)).isNotEqualTo(space);
        var operator = session(OPERATOR, OPERATOR_PASSWORD);
        mvc.perform(json(delete("/api/auth/account"), Map.of("currentPassword", OPERATOR_PASSWORD)).session(operator)).andExpect(status().isBadRequest());
    }

    @Test void internalAddressesAreRefusedForRegisteredUsersButNotForTheDeployer() throws Exception {
        var user = registered();
        var model = Map.of("baseUrl", "https://127.0.0.1/v1", "modelId", "m", "apiKey", "key-123456");
        mvc.perform(json(put("/api/admin/model"), model).session(user)).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("内网")));
        mvc.perform(json(put("/api/admin/model"), model).session(session(OPERATOR, OPERATOR_PASSWORD))).andExpect(status().isOk());
    }

    @Test void connectionTestsAreLimitedPerSpace() throws Exception {
        var user = registered();
        var body = Map.of("baseUrl", "https://127.0.0.1/v1", "modelId", "m", "apiKey", "key-123456");
        for (int i = 0; i < 20; i++) mvc.perform(json(post("/api/admin/model/test"), body).session(user)).andExpect(status().isBadRequest());
        mvc.perform(json(post("/api/admin/model/test"), body).session(user)).andExpect(status().isTooManyRequests());
        mvc.perform(json(post("/api/admin/github/test"), Map.of()).session(user)).andExpect(status().isTooManyRequests());
        ip = "198.51.100.77";
        phone = "137" + phone.substring(3);
        name = name + "b";
        mvc.perform(json(post("/api/admin/model/test"), body).session(registered())).andExpect(status().isBadRequest());
    }
}
