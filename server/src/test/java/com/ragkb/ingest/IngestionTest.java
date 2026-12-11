package com.ragkb.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * ingestion 的 8 条验收测试（测试先行）。
 *
 * 环境：真实 PostgreSQL 16；嵌入用确定性假实现（不访问外网、不花钱），
 * worker 定时关闭，测试里手动调用 processOne() 推进，避免 flaky。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class IngestionTest {

    /** 记录假嵌入被调用次数，用于断言"重试了 3 次"。 */
    private static final AtomicInteger EMBED_CALLS = new AtomicInteger();
    /** 前 N 次调用失败，用于构造"重试后成功"的场景。 */
    private static final AtomicInteger FAIL_FIRST = new AtomicInteger();

    /** 测试专用嵌入实现：返回 1024 维确定性向量。 */
    @TestConfiguration
    static class FakeEmbedding {
        @Bean
        @Primary
        EmbeddingClient fakeEmbeddingClient() {
            return texts -> {
                int n = EMBED_CALLS.incrementAndGet();
                if (n <= FAIL_FIRST.get()) {
                    throw new EmbeddingClient.EmbeddingException("fake failure #" + n, null);
                }
                return texts.stream().map(t -> {
                    float[] v = new float[1024];
                    for (int i = 0; i < v.length; i++) {
                        v[i] = (float) Math.sin((t.hashCode() + i) % 1000 * 0.01);
                    }
                    return v;
                }).toList();
            };
        }
    }

    /** 走完整拦截器链。 */
    @Autowired
    private MockMvc mvc;
    /** 直接查库断言状态与级联。 */
    @Autowired
    private JdbcTemplate jdbc;
    /** 手动推进 worker。 */
    @Autowired
    private IngestionWorker worker;
    /** 手动触发孤儿文件清理。 */
    @Autowired
    private OrphanCleanupJob orphanCleanup;

    private final ObjectMapper om = new ObjectMapper();
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();

    /** 每个用例重置数据、清空上传目录与计数器。 */
    @BeforeEach
    void reset() throws Exception {
        jdbc.execute("TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.doc_acl, ragkb.chunks, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "internal_admin", enc.encode("Passw0rd!"), "admin");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "internal_user", enc.encode("Passw0rd!"), "internal");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "customer", enc.encode("Passw0rd!"), "customer");
        EMBED_CALLS.set(0);
        FAIL_FIRST.set(0);
        Path dir = Path.of("target/test-uploads");
        if (Files.exists(dir)) {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    /** 登录并返回 (SID, XSRF) 两个 cookie。 */
    private Cookie[] login(String username) throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\"}")).andReturn();
        String sid = null, xsrf = null;
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) sid = h.substring(4, h.indexOf(';'));
            if (h.startsWith("XSRF-TOKEN=")) xsrf = h.substring(11, h.indexOf(';'));
        }
        return new Cookie[]{new Cookie("SID", sid), new Cookie("XSRF-TOKEN", xsrf)};
    }

    /** 上传一份文本，返回响应体。 */
    private String upload(Cookie[] c, String name, String content) throws Exception {
        MockMultipartFile f = new MockMultipartFile("file", name, "text/plain",
                content.getBytes(StandardCharsets.UTF_8));
        return mvc.perform(multipart("/api/v1/documents").file(f).cookie(c)
                        .header("X-XSRF-TOKEN", c[1].getValue()))
                .andReturn().getResponse().getContentAsString();
    }

    /** 用例 1：上传即回执，状态 pending，且不在请求内等嵌入。 */
    @Test
    void uploadReturnsReceiptAndStaysPending() throws Exception {
        Cookie[] c = login("internal_user");
        String body = upload(c, "a.md", "这是一份测试资料。");
        String docId = om.readTree(body).get("docId").asText();
        assertThat(om.readTree(body).get("status").asText()).isEqualTo("pending");
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc WHERE doc_id=?", String.class, docId))
                .isEqualTo("pending");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks WHERE doc_id=?", Integer.class, docId))
                .isZero();
        assertThat(EMBED_CALLS.get()).isZero();          // 证明上传没同步嵌入
    }

    /** 用例 2：同内容去重，返回同一 docId，块数不变。 */
    @Test
    void duplicateContentIsDeduped() throws Exception {
        Cookie[] c = login("internal_user");
        String first = om.readTree(upload(c, "a.md", "重复内容测试。")).get("docId").asText();
        worker.processOne();
        int chunksAfterFirst = jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks", Integer.class);
        var dup = om.readTree(upload(c, "b.md", "重复内容测试。"));
        assertThat(dup.get("duplicate").asBoolean()).isTrue();
        assertThat(dup.get("docId").asText()).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks", Integer.class)).isEqualTo(chunksAfterFirst);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.doc", Integer.class)).isEqualTo(1);
    }

    /** 用例 3：空文件 400、超限 413，且都不落库。 */
    @Test
    void emptyAndOversizeAreRejected() throws Exception {
        Cookie[] c = login("internal_user");
        mvc.perform(multipart("/api/v1/documents")
                        .file(new MockMultipartFile("file", "e.md", "text/plain", new byte[0]))
                        .cookie(c).header("X-XSRF-TOKEN", c[1].getValue()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.accepted").value(false));
        byte[] big = new byte[6000];
        mvc.perform(multipart("/api/v1/documents")
                        .file(new MockMultipartFile("file", "big.md", "text/plain", big))
                        .cookie(c).header("X-XSRF-TOKEN", c[1].getValue()))
                .andExpect(status().isPayloadTooLarge());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.doc", Integer.class)).isZero();
    }

    /** 用例 4：1,200 字按 500/50 切出 3 块。 */
    @Test
    void chunkCountFollowsRule() throws Exception {
        Cookie[] c = login("internal_user");
        String text = "字".repeat(1200);
        upload(c, "long.md", text);
        worker.processOne();
        String docId = jdbc.queryForObject("SELECT doc_id FROM ragkb.doc", String.class);
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc WHERE doc_id=?", String.class, docId))
                .isEqualTo("ready");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks WHERE doc_id=?", Integer.class, docId))
                .isEqualTo(3);
    }

    /** 用例 5：SLA 模拟——状态按 pending→processing→ready 推进，且耗时远小于 10 分钟。 */
    @Test
    void processingCompletesWithinSlaSimulation() throws Exception {
        Cookie[] c = login("internal_user");
        upload(c, "sla.md", "SLA 推进测试内容。");
        Instant start = Instant.now();
        int guard = 0;
        while (jdbc.queryForObject("SELECT count(*) FROM ragkb.doc WHERE status='pending'", Integer.class) > 0
                && guard++ < 5) {
            worker.processOne();
        }
        Duration took = Duration.between(start, Instant.now());
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc", String.class)).isEqualTo("ready");
        assertThat(took).isLessThan(Duration.ofMinutes(10));
    }

    /** 用例 6：删除级联清理块、授权与文件。 */
    @Test
    void deleteCascadesChunksAclAndFile() throws Exception {
        Cookie[] c = login("internal_user");
        String docId = om.readTree(upload(c, "del.md", "待删除资料。")).get("docId").asText();
        worker.processOne();
        String path = jdbc.queryForObject("SELECT storage_path FROM ragkb.doc WHERE doc_id=?", String.class, docId);
        Cookie[] admin = login("internal_admin");
        mvc.perform(delete("/api/v1/documents/" + docId).cookie(admin)
                        .header("X-XSRF-TOKEN", admin[1].getValue()))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks WHERE doc_id=?", Integer.class, docId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.doc_acl WHERE doc_id=?", Integer.class, docId)).isZero();
        assertThat(Files.exists(Path.of(path))).isFalse();
    }

    /** 用例 7：客户上传 403，并留 denied-role 审计。 */
    @Test
    void customerCannotUpload() throws Exception {
        Cookie[] c = login("customer");
        mvc.perform(multipart("/api/v1/documents")
                        .file(new MockMultipartFile("file", "x.md", "text/plain", "x".getBytes(StandardCharsets.UTF_8)))
                        .cookie(c).header("X-XSRF-TOKEN", c[1].getValue()))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='upload' AND result='denied-role'",
                Integer.class)).isEqualTo(1);
    }

    /** 用例 9：同内容不同可见性必须各存一份（去重键 = hash + visibility）。 */
    @Test
    void dedupeKeyIncludesVisibility() throws Exception {
        Cookie[] c = login("internal_user");
        String a = om.readTree(upload(c, "a.md", "同内容不同可见性。")).get("docId").asText();
        MockMultipartFile f = new MockMultipartFile("file", "b.md", "text/plain",
                "同内容不同可见性。".getBytes(StandardCharsets.UTF_8));
        String body = mvc.perform(multipart("/api/v1/documents").file(f).param("visibility", "external")
                        .cookie(c).header("X-XSRF-TOKEN", c[1].getValue()))
                .andReturn().getResponse().getContentAsString();
        String b = om.readTree(body).get("docId").asText();
        assertThat(b).isNotEqualTo(a);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.doc", Integer.class)).isEqualTo(2);
    }

    /** 用例 10：processing 超时（模拟崩溃）被重置；超过尝试上限则进 failed（死信）。 */
    @Test
    void staleProcessingIsRecoveredOrDeadLettered() throws Exception {
        Cookie[] c = login("internal_user");
        String docId = om.readTree(upload(c, "s.md", "崩溃恢复测试。")).get("docId").asText();
        jdbc.update("UPDATE ragkb.doc SET status='processing', processing_started_at=now()-interval '30 minutes' WHERE doc_id=?", docId);
        assertThat(worker.recoverStale()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc WHERE doc_id=?", String.class, docId)).isEqualTo("pending");

        jdbc.update("UPDATE ragkb.doc SET status='processing', attempts=2, processing_started_at=now()-interval '30 minutes' WHERE doc_id=?", docId);
        worker.recoverStale();
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc WHERE doc_id=?", String.class, docId)).isEqualTo("failed");
    }

    /** 用例 11：孤儿文件（库里没有对应 doc）被清理，在用的文件保留。 */
    @Test
    void orphanFilesAreCleaned() throws Exception {
        Cookie[] c = login("internal_user");
        String docId = om.readTree(upload(c, "keep.md", "在用文件。")).get("docId").asText();
        Path root = Path.of("target/test-uploads");
        Path orphan = root.resolve("orphan-123.md");
        Files.writeString(orphan, "没有库记录的残留文件", StandardCharsets.UTF_8);
        int removed = orphanCleanup.cleanup();
        assertThat(removed).isGreaterThanOrEqualTo(1);
        assertThat(Files.exists(orphan)).isFalse();
        String inUse = jdbc.queryForObject("SELECT storage_path FROM ragkb.doc WHERE doc_id=?", String.class, docId);
        assertThat(Files.exists(Path.of(inUse))).isTrue();
    }

    /** 用例 8：嵌入前两次失败、第三次成功 -> 重试生效且最终 ready。 */
    @Test
    void embeddingRetriesThenSucceeds() throws Exception {
        FAIL_FIRST.set(2);
        Cookie[] c = login("internal_user");
        upload(c, "retry.md", "重试测试。");
        worker.processOne();
        assertThat(EMBED_CALLS.get()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT status FROM ragkb.doc", String.class)).isEqualTo("ready");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ragkb.chunks", Integer.class)).isEqualTo(1);
    }
}
