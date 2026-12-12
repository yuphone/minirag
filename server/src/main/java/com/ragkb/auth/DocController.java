package com.ragkb.auth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    /** 可见性切换请求体：只允许 internal（仅内部）或 external（可外发）。 */
    public record VisibilityRequest(String visibility) {}

    /** 授权请求体：用户名列表；空串与重复项会被忽略。 */
    public record AclRequest(List<String> usernames) {}

    /** 当前账号可见的资料；客户只会拿到已发布的外部内容。 */
    @GetMapping("/documents")
    public Map<String, Object> list(HttpServletRequest req) {
        long uid = (Long) req.getAttribute("uid");
        String role = (String) req.getAttribute("role");
        List<Map<String, Object>> items = docs.listVisible(uid, role);
        // 列表浏览单独记 action，避免试点统计把"看一眼资料"算成提问
        audit.append((String) req.getAttribute("username"), "documents.list", "documents",
                "ok hits=" + items.size());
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

    /**
     * 切换可见范围：仅 admin；internal 仅内部可见，external 允许客户在满足发布与 ACL 时可见。
     *
     * @param docId 资料 id
     * @param body  目标可见范围，必须为 internal 或 external
     * @return 200 切换结果；400 取值非法；403 非管理员；404 资料不存在
     */
    @PostMapping("/documents/{docId}/visibility")
    public ResponseEntity<Object> visibility(@PathVariable String docId,
                                             @RequestBody VisibilityRequest body, HttpServletRequest req) {
        String role = (String) req.getAttribute("role");
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(role)) {
            audit.append(actor, "visibility", docId, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无可见性设置权限"));
        }
        String target = body == null ? null : body.visibility();
        if (!"internal".equals(target) && !"external".equals(target)) {
            audit.append(actor, "visibility", docId, "bad-request");
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "bad_request", "message", "可见范围只能为 internal 或 external"));
        }
        if (!docs.exists(docId)) {
            audit.append(actor, "visibility", docId, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        docs.setVisibility(docId, target);
        audit.append(actor, "visibility", docId, "ok " + target);
        return ResponseEntity.ok(Map.of("docId", docId, "visibility", target));
    }

    /**
     * 查看某份资料的授权名单：仅 admin。
     *
     * @param docId 资料 id
     * @return 200 名单；403 非管理员；404 资料不存在
     */
    @GetMapping("/documents/{docId}/acl")
    public ResponseEntity<Object> acl(@PathVariable String docId, HttpServletRequest req) {
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(req.getAttribute("role"))) {
            audit.append(actor, "acl.list", docId, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无授权权限"));
        }
        if (!docs.exists(docId)) {
            audit.append(actor, "acl.list", docId, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        return ResponseEntity.ok(Map.of("docId", docId, "items", docs.acl(docId)));
    }

    /**
     * 批量授权：仅 admin；未知用户名回显，不 500。
     *
     * @param docId 资料 id
     * @param body  用户名列表
     * @return granted / already / unknown 三个数组
     */
    @PostMapping("/documents/{docId}/acl/grant")
    public ResponseEntity<Object> grant(@PathVariable String docId,
                                        @RequestBody(required = false) AclRequest body,
                                        HttpServletRequest req) {
        return changeAcl(docId, body, req, true);
    }

    /**
     * 批量取消授权：仅 admin。
     *
     * @param docId 资料 id
     * @param body  用户名列表
     * @return revoked / not_granted / unknown 三个数组
     */
    @PostMapping("/documents/{docId}/acl/revoke")
    public ResponseEntity<Object> revoke(@PathVariable String docId,
                                         @RequestBody(required = false) AclRequest body,
                                         HttpServletRequest req) {
        return changeAcl(docId, body, req, false);
    }

    /**
     * 授权/取消授权的公共流程：角色 → 参数 → 文档存在 → 变更 → 审计。
     *
     * @param docId 资料 id
     * @param body  用户名列表
     * @param req   当前请求（取 actor/role）
     * @param grant true 授权，false 取消
     * @return 统一响应
     */
    private ResponseEntity<Object> changeAcl(String docId, AclRequest body, HttpServletRequest req,
                                             boolean grant) {
        String action = grant ? "acl.grant" : "acl.revoke";
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(req.getAttribute("role"))) {
            audit.append(actor, action, docId, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无授权权限"));
        }
        List<String> usernames = normalize(body);
        if (usernames.isEmpty()) {
            audit.append(actor, action, docId, "bad-request");
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "bad_request", "message", "用户名不能为空"));
        }
        if (!docs.exists(docId)) {
            audit.append(actor, action, docId, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        DocService.AclChange change = grant ? docs.grant(docId, usernames) : docs.revoke(docId, usernames);
        audit.append(actor, action, docId, "ok changed=" + change.changed().size()
                + " skipped=" + change.skipped().size() + " unknown=" + change.unknown().size());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("docId", docId);
        payload.put(grant ? "granted" : "revoked", change.changed());
        payload.put(grant ? "already" : "not_granted", change.skipped());
        payload.put("unknown", change.unknown());
        // 回显当前可见范围：给客户授权时服务端可能已自动提升为 external，前端据此刷新按钮与提示
        payload.put("visibility", docs.visibility(docId));
        return ResponseEntity.ok(payload);
    }

    /**
     * 清洗用户名：去空白、去空串、去重，保持请求顺序。
     *
     * @param body 请求体，可为 null
     * @return 非空用户名列表
     */
    private List<String> normalize(AclRequest body) {
        if (body == null || body.usernames() == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String name : body.usernames()) {
            if (name == null) {
                continue;
            }
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return new ArrayList<>(out);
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
