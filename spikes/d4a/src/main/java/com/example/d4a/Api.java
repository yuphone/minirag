package com.example.d4a;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** D4a 最小演示：登录 / 角色 / 内容分级 / 发布审批 / 审计 / 紧急下线。不是生产实现。 */
@RestController
public class Api {

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final String base = System.getenv().getOrDefault("BAILIAN_BASE_URL", "");
    private final String key = System.getenv().getOrDefault("BAILIAN_API_KEY", "");
    private final String embModel = System.getenv().getOrDefault("EMBEDDING_MODEL_ID", "text-embedding-v4");

    public Api(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Login(String username, String password) {}

    private void audit(String actor, String action, String target, String result) {
        jdbc.update("INSERT INTO audit_log(actor,action,target,result) VALUES (?,?,?,?)", actor, action, target, result);
    }

    private Map<String, Object> user(String token) {
        if (token == null || token.isBlank()) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT u.id, u.username, u.role FROM sess s JOIN app_user u ON u.id=s.user_id WHERE s.token=?", token);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ResponseEntity<Object> need(Map<String, Object> u) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "未登录或会话无效");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
    }

    @PostMapping("/login")
    public ResponseEntity<Object> login(@RequestBody Login in) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username, pw, role FROM app_user WHERE username=?", in.username());
        if (rows.isEmpty() || !enc.matches(in.password(), (String) rows.get(0).get("pw"))) {
            audit(in.username(), "login", "-", "denied");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "用户名或密码错误"));
        }
        String token = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO sess(token,user_id) VALUES (?,?)", token, rows.get(0).get("id"));
        audit(in.username(), "login", "-", "ok");
        return ResponseEntity.ok(Map.of("token", token, "role", rows.get(0).get("role")));
    }

    private String embed(String text) throws Exception {
        String body = om.writeValueAsString(Map.of("model", embModel, "input", List.of(text), "dimensions", 1024));
        HttpRequest req = HttpRequest.newBuilder(URI.create(base.replaceAll("/$", "") + "/embeddings"))
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("embed http=" + res.statusCode());
        JsonNode node = om.readTree(res.body()).get("data").get(0).get("embedding");
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < node.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(node.get(i).asDouble());
        }
        return sb.append(']').toString();
    }

    private String embedWithRetry(String text) throws Exception {
        try {
            return embed(text);
        } catch (Exception first) {
            Thread.sleep(300);
            return embed(text);
        }
    }

    @GetMapping("/ask")
    public ResponseEntity<Object> ask(@RequestParam String q, @RequestParam(required = false) String token) throws Exception {
        Map<String, Object> u = user(token);
        if (u == null) {
            audit("anonymous", "query", q, "denied-unauthenticated");
            return need(null);
        }
        String role = (String) u.get("role");
        int uid = (Integer) u.get("id");
        String vec;
        try {
            vec = embedWithRetry(q);
        } catch (Exception e) {
            audit((String) u.get("username"), "query", q, "error embed: " + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "检索不可用（嵌入调用失败），请稍后重试"));
        }
        // 内部角色：ACL 内全可见（发布只管"对外"）；外部客户：ACL + 可见性=external + 已发布
        String sql = """
                SELECT c.doc_id, c.seq, d.visibility, left(c.content, 90) AS snip
                FROM chunks c JOIN doc d ON d.doc_id = c.doc_id
                WHERE EXISTS (SELECT 1 FROM doc_acl a WHERE a.doc_id = c.doc_id AND a.user_id = ?)
                  AND ( (? IN ('admin','internal')) OR (d.visibility = 'external' AND d.published = TRUE) )
                ORDER BY c.embedding <=> ?::vector
                LIMIT 5
                """;
        List<Map<String, Object>> hits = jdbc.queryForList(sql, uid, role, vec);
        audit((String) u.get("username"), "query", q, "ok hits=" + hits.size());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("role", role);
        body.put("hits", hits);
        body.put("hit_count", hits.size());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/publish")
    public ResponseEntity<Object> publish(@RequestParam String doc, @RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        if (!"admin".equals(u.get("role"))) {
            audit((String) u.get("username"), "publish", doc, "denied-role");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "无发布权限"));
        }
        int n = jdbc.update("UPDATE doc SET published=TRUE WHERE doc_id=?", doc);
        audit((String) u.get("username"), "publish", doc, n > 0 ? "ok" : "not-found");
        return ResponseEntity.ok(Map.of("doc", doc, "published", n > 0));
    }

    @PostMapping("/unpublish")
    public ResponseEntity<Object> unpublish(@RequestParam String doc, @RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        if (!"admin".equals(u.get("role"))) {
            audit((String) u.get("username"), "unpublish", doc, "denied-role");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "无下线权限"));
        }
        long t0 = System.nanoTime();
        int n = jdbc.update("UPDATE doc SET published=FALSE WHERE doc_id=?", doc);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        audit((String) u.get("username"), "unpublish", doc, "ok " + ms + "ms");
        return ResponseEntity.ok(Map.of("doc", doc, "unpublished", n > 0, "elapsed_ms", ms));
    }

    @GetMapping("/export")
    public ResponseEntity<Object> export(@RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        if (!"admin".equals(u.get("role"))) {
            audit((String) u.get("username"), "export", "-", "denied-role");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "无导出权限"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT doc_id, visibility, published FROM doc ORDER BY doc_id");
        audit((String) u.get("username"), "export", "doc-list", "ok rows=" + rows.size());
        return ResponseEntity.ok(Map.of("rows", rows.size(), "items", rows));
    }

    @GetMapping("/audit")
    public ResponseEntity<Object> auditList(@RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        if (!"admin".equals(u.get("role"))) {
            audit((String) u.get("username"), "audit_read", "-", "denied-role");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "无审计查看权限"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, actor, action, target, result, ts FROM audit_log ORDER BY id DESC LIMIT 30");
        return ResponseEntity.ok(Map.of("count", rows.size(), "items", rows));
    }

    @GetMapping("/whoami")
    public ResponseEntity<Object> whoami(@RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        return ResponseEntity.ok(Map.of("username", u.get("username"), "role", u.get("role")));
    }
}
