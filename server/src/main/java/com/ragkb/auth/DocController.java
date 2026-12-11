package com.ragkb.auth;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 资料列表、发布/下线、导出。权限判定与审计都在这里显式写清。 */
@RestController
@RequestMapping("/api/v1")
public class DocController {

    /** 可见性查询。 */
    private final DocService docs;
    /** 审计写入。 */
    private final AuditService audit;
    /** 导出时直接列全表（仅 admin）。 */
    private final JdbcTemplate jdbc;

    public DocController(DocService docs, AuditService audit, JdbcTemplate jdbc) {
        this.docs = docs;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    /** 发布请求体：true 发布，false 下线。 */
    public record PublishRequest(boolean published) {}

    /** 当前账号可见的资料；客户只会拿到已发布的外部内容。 */
    @GetMapping("/documents")
    public Map<String, Object> list(HttpServletRequest req) {
        long uid = (Long) req.getAttribute("uid");
        String role = (String) req.getAttribute("role");
        List<Map<String, Object>> items = docs.listVisible(uid, role);
        audit.append((String) req.getAttribute("username"), "query", "documents", "ok hits=" + items.size());
        return Map.of("items", items);
    }

    /** 发布/下线：仅 admin，操作留痕（action 区分 publish 与 unpublish）。 */
    @PostMapping("/documents/{docId}/publish")
    public ResponseEntity<Object> publish(@PathVariable String docId, @RequestBody PublishRequest body,
                                          HttpServletRequest req) {
        String role = (String) req.getAttribute("role");
        String actor = (String) req.getAttribute("username");
        String action = body.published() ? "publish" : "unpublish";
        if (!"admin".equals(role)) {
            audit.append(actor, action, docId, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无发布权限"));
        }
        long t0 = System.nanoTime();
        int n = docs.setPublished(docId, body.published());
        long ms = (System.nanoTime() - t0) / 1_000_000;
        audit.append(actor, action, docId, n > 0 ? "ok" : "not-found");
        return ResponseEntity.ok(Map.of("docId", docId, "published", body.published(), "elapsedMs", ms));
    }

    /** 导出清单：仅 admin；当前只导出元数据，正文导出属后续变更。 */
    @GetMapping("/export")
    public ResponseEntity<Object> export(HttpServletRequest req) {
        String role = (String) req.getAttribute("role");
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(role)) {
            audit.append(actor, "export", "doc-list", "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无导出权限"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT doc_id, visibility, published FROM ragkb.doc ORDER BY doc_id");
        audit.append(actor, "export", "doc-list", "ok rows=" + rows.size());
        return ResponseEntity.ok(Map.of("rows", rows.size(), "items", rows));
    }
}
