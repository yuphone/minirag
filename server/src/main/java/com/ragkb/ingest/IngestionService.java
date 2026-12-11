package com.ragkb.ingest;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.ragkb.auth.AuditService;

/**
 * 上传与删除。
 *
 * 上传语义（与规格一致）：
 * - 仅内部角色可上传；
 * - 流式落盘 + SHA-256 去重；
 * - 只写 `pending` 入队，**不在请求内等嵌入**；
 * - 返回"已收下/未收下 + 原因"。
 */
@RestController
@RequestMapping("/api/v1/documents")
public class IngestionService {

    /** 文档与队列所在库。 */
    private final JdbcTemplate jdbc;
    /** 落盘与哈希。 */
    private final StorageService storage;
    /** 审计。 */
    private final AuditService audit;
    /** 单文件体积上限（字节）；测试用较小值便于构造超限。 */
    private final long maxBytes;

    public IngestionService(JdbcTemplate jdbc, StorageService storage, AuditService audit,
                            @Value("${ragkb.upload.max-bytes:20971520}") long maxBytes) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.audit = audit;
        this.maxBytes = maxBytes;
    }

    /**
     * 上传一份 txt/md。
     *
     * @return 201 已收下（附 docId 与 pending）；200 命中重复（附已有 docId）；400/413 未收下
     */
    @PostMapping
    public ResponseEntity<Object> upload(@RequestParam("file") MultipartFile file,
                                         @RequestParam(value = "visibility", required = false) String visibility,
                                         HttpServletRequest req) throws IOException {
        String role = (String) req.getAttribute("role");
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(role) && !"internal".equals(role)) {
            audit.append(actor, "upload", file.getOriginalFilename(), "denied-role");
            return ResponseEntity.status(403).body(Map.of("accepted", false, "reason", "无上传权限"));
        }
        if (file == null || file.isEmpty()) {
            audit.append(actor, "upload", "-", "rejected-empty");
            return ResponseEntity.badRequest().body(Map.of("accepted", false, "reason", "内容为空"));
        }
        if (file.getSize() > maxBytes) {
            audit.append(actor, "upload", file.getOriginalFilename(), "rejected-too-large");
            return ResponseEntity.status(413).body(Map.of("accepted", false, "reason", "超出体积上限"));
        }
        String name = file.getOriginalFilename() == null ? "upload" : file.getOriginalFilename();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.')).toLowerCase() : "";
        if (!ext.equals(".txt") && !ext.equals(".md")) {
            audit.append(actor, "upload", name, "rejected-format");
            return ResponseEntity.badRequest().body(Map.of("accepted", false, "reason", "暂只支持 txt/md"));
        }
        String docId = UUID.randomUUID().toString();
        String vis = "external".equals(visibility) ? "external" : "internal";
        StorageService.Saved saved = storage.save(file, docId, ext);
        // 去重键 = content_hash + visibility：同内容不同可见性必须各存一份
        List<Map<String, Object>> dup = jdbc.queryForList(
                "SELECT doc_id FROM ragkb.doc WHERE content_hash = ? AND visibility = ?", saved.sha256(), vis);
        if (!dup.isEmpty()) {
            storage.delete(saved.path().toString());
            String existing = (String) dup.get(0).get("doc_id");
            audit.append(actor, "upload", name, "duplicate -> " + existing);
            return ResponseEntity.ok(Map.of("accepted", true, "docId", existing, "duplicate", true));
        }
        jdbc.update("""
                INSERT INTO ragkb.doc(doc_id,title,visibility,published,content_hash,status,
                                      size_bytes,original_name,storage_path,created_at)
                VALUES (?,?,?,FALSE,?,'pending',?,?,?,now())""",
                docId, name, vis,
                saved.sha256(), file.getSize(), name, saved.path().toString());
        // 上传者默认可读自己上传的资料；发布仍由 admin 决定
        Long uid = (Long) req.getAttribute("uid");
        jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?) ON CONFLICT DO NOTHING", docId, uid);
        audit.append(actor, "upload", name, "ok docId=" + docId);
        return ResponseEntity.status(201).body(Map.of("accepted", true, "docId", docId, "status", "pending"));
    }

    /** 删除：级联清理块与授权（外键 CASCADE），再删文件；仅 admin。 */
    @DeleteMapping("/{docId}")
    public ResponseEntity<Object> delete(@PathVariable String docId, HttpServletRequest req) {
        String role = (String) req.getAttribute("role");
        String actor = (String) req.getAttribute("username");
        if (!"admin".equals(role)) {
            audit.append(actor, "delete", docId, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden", "message", "无删除权限"));
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT storage_path FROM ragkb.doc WHERE doc_id = ?", docId);
        if (rows.isEmpty()) {
            audit.append(actor, "delete", docId, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        Object path = rows.get(0).get("storage_path");
        int n = jdbc.update("DELETE FROM ragkb.doc WHERE doc_id = ?", docId);
        storage.delete(path == null ? null : path.toString());
        audit.append(actor, "delete", docId, n > 0 ? "ok" : "not-found");
        return ResponseEntity.noContent().build();
    }
}
