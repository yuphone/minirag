package com.ragkb.qa;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import com.ragkb.ingest.EmbeddingClient;

/**
 * CI 冒烟：真实 HTTP + 随机端口，登录、CSRF、SSE 全走网络。
 *
 * 生成模型是本地假上游（FakeChatModel），嵌入/重排是假实现，
 * 因此不需要百炼 key，也不会访问外网；任一断言失败都会让 mvn verify 失败。
 *
 * 五题覆盖：正常回答、结构化拒答、首字超时、流中断、熔断快速失败。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class HttpSmokeTest {

    /** 本地假上游；静态创建以便测试配置注入地址。 */
    private static final FakeChatModel FAKE = new FakeChatModel();

    @TestConfiguration
    static class Fakes {
        /** 关键词向量：所有文本都命中同一维，保证检索稳定返回预置文档。 */
        @Bean
        @Primary
        EmbeddingClient fakeEmbedding() {
            return texts -> texts.stream().map(t -> {
                float[] v = new float[1024];
                v[0] = 1f;
                return v;
            }).toList();
        }

        @Bean
        @Primary
        RerankClient fakeRerank() {
            return (q, chunks, n) -> {
                List<RerankClient.Scored> out = new ArrayList<>();
                for (int i = 0; i < Math.min(n, chunks.size()); i++) {
                    out.add(new RerankClient.Scored(i, 0.9 - i * 0.1));
                }
                return out;
            };
        }

        /** 真实客户端 + 假上游：首字 400ms、熔断阈值 2，便于在冒烟里覆盖超时与熔断。 */
        @Bean
        @Primary
        LlmClient fakeChatClient() {
            return new DashScopeLlmClient(FAKE.url(), "test-key", "fake-chat",
                    Duration.ofMillis(400), Duration.ofSeconds(4), Duration.ofMillis(500), 2);
        }
    }

    @LocalServerPort
    private int port;
    @Autowired
    private JdbcTemplate jdbc;

    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .cookieHandler(cookies)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @AfterAll
    static void stopFake() {
        FAKE.close();
    }

    @BeforeEach
    void seed() {
        jdbc.execute("""
                TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.feedback, ragkb.qa_log,
                         ragkb.doc_acl, ragkb.chunks, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE""");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)",
                "smoke_user", enc.encode("Passw0rd!"), "internal");
        jdbc.update("INSERT INTO ragkb.doc(doc_id,title,visibility,published,status,content_hash) "
                + "VALUES ('smoke-doc','冒烟资料','internal',TRUE,'ready','smoke-hash')");
        jdbc.update("INSERT INTO ragkb.chunks(doc_id,seq,content,embedding) VALUES (?,?,?,CAST(? AS vector))",
                "smoke-doc", 0, "冒烟资料正文", literal());
        jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) "
                + "SELECT 'smoke-doc', id FROM ragkb.app_user WHERE username='smoke_user'");
        cookies.getCookieStore().removeAll();
        FAKE.mode(FakeChatModel.Mode.NORMAL);
    }

    /** scope 维一热向量，与假嵌入保持一致。 */
    private String literal() {
        StringBuilder sb = new StringBuilder("[1");
        for (int i = 1; i < 1024; i++) {
            sb.append(",0");
        }
        return sb.append(']').toString();
    }

    @Test
    void smokeOverRealHttp() throws Exception {
        login();
        assertCsrfBlocksMissingHeader();
        int questions = 0;

        // 1) 正常：token + citations + done.passed
        FAKE.mode(FakeChatModel.Mode.NORMAL);
        List<Sse> normal = ask("冒烟正常问题");
        questions++;
        assertThat(normal.stream().map(Sse::event).toList()).contains("token", "citations", "done");
        assertThat(text(normal)).contains("正常回答");
        assertThat(data(normal, "done")).contains("\"citationCheck\":\"passed\"")
                .contains("\"timings\"").contains("\"firstTokenMs\"");

        // 2) 拒答：结构化标记必须转成 refusal，不下发 citations
        FAKE.mode(FakeChatModel.Mode.REFUSAL);
        List<Sse> refusal = ask("冒烟拒答问题");
        questions++;
        assertThat(data(refusal, "refusal")).contains("no_answer");
        assertThat(refusal.stream().map(Sse::event).toList()).doesNotContain("citations");

        // 3) 超时：首字超时两次后 unavailable(partial=false)
        FAKE.mode(FakeChatModel.Mode.SLOW_HEADERS);
        List<Sse> timeout = ask("冒烟超时问题");
        questions++;
        assertThat(data(timeout, "unavailable")).contains("\"partial\":false");
        assertThat(data(timeout, "done")).contains("\"citationCheck\":\"unavailable\"");

        // 4) 流中断：已发 token 后断开，仍必须 unavailable(partial=true)
        FAKE.mode(FakeChatModel.Mode.BREAK_STREAM);
        List<Sse> broken = ask("冒烟断流问题");
        questions++;
        assertThat(text(broken)).contains("半截");
        assertThat(data(broken, "unavailable")).contains("\"partial\":true");

        // 5) 熔断：阈值 2 已触发，下一次必须快速失败且不再打到上游
        int hitsBefore = FAKE.hits();
        FAKE.mode(FakeChatModel.Mode.NORMAL);
        long started = System.currentTimeMillis();
        List<Sse> fastFail = ask("冒烟熔断问题");
        long elapsed = System.currentTimeMillis() - started;
        questions++;
        assertThat(data(fastFail, "unavailable")).contains("\"partial\":false");
        assertThat(elapsed).isLessThan(1000L);
        assertThat(FAKE.hits()).isEqualTo(hitsBefore);

        assertThat(questions).isBetween(3, 5);
        assertThat(fakeHitsTotal()).isEqualTo(5);        // 正常 1 + 拒答 1 + 超时 2 + 断流 1
        Map<String, Integer> checks = new java.util.HashMap<>();
        jdbc.queryForList("SELECT citation_check FROM ragkb.qa_log", String.class)
                .forEach(c -> checks.merge(c, 1, Integer::sum));
        assertThat(checks).containsEntry("passed", 1).containsEntry("refused", 1)
                .containsEntry("unavailable", 3);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.audit_log WHERE action='unavailable'", Integer.class)).isEqualTo(3);
    }

    /** 登录并断言拿到会话与 CSRF cookie。 */
    private void login() throws Exception {
        HttpResponse<String> res = send(HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"smoke_user\",\"password\":\"Passw0rd!\"}")));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("\"mustChangePassword\":false");
        assertThat(cookie("SID")).isNotBlank();
        assertThat(cookie("XSRF-TOKEN")).isNotBlank();
    }

    /** 已登录但缺 CSRF 头：写操作必须 403，证明 CSRF 真的在生效。 */
    private void assertCsrfBlocksMissingHeader() throws Exception {
        HttpResponse<String> res = send(HttpRequest.newBuilder(uri("/api/v1/ask/stream"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"缺 CSRF\"}")));
        assertThat(res.statusCode()).isEqualTo(403);
        assertThat(res.body()).contains("csrf");
    }

    /** 带 CSRF 头发起 SSE 提问，读到流结束。 */
    private List<Sse> ask(String question) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri("/api/v1/ask/stream"))
                .header("Content-Type", "application/json")
                .header("X-XSRF-TOKEN", cookie("XSRF-TOKEN"))
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"" + question + "\"}"))
                .build();
        HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        List<Sse> events = new ArrayList<>();
        String name = "message";
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:")) {
                    name = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    String payload = line.substring(5).trim();
                    if (!payload.isEmpty()) {
                        events.add(new Sse(name, payload));
                    }
                }
            }
        }
        return events;
    }

    /** SSE 事件：名字 + 原始 JSON。 */
    private record Sse(String event, String data) {}

    /** 拼接所有 token 文本。 */
    private String text(List<Sse> events) {
        StringBuilder sb = new StringBuilder();
        for (Sse e : events) {
            if (e.event().equals("token")) {
                int i = e.data().indexOf("\"text\":\"");
                if (i >= 0) {
                    sb.append(e.data().substring(i + 8).replaceAll("\"}$", ""));
                }
            }
        }
        return sb.toString();
    }

    /** 取指定事件的原始负载。 */
    private String data(List<Sse> events, String name) {
        return events.stream().filter(e -> e.event().equals(name))
                .map(Sse::data).findFirst().orElse("");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 读取当前 cookie 值。 */
    private String cookie(String name) {
        AtomicReference<String> found = new AtomicReference<>("");
        cookies.getCookieStore().getCookies().forEach(c -> {
            if (c.getName().equals(name)) {
                found.set(c.getValue());
            }
        });
        return found.get();
    }

    /** 假上游收到的请求总数（含超时重试）。 */
    private int fakeHitsTotal() {
        return FAKE.hits();
    }
}
