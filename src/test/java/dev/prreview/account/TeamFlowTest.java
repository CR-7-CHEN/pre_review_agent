package dev.prreview.account;

import com.fasterxml.jackson.databind.*;
import dev.prreview.admin.*;
import dev.prreview.platform.Platform;
import dev.prreview.space.*;
import dev.prreview.storage.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 团队注册、邀请码、成员管理和员工权限。公开注册在这里是关闭的，团队由测试直接建好。 */
@SpringBootTest
@AutoConfigureMockMvc
class TeamFlowTest {
    private static final String DEPLOYER = "ops_admin", DEPLOYER_PASSWORD = "ops-password-1", PASSWORD = "password-1";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    static Path data;
    static TestDatabase database;
    @AfterAll static void dropDatabase() throws Exception { database.close(); }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        data = Files.createTempDirectory("review-team-test-");
        database = new TestDatabase();
        props.add("APP_DATA_DIR", () -> data.toString());
        props.add("APP_MASTER_KEY", () -> Base64.getEncoder().encodeToString(new byte[32]));
        props.add("APP_ADMIN_USERNAME", () -> DEPLOYER);
        props.add("APP_ADMIN_PASSWORD", () -> DEPLOYER_PASSWORD);
        props.add("APP_REGISTRATION_ENABLED", () -> "false");
        props.add("DB_URL", database::url);
        props.add("DB_USERNAME", database::username);
        props.add("DB_PASSWORD", database::password);
    }

    @Autowired MockMvc mvc;
    @Autowired SpaceRegistry spaces;
    @Autowired AccountService accounts;
    @Autowired DatabaseStore db;
    @Autowired RequestMappingHandlerMapping requestMappingHandlerMapping;
    final ObjectMapper mapper = new ObjectMapper();
    String ip, boss;
    MockHttpSession admin;
    int space;

    /** 每个用例一个新团队，管理员已登录。 */
    @BeforeEach void newTeam() throws Exception {
        int n = SEQUENCE.incrementAndGet();
        ip = "203.0.113." + n;
        boss = "管理员_" + n;
        var row = db.accounts().createWithSpace(fields(boss), "团队" + n, SpaceStore.Type.TEAM);
        space = row.spaceId();
        admin = login(boss, PASSWORD);
    }

    private AccountStore.NewAccount fields(String username) {
        var cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]));
        String phone = phone();
        return new AccountStore.NewAccount(username, cipher.encrypt(phone, "account-phone"), cipher.fingerprint(phone, "account-phone"),
            new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(4).encode(PASSWORD));
    }
    private static String phone() { return String.format("139%08d", SEQUENCE.incrementAndGet() + 1000); }
    private JdbcTemplate sql() { return new JdbcTemplate(database.source()); }
    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.secure(true).with(csrf()).with(r -> { r.setRemoteAddr(ip); return r; })
            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body));
    }
    private ResultActions call(MockHttpSession session, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(json(request, body).session(session));
    }
    private ResultActions read(MockHttpSession session, String path) throws Exception { return mvc.perform(get(path).secure(true).session(session)); }
    private MockHttpSession login(String username, String password) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").secure(true).with(csrf()).with(r -> { r.setRemoteAddr(ip); return r; })
            .param("username", username).param("password", password)).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
    private String invite(MockHttpSession session) throws Exception {
        return mapper.readTree(call(session, post("/api/admin/team/invites"), Map.of()).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString()).path("code").asText();
    }
    private ResultActions join(String code, String username) throws Exception {
        return mvc.perform(json(post("/api/auth/register"), Map.of("type", "JOIN_TEAM", "phone", phone(), "username", username,
            "password", PASSWORD, "inviteCode", code)));
    }
    private MockHttpSession employee(String username) throws Exception {
        return (MockHttpSession) join(invite(admin), username).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }
    private int idOf(String username) { return accounts.findByLogin(username).orElseThrow().id(); }

    @Test void anInviteWorksRepeatedlyUntilExpiredOrRevokedEvenWhileRegistrationIsClosed() throws Exception {
        mvc.perform(get("/api/auth/options").secure(true)).andExpect(jsonPath("$.registration").value(false));
        for (String type : List.of("PERSONAL", "CREATE_TEAM"))
            mvc.perform(json(post("/api/auth/register"), Map.of("type", type, "phone", phone(), "username", "outsider", "password", PASSWORD, "teamName", "新团队")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("REGISTRATION_CLOSED"));
        String code = invite(admin);
        assertThat(code).matches("([A-Z2-9]{4}-){3}[A-Z2-9]{4}");
        assertThat(sql().queryForList("SELECT * FROM team_invites").toString()).doesNotContain(code).doesNotContain(code.replace("-", ""));
        int inviteId = mapper.readTree(read(admin, "/api/admin/team/invites")
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.page").value(1))
            .andExpect(jsonPath("$.size").value(10))
            .andExpect(jsonPath("$.items[0].status").value("ACTIVE"))
            .andExpect(jsonPath("$.items[0].usedCount").value(0))
            .andExpect(jsonPath("$.items[0].copyable").value(true))
            .andReturn().getResponse().getContentAsString()).path("items").get(0).path("id").asInt();
        call(admin, post("/api/admin/team/invites/" + inviteId + "/copy"), Map.of()).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", containsString("no-store")))
            .andExpect(jsonPath("$.code").value(code));

        String joinerA = "员工_a" + space, joinerB = "员工_b" + space;
        var session = (MockHttpSession) join(" " + code.toLowerCase(Locale.ROOT).replace("-", " "), joinerA).andExpect(status().isOk())
            .andReturn().getRequest().getSession(false);
        read(session, "/api/auth/session").andExpect(jsonPath("$.admin").value(false)).andExpect(jsonPath("$.team").value(true))
            .andExpect(jsonPath("$.spaceName").value(accounts.findByLogin(boss).orElseThrow().spaceName()));
        assertThat(accounts.findByLogin(joinerA).orElseThrow().spaceId()).isEqualTo(space);

        // 有效期内同一个邀请码可以继续邀请第二人，且仍可复制
        join(code, joinerB).andExpect(status().isOk());
        assertThat(accounts.findByLogin(joinerB).orElseThrow().spaceId()).isEqualTo(space);
        read(admin, "/api/admin/team/invites")
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].status").value("ACTIVE"))
            .andExpect(jsonPath("$.items[0].usedCount").value(2))
            .andExpect(jsonPath("$.items[0].copyable").value(true))
            .andExpect(jsonPath("$.items[0].lastUsedBy").value(joinerB))
            .andExpect(jsonPath("$.items[0].lastUsedAt").isNumber());
        call(admin, post("/api/admin/team/invites/" + inviteId + "/copy"), Map.of()).andExpect(status().isOk())
            .andExpect(jsonPath("$.code").value(code));
        mvc.perform(post("/api/auth/login").secure(true).with(csrf()).param("username", code).param("password", code)).andExpect(status().isUnauthorized());
    }

    @Test void revokedExpiredAndUnknownInvitesLookTheSameAndGuessingIsLimited() throws Exception {
        String revoked = invite(admin);
        int id = mapper.readTree(read(admin, "/api/admin/team/invites").andReturn().getResponse().getContentAsString()).path("items").get(0).path("id").asInt();
        call(admin, delete("/api/admin/team/invites/" + id), Map.of()).andExpect(status().isOk());
        call(admin, delete("/api/admin/team/invites/" + id), Map.of()).andExpect(status().isNotFound());
        assertThat(sql().queryForObject("SELECT code_cipher FROM team_invites WHERE id = ?", String.class, id)).isNull();
        String expired = invite(admin);
        sql().update("UPDATE team_invites SET expires_at_ms = ? WHERE space_id = ? AND id <> ?", System.currentTimeMillis() - 1, space, id);
        read(admin, "/api/admin/team/invites")
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].status").value("EXPIRED"))
            .andExpect(jsonPath("$.items[0].copyable").value(false))
            .andExpect(jsonPath("$.items[1].status").value("REVOKED"))
            .andExpect(jsonPath("$.items[1].copyable").value(false));
        int expiredId = mapper.readTree(read(admin, "/api/admin/team/invites").andReturn().getResponse().getContentAsString()).path("items").get(0).path("id").asInt();
        call(admin, delete("/api/admin/team/invites/" + expiredId), Map.of()).andExpect(status().isNotFound());
        call(admin, post("/api/admin/team/invites/" + expiredId + "/copy"), Map.of()).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value("邀请码已过期，不能复制"));
        call(admin, post("/api/admin/team/invites/" + id + "/copy"), Map.of()).andExpect(status().isBadRequest());
        Set<String> answers = new HashSet<>();
        for (String code : List.of(revoked, expired, "AAAA-AAAA-AAAA-AAAA", "")) answers.add(join(code, "访客" + space).andExpect(status().isBadRequest())
            .andReturn().getResponse().getContentAsString());
        assertThat(answers).hasSize(1);
        for (int i = 0; i < 6; i++) join("BBBB-BBBB-BBBB-BBB" + i, "访客" + space).andExpect(status().isBadRequest());
        join(invite(admin), "访客" + space).andExpect(status().isTooManyRequests());
    }

    @Test void aFailedJoinLeavesTheInviteUsableAndColleaguesBehindOneAddressCanAllJoin() throws Exception {
        String code = invite(admin);
        join(code, boss).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("用户名已被使用"));
        join(code, DEPLOYER).andExpect(status().isConflict());
        join(code, "员工" + space).andExpect(status().isOk());
        for (int i = 0; i < 7; i++) join(invite(admin), "同事" + i + "_" + space).andExpect(status().isOk());
    }

    /** 占住团队的锁再同时发起操作，确认它们都停在锁上，然后放行。 */
    private <T> List<T> allAtOnce(List<Callable<T>> actions) throws Exception {
        var pool = Executors.newFixedThreadPool(actions.size());
        try (var connection = database.source().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM spaces WHERE id = ? FOR UPDATE")) {
                lock.setInt(1, space);
                lock.executeQuery().close();
            }
            List<Future<T>> running = new ArrayList<>();
            for (var action : actions) running.add(pool.submit(action));
            Thread.sleep(700);
            assertThat(running).as("操作必须等待团队锁").noneMatch(Future::isDone);
            connection.commit();
            List<T> results = new ArrayList<>();
            for (var result : running) results.add(result.get(10, TimeUnit.SECONDS));
            return results;
        } finally { pool.shutdownNow(); }
    }

    @Test void multiplePeopleUsingOneValidInviteAtOnceAllJoinAndCountAccurately() throws Exception {
        String hash = accounts.inviteHash(invite(admin));
        List<Callable<Boolean>> joins = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            var newcomer = fields("并发_" + i + "_" + space);
            joins.add(() -> db.accounts().join(newcomer, hash).isPresent());
        }
        assertThat(allAtOnce(joins)).containsExactly(true, true, true);
        assertThat(db.accounts().members(space)).hasSize(4);
        assertThat(db.accounts().invites(space, 1, 10).items().get(0).usedCount()).isEqualTo(3);
    }

    @Test void employeesReadOnlyWhatTheirRoleAllows() throws Exception {
        var settings = spaces.get(space).settings();
        settings.saveModel(new ModelInput("https://model.example/v1", "model-x", "key-abcd-9876"));
        settings.saveGithub(new GithubInput("github-token-5432", "webhook-secret-1"));
        settings.saveNotification(new NotificationInput("EMAIL", "boss@example.com", new SmtpInput("smtp.example.com", 587, "from@example.com", "smtp-user", "smtp-pass", "STARTTLS", false)));
        settings.saveWebhookNotification(new WebhookNotificationInput(true, "https://hook.example/private-token", "BEARER", "bearer-secret-77", false, false));
        settings.addRepository(Platform.GITHUB, "team/app");
        var member = employee("员工" + space);
        StringBuilder seen = new StringBuilder();
        for (String path : List.of("model", "github", "gitlab", "notification", "notification/webhook", "repositories", "repositories/changes",
            "github/repositories?local=true", "rules", "rules/stats", "reviews", "verifications"))
            seen.append(read(member, "/api/admin/" + path).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(seen).contains("model-x", "team/app").doesNotContain("model.example", "9876", "5432", "boss@example.com", "smtp.example.com",
            "smtp-user", "hook.example", "-77", "/webhook/github/");
        read(member, "/api/admin/model").andExpect(jsonPath("$.configured").value(true));
        read(member, "/api/admin/notification").andExpect(jsonPath("$.smtp.configured").value(true));
        read(member, "/api/admin/notification/webhook").andExpect(jsonPath("$.configured").value(true));
        read(admin, "/api/admin/model").andExpect(jsonPath("$.baseUrl").value("https://model.example/v1"));
    }

    /** 遍历真实注册的全部接口，新增写接口忘记限制时这里会失败。 */
    @Test void everyWriteEndpointExceptTheRepositorySwitchIsForbiddenToEmployees() throws Exception {
        var member = employee("员工" + space);
        Set<String> allowed = new TreeSet<>(), checked = new TreeSet<>();
        for (var info : requestMappingHandlerMapping.getHandlerMethods().keySet()) {
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith("/api/admin")) continue;
                for (var method : info.getMethodsCondition().getMethods()) {
                    boolean readable = method.name().equals("GET") && !pattern.startsWith("/api/admin/team");
                    if (readable) continue;
                    for (String platform : pattern.contains("{platform") ? List.of("github", "gitlab") : List.of("")) {
                        String path = pattern.replaceAll("\\{platform[^}]*}", platform).replaceAll("\\{[^}]*}", "1");
                        int status = call(member, request(HttpMethod.valueOf(method.name()), path), Map.of()).andReturn().getResponse().getStatus();
                        checked.add(method + " " + path);
                        if (status != 403) allowed.add(method + " " + path);
                    }
                }
            }
        }
        assertThat(checked).hasSizeGreaterThan(25);
        assertThat(allowed).containsExactly("POST /api/admin/github/repositories/connect", "POST /api/admin/gitlab/repositories/connect");
    }

    @Test void employeesSwitchRepositoriesAndTheConsoleShowsWhoDidIt() throws Exception {
        String name = "员工" + space;
        var member = employee(name);
        var toggle = post("/api/admin/github/repositories/connect");
        call(member, toggle, Map.of("repository", "Team/App", "enabled", true, "manageWebhook", false)).andExpect(status().isOk())
            .andExpect(jsonPath("$.webhookStatus").value("MANUAL_REQUIRED")).andExpect(jsonPath("$.message").value(containsString("请联系管理员手动配置")));
        assertThat(spaces.get(space).settings().repositories()).containsExactly("team/app");
        read(admin, "/api/admin/repositories/changes").andExpect(jsonPath("$['team/app'].username").value(name))
            .andExpect(jsonPath("$['team/app'].enabled").value(true)).andExpect(jsonPath("$['team/app'].changedAt").isNumber());
        call(admin, post("/api/admin/github/repositories/connect"), Map.of("repository", "team/app", "enabled", true, "manageWebhook", false)).andExpect(status().isOk());
        read(admin, "/api/admin/repositories/changes").andExpect(jsonPath("$['team/app'].username").value(name));
        call(admin, post("/api/admin/github/repositories/connect"), Map.of("repository", "team/app", "enabled", false)).andExpect(status().isOk());
        read(member, "/api/admin/repositories/changes").andExpect(jsonPath("$['team/app'].username").value(boss)).andExpect(jsonPath("$['team/app'].enabled").value(false));
        call(member, post("/api/admin/github/webhook-secret"), Map.of("repository", "team/app")).andExpect(status().isForbidden());

        call(admin, put("/api/admin/repositories"), Map.of("repositories", List.of("team/one", "gitlab:g/p"))).andExpect(status().isOk());
        call(admin, put("/api/admin/gitlab"), Map.of("url", "https://git.example.com", "token", "new-token-12345", "webhookSecret", "new-secret-12345")).andExpect(status().isOk());
        read(admin, "/api/admin/repositories/changes").andExpect(jsonPath("$['team/one'].enabled").value(true)).andExpect(jsonPath("$['gitlab:g/p'].enabled").value(false));
        call(admin, delete("/api/admin/team/members/" + idOf(name)), Map.of()).andExpect(status().isOk());
        assertThat(sql().queryForList("SELECT username FROM repository_changes WHERE space_id = ?", String.class, space)).contains(name);
        read(login(DEPLOYER, DEPLOYER_PASSWORD), "/api/admin/repositories/changes").andExpect(jsonPath("$['team/app']").doesNotExist());
    }

    @Test void roleChangesAndRemovalApplyToTheNextRequestWithoutLoggingInAgain() throws Exception {
        String name = "员工" + space;
        var member = employee(name);
        int id = idOf(name);
        var model = Map.of("baseUrl", "https://model.example/v1", "modelId", "m", "apiKey", "key-123456");
        call(member, put("/api/admin/model"), model).andExpect(status().isForbidden());
        call(admin, put("/api/admin/team/members/" + id + "/role"), Map.of("role", "ADMIN")).andExpect(status().isOk());
        call(member, put("/api/admin/model"), model).andExpect(status().isOk());
        read(member, "/api/auth/session").andExpect(jsonPath("$.admin").value(true));
        String planted = invite(member), bossInvite = invite(admin);
        call(admin, put("/api/admin/team/members/" + id + "/role"), Map.of("role", "MEMBER")).andExpect(status().isOk());
        call(member, put("/api/admin/model"), model).andExpect(status().isForbidden());
        join(planted, "回来_" + space).andExpect(status().isBadRequest());
        call(admin, delete("/api/admin/team/members/" + id), Map.of()).andExpect(status().isOk());
        read(member, "/api/admin/reviews").andExpect(status().isUnauthorized());
        assertThat(member.isInvalid()).isTrue();
        join(bossInvite, name).andExpect(status().isOk());
    }

    @Test void aTeamAlwaysKeepsAnAdministrator() throws Exception {
        int bossId = idOf(boss);
        call(admin, put("/api/admin/team/members/" + bossId + "/role"), Map.of("role", "MEMBER")).andExpect(status().isConflict());
        call(admin, delete("/api/admin/team/members/" + bossId), Map.of()).andExpect(status().isBadRequest());
        call(admin, delete("/api/auth/account"), Map.of("currentPassword", PASSWORD)).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("解散团队")));
        String second = "副手" + space;
        var other = employee(second);
        int secondId = idOf(second);
        call(admin, put("/api/admin/team/members/" + secondId + "/role"), Map.of("role", "ADMIN")).andExpect(status().isOk());
        db.accounts().setActive(secondId, false);
        call(admin, delete("/api/auth/account"), Map.of("currentPassword", PASSWORD)).andExpect(status().isConflict());
        db.accounts().setActive(secondId, true);

        // 两名管理员同时把对方降级，只能成功一个
        assertThat(allAtOnce(List.<Callable<AccountStore.Change>>of(
            () -> db.accounts().setRole(space, secondId, AccountStore.Role.MEMBER),
            () -> db.accounts().setRole(space, bossId, AccountStore.Role.MEMBER))))
            .containsExactlyInAnyOrder(AccountStore.Change.DONE, AccountStore.Change.LAST_ADMIN);
        assertThat(db.accounts().members(space).stream().filter(row -> row.role() == AccountStore.Role.ADMIN)).hasSize(1);
        assertThat(other.isInvalid()).isFalse();
    }

    @Test void membersOfOtherTeamsAndPersonalSpacesAreOutOfReach() throws Exception {
        String name = "员工" + space;
        employee(name);
        int id = idOf(name);
        invite(admin);
        int inviteId = db.accounts().invites(space, 1, 10).items().get(0).id();
        String rival = "对手" + space;
        db.accounts().createWithSpace(fields(rival), "别的团队", SpaceStore.Type.TEAM);
        String loner = "个人" + space;
        db.accounts().createWithSpace(fields(loner), loner, SpaceStore.Type.PERSONAL);
        for (String outsider : List.of(rival, loner)) {
            var session = login(outsider, PASSWORD);
            call(session, delete("/api/admin/team/members/" + id), Map.of()).andExpect(status().isNotFound());
            call(session, put("/api/admin/team/members/" + id + "/role"), Map.of("role", "ADMIN")).andExpect(status().isNotFound());
            call(session, post("/api/admin/team/members/" + id + "/reset-password"), Map.of()).andExpect(status().isNotFound());
            call(session, delete("/api/admin/team/invites/" + inviteId), Map.of()).andExpect(status().isNotFound());
            call(session, post("/api/admin/team/invites/" + inviteId + "/copy"), Map.of()).andExpect(status().isNotFound());
        }
        var personal = login(loner, PASSWORD);
        read(personal, "/api/admin/team").andExpect(status().isNotFound());
        read(personal, "/api/admin/team/invites").andExpect(status().isNotFound());
        call(personal, post("/api/admin/team/invites"), Map.of()).andExpect(status().isNotFound());
        call(personal, delete("/api/admin/team"), Map.of("currentPassword", PASSWORD)).andExpect(status().isBadRequest());
        read(login(rival, PASSWORD), "/api/admin/team").andExpect(jsonPath("$.members.length()").value(1));
    }

    @Test void adminsResetEmployeePasswordsButCannotResetOtherAdmins() throws Exception {
        String name = "员工" + space;
        var member = employee(name);
        int id = idOf(name), bossId = idOf(boss);
        var response = call(admin, post("/api/admin/team/members/" + id + "/reset-password"), Map.of()).andExpect(status().isOk()).andReturn().getResponse();
        String temporary = mapper.readTree(response.getContentAsString()).path("temporaryPassword").asText();
        read(member, "/api/admin/reviews").andExpect(status().isUnauthorized());
        read(login(name, temporary), "/api/auth/session").andExpect(jsonPath("$.mustChangePassword").value(true));
        call(admin, post("/api/admin/team/members/" + bossId + "/reset-password"), Map.of()).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value("仅支持重置员工密码"));
        var deployer = login(DEPLOYER, DEPLOYER_PASSWORD);
        call(deployer, post("/api/admin/operator/accounts/" + bossId + "/reset-password"), Map.of()).andExpect(status().isNotFound());
    }

    @Test void theDeployerHasAPersonalSpaceWithoutTeamManagement() throws Exception {
        var deployer = login(DEPLOYER, DEPLOYER_PASSWORD);
        read(deployer, "/api/auth/session").andExpect(jsonPath("$.team").value(false)).andExpect(jsonPath("$.admin").value(true))
            .andExpect(jsonPath("$.selfManaged").value(false)).andExpect(jsonPath("$.operator").doesNotExist());
        assertThat(db.spaces().find(1).orElseThrow().type()).isEqualTo(SpaceStore.Type.PERSONAL);
        read(deployer, "/api/admin/team").andExpect(status().isNotFound());
        call(deployer, post("/api/admin/team/invites"), Map.of()).andExpect(status().isNotFound());
        call(deployer, delete("/api/admin/team"), Map.of("currentPassword", DEPLOYER_PASSWORD)).andExpect(status().isBadRequest());

        // 旧库首个空间曾为 TEAM 且无注册成员时，启动升级会自动迁回个人空间
        sql().update("UPDATE spaces SET name = '默认团队', type = 'TEAM' WHERE id = 1");
        db.initializeSchema();
        var upgraded = db.spaces().find(1).orElseThrow();
        assertThat(upgraded.type()).isEqualTo(SpaceStore.Type.PERSONAL);
        assertThat(upgraded.name()).isEqualTo("个人空间");
    }

    @Test void onlyTheSoleAdministratorCanDissolveAndEverythingOfTheTeamGoes() throws Exception {
        String name = "员工" + space;
        var member = employee(name);
        int id = idOf(name);
        String unused = invite(admin);
        call(member, post("/api/admin/github/repositories/connect"), Map.of("repository", "team/app", "enabled", true)).andExpect(status().isOk());
        read(admin, "/api/admin/team").andExpect(jsonPath("$.canDissolve").value(true)).andExpect(jsonPath("$.members.length()").value(2))
            .andExpect(jsonPath("$.members[0].username").value(boss)).andExpect(jsonPath("$.members[0].self").value(true));
        call(admin, put("/api/admin/team/members/" + id + "/role"), Map.of("role", "ADMIN")).andExpect(status().isOk());
        call(admin, delete("/api/admin/team"), Map.of("currentPassword", PASSWORD)).andExpect(status().isBadRequest());
        call(admin, put("/api/admin/team/members/" + id + "/role"), Map.of("role", "MEMBER")).andExpect(status().isOk());
        call(admin, delete("/api/admin/team"), Map.of("currentPassword", "wrong")).andExpect(status().isBadRequest());
        call(admin, delete("/api/admin/team"), Map.of("currentPassword", PASSWORD)).andExpect(status().isOk());
        read(member, "/api/admin/reviews").andExpect(status().isUnauthorized());
        join(unused, "迟到" + space).andExpect(status().isBadRequest());
        for (int i = 0; i < 100 && spaces.deleted().contains(space); i++) Thread.sleep(50);
        for (String table : List.of("accounts", "team_invites", "repository_changes", "review_rules"))
            assertThat(sql().queryForObject("SELECT COUNT(*) FROM " + table + " WHERE space_id = ?", Integer.class, space)).as(table).isZero();
        assertThat(sql().queryForObject("SELECT COUNT(*) FROM app_settings WHERE id = ?", Integer.class, space)).isZero();
        assertThat(spaces.isActive(1)).isTrue();
    }

    @Test void theNumberOfOpenInvitesIsLimitedAndInvitesArePaginatedOnServer() throws Exception {
        for (int i = 0; i < 50; i++) invite(admin);
        call(admin, post("/api/admin/team/invites"), Map.of()).andExpect(status().isBadRequest());

        // 服务端分页：第 1 页、第 5 页与非法分页参数校验
        var page1 = mapper.readTree(read(admin, "/api/admin/team/invites?page=1&size=10").andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(50)).andExpect(jsonPath("$.page").value(1)).andExpect(jsonPath("$.size").value(10))
            .andExpect(jsonPath("$.items.length()").value(10)).andReturn().getResponse().getContentAsString());
        read(admin, "/api/admin/team/invites?page=5&size=10").andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(50)).andExpect(jsonPath("$.page").value(5)).andExpect(jsonPath("$.items.length()").value(10));
        read(admin, "/api/admin/team/invites?page=6&size=10").andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(50)).andExpect(jsonPath("$.items").isEmpty());
        read(admin, "/api/admin/team/invites?page=0&size=10").andExpect(status().isBadRequest());
        read(admin, "/api/admin/team/invites?page=1&size=51").andExpect(status().isBadRequest());

        // 撤销一个后保留历史记录（total 仍为 50），同时释放一个生效中名额
        int firstId = page1.path("items").get(0).path("id").asInt();
        call(admin, delete("/api/admin/team/invites/" + firstId), Map.of()).andExpect(status().isOk());
        call(admin, post("/api/admin/team/invites"), Map.of()).andExpect(status().isOk());
        read(admin, "/api/admin/team/invites?page=1&size=10").andExpect(jsonPath("$.total").value(51));
    }
}
