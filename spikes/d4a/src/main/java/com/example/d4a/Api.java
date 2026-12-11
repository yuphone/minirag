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

/**
 * D4a 最小演示：登录 / 角色 / 内容分级 / 发布审批 / 审计 / 紧急下线。
 *
 * 定位与边界：
 * - 这是"能跑的权限最小闭环"，用于验证过滤语义与审计是否成立，**不是生产实现**；
 * - 未实现：失败锁定、会话过期、MFA、TLS、审计只追加（详见 spikes/D4a/record.md §5）；
 * - 会话存在数据库（sess 表），每次请求校验 token，便于演示"删行即失效"。
 *
 * 可见性语义（本类最关键的一条）：
 * - 内部角色（admin/internal）：ACL 内全部可见，"发布"只管对外；
 * - 外部客户（customer）：需同时满足 ACL + visibility=external + published=true。
 *   第一版把 published 当成所有人的前置条件，导致内部成员也看不到内部文档，已修正。
 */
@RestController
public class Api {

    /** 数据库访问；本演示直接写 SQL，不走 ORM，方便看清过滤条件。 */
    private final JdbcTemplate jdbc;
    /** 口令哈希器：BCrypt，数据库只存哈希，不存明文。 */
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();
    /** JSON 读写：解析嵌入响应、拼装返回体。 */
    private final ObjectMapper om = new ObjectMapper();
    /** 出站 HTTP 客户端：只用于调百炼嵌入接口；连接超时 10 秒，避免线程被长时间挂住。 */
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** 百炼兼容接口基址（含 /v1），来自环境变量，不落配置文件。 */
    private final String base = System.getenv().getOrDefault("BAILIAN_BASE_URL", "");
    /** 百炼 API Key；只在内存中，不打印、不写日志。 */
    private final String key = System.getenv().getOrDefault("BAILIAN_API_KEY", "");
    /** 嵌入模型 ID，默认 text-embedding-v4（锁定 1024 维）。 */
    private final String embModel = System.getenv().getOrDefault("EMBEDDING_MODEL_ID", "text-embedding-v4");

    public Api(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 登录请求体；record 只做字段承载，无逻辑。 */
    record Login(String username, String password) {}

    /**
     * 写一条审计。所有鉴权分支（成功与拒绝）都必须调用，拒绝也要留痕。
     *
     * @param actor  操作者用户名；未登录场景固定写 anonymous
     * @param action login/query/publish/unpublish/export/audit_read
     * @param target 操作对象（文档 id、问题文本、doc-list 等）
     * @param result 结果描述，含拒绝原因或命中条数
     */
    private void audit(String actor, String action, String target, String result) {
        jdbc.update("INSERT INTO audit_log(actor,action,target,result) VALUES (?,?,?,?)", actor, action, target, result);
    }

    /**
     * 由 token 解析当前用户。token 为空、库中无对应行（例如已被删除）一律返回 null。
     *
     * @return 含 id/username/role 的行；无效会话返回 null
     */
    private Map<String, Object> user(String token) {
        if (token == null || token.isBlank()) return null;
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT u.id, u.username, u.role FROM sess s JOIN app_user u ON u.id=s.user_id WHERE s.token=?", token);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 统一的 401 响应；不区分"没有 token"与"token 失效"，避免给枚举留线索。 */
    private ResponseEntity<Object> need(Map<String, Object> u) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "未登录或会话无效");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(body);
    }

    /**
     * 登录：校验口令 -> 生成随机 token -> 写 sess -> 记审计。
     * 口令错误与用户不存在返回同一个 401，且都记 denied，避免账号枚举。
     */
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

    /**
     * 调百炼兼容接口取单条文本的 1024 维向量。
     *
     * 失败即抛异常（由调用方转 503），不返回零向量——零向量会让检索"看起来成功但全是噪声"。
     *
     * @return pgvector 可接受的字符串形式："[0.1,0.2,...]"
     */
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

    /** 嵌入失败重试一次（间隔 300ms）；两次都失败才把异常抛给上层。 */
    private String embedWithRetry(String text) throws Exception {
        try {
            return embed(text);
        } catch (Exception first) {
            Thread.sleep(300);
            return embed(text);
        }
    }

    /**
     * 检索问答：鉴权 -> 取查询向量 -> 带权限过滤的向量检索 -> 写审计。
     *
     * 过滤落在 SQL 里（不是取回后再删），因此越权内容不会进入候选集，
     * 也不会出现在返回体或后续生成的上下文里。
     */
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

    /**
     * 对外发布：仅 admin。发布只影响"外部客户是否可见"，不改变 visibility 分级。
     * 无权限者返回 403 并留痕。
     */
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

    /**
     * 紧急下线：仅 admin，单条 SQL 更新 published=false，无需审批。
     * 返回真实耗时（毫秒），用于对照"5 分钟内下线"的目标。
     */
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

    /** 导出：仅 admin；当前只导出文档清单，不 packages 正文（缺口见记录 §5）。 */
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

    /** 审计查询：仅 admin，按 id 倒序取最近 30 条，供演示与核对。 */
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

    /** 自检接口：返回当前身份，用于确认 token 是否有效。 */
    @GetMapping("/whoami")
    public ResponseEntity<Object> whoami(@RequestParam(required = false) String token) {
        Map<String, Object> u = user(token);
        if (u == null) return need(null);
        return ResponseEntity.ok(Map.of("username", u.get("username"), "role", u.get("role")));
    }
}
