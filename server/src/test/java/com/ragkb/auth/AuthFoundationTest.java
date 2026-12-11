package com.ragkb.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.servlet.http.Cookie;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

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
 * auth-foundation 的六条验收测试（测试先行）。
 *
 * 环境：真实 PostgreSQL 16（本地 Docker 的 ragkb_auth_test 库），不用 H2。
 * 每条用例独立播种数据：三个账号 + 三份资料（内部 / 外部已发布 / 外部未发布）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AuthFoundationTest {

    /** 走完整拦截器链的 MockMvc。 */
    @Autowired
    private MockMvc mvc;
    /** 直接改库，用于构造超时会话与清理数据。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 解析登录响应体。 */
    private final ObjectMapper om = new ObjectMapper();
    /** 与生产一致的哈希器，保证播种口令能被 AuthService 校验。 */
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();

    /** 每个用例前重置数据，避免用例间互相污染。 */
    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.doc_acl, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE");
        insertUser("internal_admin", "admin");
        insertUser("internal_user", "internal");
        insertUser("customer", "customer");
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published) VALUES ('doc-int','内部手册','internal',false)");
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published) VALUES ('doc-ext','对外手册','external',true)");
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published) VALUES ('doc-ext-draft','对外草稿','external',false)");
        // 客户也被授予内部文档的 ACL：这样"看不到"只能由可见性规则解释，而不是 ACL 缺失
        grant("internal_admin", "doc-int", "doc-ext", "doc-ext-draft");
        grant("internal_user", "doc-int", "doc-ext", "doc-ext-draft");
        grant("customer", "doc-int", "doc-ext", "doc-ext-draft");
    }

    /** 播种一个账号，统一口令 Passw0rd!。 */
    private void insertUser(String username, String role) {
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)",
                username, enc.encode("Passw0rd!"), role);
    }

    /** 给账号授予资料可见性（ACL 默认拒绝，必须显式插入）。 */
    private void grant(String username, String... docIds) {
        Long uid = jdbc.queryForObject("SELECT id FROM ragkb.app_user WHERE username=?", Long.class, username);
        for (String docId : docIds) {
            jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?)", docId, uid);
        }
    }

    /** 登录并返回 (SID, XSRF)；失败返回 null。 */
    private Cookie[] login(String username, String password) throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn();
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

    /** 用例 1：客户查到 internal → 0 命中（且不给"存在但无权"的线索）。 */
    @Test
    void customerSeesNoInternalDocs() throws Exception {
        Cookie[] c = login("customer", "Passw0rd!");
        String body = mvc.perform(get("/api/v1/documents").cookie(c))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode items = om.readTree(body).get("items");
        Set<String> ids = new java.util.HashSet<>();
        items.forEach(n -> ids.add(n.get("doc_id").asText()));
        assertThat(ids).containsExactly("doc-ext");
        assertThat(ids).doesNotContain("doc-int", "doc-ext-draft");
    }

    /** 用例 2：未登录访问 → 401，且不返回任何数据。 */
    @Test
    void unauthenticatedIsRejected() throws Exception {
        mvc.perform(get("/api/v1/documents"))
           .andExpect(status().isUnauthorized())
           .andExpect(jsonPath("$.code").value("unauthorized"));
    }

    /** 用例 3：internal_user 发布 → 403，并留一条 denied-role 审计。 */
    @Test
    void internalUserCannotPublish() throws Exception {
        Cookie[] c = login("internal_user", "Passw0rd!");
        mvc.perform(post("/api/v1/documents/doc-ext/publish")
                .cookie(c)
                .header("X-XSRF-TOKEN", c[1].getValue())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"published\":true}"))
           .andExpect(status().isForbidden());
        Integer denied = jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='publish' AND result='denied-role'",
                Integer.class);
        assertThat(denied).isEqualTo(1);
    }

    /** 用例 4：连续 5 次失败后锁定；锁定期内即使口令正确也被拒。 */
    @Test
    void lockoutAfterFiveFailures() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(login("customer", "wrong-password")).isNull();
        }
        assertThat(login("customer", "Passw0rd!")).isNull();       // 已锁定
        java.sql.Timestamp until = jdbc.queryForObject(
                "SELECT locked_until FROM ragkb.app_user WHERE username='customer'", java.sql.Timestamp.class);
        assertThat(until).isNotNull();
        assertThat(until.toInstant()).isAfter(java.time.Instant.now());
    }

    /** 用例 5：空闲超时与绝对超时都失效（不用 sleep，直接改库时间）。 */
    @Test
    void idleAndAbsoluteTimeout() throws Exception {
        Cookie[] idle = login("customer", "Passw0rd!");
        jdbc.update("UPDATE ragkb.sess SET last_seen = now() - interval '31 minutes' WHERE token_hash = ?",
                SessionService.sha256(idle[0].getValue()));
        mvc.perform(get("/api/v1/documents").cookie(idle)).andExpect(status().isUnauthorized());

        Cookie[] abs = login("customer", "Passw0rd!");
        jdbc.update("UPDATE ragkb.sess SET created_at = now() - interval '13 hours' WHERE token_hash = ?",
                SessionService.sha256(abs[0].getValue()));
        mvc.perform(get("/api/v1/documents").cookie(abs)).andExpect(status().isUnauthorized());
    }

    /** 用例 6：登出后旧 session 立即失效。 */
    @Test
    void logoutInvalidatesSession() throws Exception {
        Cookie[] c = login("customer", "Passw0rd!");
        mvc.perform(post("/api/v1/auth/logout")
                .cookie(c)
                .header("X-XSRF-TOKEN", c[1].getValue()))
           .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/documents").cookie(c)).andExpect(status().isUnauthorized());
    }
}
