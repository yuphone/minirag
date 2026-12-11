package com.ragkb.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * auth-hardening 验收测试。
 *
 * 覆盖：session fixation、登出失效（沿用 AuthFoundationTest）、锁定+管理员解锁、
 * IP 限流、审计篡改被拒、停用即时失效、账号生命周期、非管理员越权。
 */
@SpringBootTest(properties = "ragkb.login.rate-limit.max=20")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthHardeningTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private LoginRateLimiter limiter;

    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();

    /** 每个用例重置数据与限流计数，避免用例间串扰。 */
    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.doc_acl, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE");
        insertUser("root_admin", "admin");
        insertUser("alice", "customer");
        insertUser("bob", "internal");
        limiter.reset();
    }

    private void insertUser(String username, String role) {
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)",
                username, enc.encode("Passw0rd!"), role);
    }

    /** 插入一个"首次登录必须改密"的账号。 */
    private void insertUserMustChange(String username, String role, String password) {
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role,must_change_pw) VALUES (?,?,?,TRUE)",
                username, enc.encode(password), role);
    }

    /** 从响应里解析 SID / XSRF。 */
    private Cookie[] cookiesOf(MvcResult res) {
        String sid = null, xsrf = null;
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) sid = h.substring(4, h.indexOf(';'));
            if (h.startsWith("XSRF-TOKEN=")) xsrf = h.substring(11, h.indexOf(';'));
        }
        return new Cookie[]{new Cookie("SID", sid), new Cookie("XSRF-TOKEN", xsrf)};
    }

    /** 登录并返回 (SID, XSRF)；失败返回 null。 */
    private Cookie[] login(String username, String password) throws Exception {
        return login(username, password, new Cookie[0]);
    }

    /** 带额外 cookie 的登录，用于构造 session fixation。 */
    private Cookie[] login(String username, String password, Cookie[] extra) throws Exception {
        var req = post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}");
        if (extra != null && extra.length > 0) {
            req.cookie(extra);
        }
        MvcResult res = mvc.perform(req).andReturn();
        if (res.getResponse().getStatus() != 200) {
            return null;
        }
        String sid = null, xsrf = null;
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) sid = h.substring(4, h.indexOf(';'));
            if (h.startsWith("XSRF-TOKEN=")) xsrf = h.substring(11, h.indexOf(';'));
        }
        return new Cookie[]{new Cookie("SID", sid), new Cookie("XSRF-TOKEN", xsrf)};
    }

    /** 用管理员身份做一次写操作。 */
    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder asAdmin(
            Cookie[] admin, String path) {
        return post(path).cookie(admin).header("X-XSRF-TOKEN", admin[1].getValue());
    }

    /** session fixation：登录必须换新 SID，预置的旧值不可用。 */
    @Test
    void loginRotatesSessionId() throws Exception {
        Cookie fixed = new Cookie("SID", "attacker-fixed-value");
        Cookie[] c = login("alice", "Passw0rd!", new Cookie[]{fixed});

        assertThat(c).isNotNull();
        assertThat(c[0].getValue()).isNotEqualTo("attacker-fixed-value");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.sess WHERE token_hash = ?",
                Integer.class, SessionService.sha256("attacker-fixed-value"))).isZero();

        mvc.perform(get("/api/v1/documents").cookie(fixed)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/documents").cookie(c)).andExpect(status().isOk());
    }

    /** 连续失败锁定后，管理员可解锁；解锁前后响应都不泄露账号状态。 */
    @Test
    void adminCanUnlockLockedAccount() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(login("alice", "wrong-password")).isNull();
        }
        assertThat(login("alice", "Passw0rd!")).isNull();

        Cookie[] admin = login("root_admin", "Passw0rd!");
        mvc.perform(asAdmin(admin, "/api/v1/admin/users/alice/unlock"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unlocked").value(true));

        assertThat(login("alice", "Passw0rd!")).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='user.unlock' AND result='ok'",
                Integer.class)).isEqualTo(1);
    }

    /** 同一 IP 超过窗口上限：第 21 次直接 429，且留审计。 */
    @Test
    void loginRateLimitedPerIp() throws Exception {
        for (int i = 0; i < 20; i++) {
            assertThat(login("ghost", "whatever")).isNull();
        }
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"ghost\",\"password\":\"whatever\"}"))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(429);
        assertThat(res.getResponse().getContentAsString()).contains("rate_limited");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='login' AND result='rate-limited'",
                Integer.class)).isEqualTo(1);
    }

    /** 审计只追加：UPDATE/DELETE 被拒，保留期函数可清理旧行。 */
    @Test
    void auditLogRejectsTampering() {
        jdbc.update("INSERT INTO ragkb.audit_log(actor,action,target,result) VALUES ('tester','probe','-','ok')");
        int before = jdbc.queryForObject("SELECT count(*) FROM ragkb.audit_log", Integer.class);

        assertThatThrownBy(() -> jdbc.update("UPDATE ragkb.audit_log SET result='tampered'"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ragkb.audit_log"))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.audit_log", Integer.class)).isEqualTo(before);

        jdbc.update("INSERT INTO ragkb.audit_log(actor,action,target,result,ts) "
                + "VALUES ('tester','old','-','ok', now() - interval '400 days')");
        Long removed = jdbc.queryForObject("SELECT ragkb.audit_purge(365)", Long.class);
        assertThat(removed).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.audit_log", Integer.class)).isEqualTo(before);
    }

    /** 停用立即失效：现有会话 401，重新登录也失败；启用后恢复。 */
    @Test
    void disableInvalidatesSessionsImmediately() throws Exception {
        Cookie[] alice = login("alice", "Passw0rd!");
        Cookie[] admin = login("root_admin", "Passw0rd!");

        mvc.perform(asAdmin(admin, "/api/v1/admin/users/alice/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/documents").cookie(alice)).andExpect(status().isUnauthorized());
        assertThat(login("alice", "Passw0rd!")).isNull();

        mvc.perform(asAdmin(admin, "/api/v1/admin/users/alice/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk());
        assertThat(login("alice", "Passw0rd!")).isNotNull();
    }

    /** 生命周期：开通 → 登录 → 删除 → 登录失败；全过程有审计。 */
    @Test
    void adminManagesAccountLifecycle() throws Exception {
        Cookie[] admin = login("root_admin", "Passw0rd!");

        mvc.perform(asAdmin(admin, "/api/v1/admin/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"carol\",\"password\":\"LongEnough#1\",\"role\":\"customer\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.username").value("carol"));

        assertThat(login("carol", "LongEnough#1")).isNotNull();

        mvc.perform(delete("/api/v1/admin/users/carol").cookie(admin)
                        .header("X-XSRF-TOKEN", admin[1].getValue()))
                .andExpect(status().isNoContent());

        assertThat(login("carol", "LongEnough#1")).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='user.create' AND result LIKE 'ok%'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='user.delete' AND result='ok'",
                Integer.class)).isEqualTo(1);
    }

    /** 审计保留期不得低于需求 3.4 的 12 个月：配置 180 天会被抬回 365。 */
    @Test
    void auditRetentionNeverBelowOneYear() {
        AuditRetentionJob job = new AuditRetentionJob(jdbc, 180, false);
        assertThat(job.effectiveRetentionDays()).isEqualTo(365);
        assertThat(new AuditRetentionJob(jdbc, 730, false).effectiveRetentionDays()).isEqualTo(730);
    }

    /** 非管理员访问账号管理接口：403 + 审计拒绝。 */
    @Test
    void nonAdminCannotManageUsers() throws Exception {
        Cookie[] bob = login("bob", "Passw0rd!");
        mvc.perform(post("/api/v1/admin/users").cookie(bob)
                        .header("X-XSRF-TOKEN", bob[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"mallory\",\"password\":\"LongEnough#1\",\"role\":\"admin\"}"))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='user.create' AND result='denied-role'",
                Integer.class)).isEqualTo(1);
    }

    /** 首次登录必须改密：其他接口 403，改密后旧会话失效、新会话可用。 */
    @Test
    void mustChangePasswordBlocksOtherApisUntilChanged() throws Exception {
        insertUserMustChange("first_admin", "admin", "InitialPass#1");
        Cookie[] c = login("first_admin", "InitialPass#1");
        assertThat(c).isNotNull();

        mvc.perform(get("/api/v1/documents").cookie(c))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("password_change_required"));

        mvc.perform(post("/api/v1/auth/password").cookie(c)
                        .header("X-XSRF-TOKEN", c[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"wrong\",\"newPassword\":\"BrandNew#2026\"}"))
                .andExpect(status().isUnauthorized());

        MvcResult res = mvc.perform(post("/api/v1/auth/password").cookie(c)
                        .header("X-XSRF-TOKEN", c[1].getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentPassword\":\"InitialPass#1\",\"newPassword\":\"BrandNew#2026\"}"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie[] rotated = cookiesOf(res);

        mvc.perform(get("/api/v1/documents").cookie(c)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/documents").cookie(rotated)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject(
                "SELECT must_change_pw FROM ragkb.app_user WHERE username='first_admin'", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='password.change' AND result='ok'",
                Integer.class)).isEqualTo(1);
    }

    /** 启动自检拒绝已知默认口令。 */
    @Test
    void startupGuardRejectsKnownDefaultPassword() {
        insertUser("legacy_ops", "admin");
        SmokeAccountGuard guard = new SmokeAccountGuard(jdbc, true, "");
        assertThatThrownBy(() -> guard.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("默认口令");
    }

    /** 首个管理员引导：创建带强制改密标记的账号，已有 admin 时不重复创建。 */
    @Test
    void bootstrapCreatesInitialAdminOnlyOnce() throws Exception {
        jdbc.update("DELETE FROM ragkb.app_user WHERE role = 'admin'");
        InitialAdminBootstrap prod = new InitialAdminBootstrap(jdbc, true, false, "boot_admin", "");
        assertThatThrownBy(prod::createInitialAdmin).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RAGKB_INITIAL_ADMIN_PASSWORD");

        InitialAdminBootstrap boot = new InitialAdminBootstrap(jdbc, true, true, "boot_admin", "");

        String password = boot.createInitialAdmin();
        assertThat(password).isNotNull().hasSizeGreaterThanOrEqualTo(24);
        assertThat(jdbc.queryForObject(
                "SELECT must_change_pw FROM ragkb.app_user WHERE username='boot_admin'", Boolean.class)).isTrue();
        assertThat(boot.createInitialAdmin()).isNull();

        Cookie[] c = login("boot_admin", password);
        assertThat(c).isNotNull();
    }
}
