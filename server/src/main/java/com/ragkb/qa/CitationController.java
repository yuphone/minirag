package com.ragkb.qa;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 引用片段读取。
 *
 * 这是最容易出 IDOR 的接口：只要能把 docId 猜出来，就可能读到别人的资料。
 * 因此过滤条件与列表/检索完全一致——ACL + 可见性 + 已发布 + 已就绪；
 * 越权一律 404（而不是 403），避免暴露"该资料存在"。
 */
@RestController
@RequestMapping("/api/v1/citations")
public class CitationController {

    /** 只读查询句柄。 */
    private final JdbcTemplate jdbc;

    public CitationController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 取某个引用的原文片段。
     *
     * @param docId 文档 id
     * @param seq   块序号
     * @return 200 片段；404 不存在或无权查看
     */
    @GetMapping("/{docId}/{seq}")
    public ResponseEntity<Object> citation(@PathVariable String docId, @PathVariable int seq,
                                           HttpServletRequest req) {
        long uid = (Long) req.getAttribute("uid");
        String role = (String) req.getAttribute("role");
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT c.doc_id, c.seq, c.content, d.title
                FROM ragkb.chunks c
                JOIN ragkb.doc d ON d.doc_id = c.doc_id
                JOIN ragkb.doc_acl a ON a.doc_id = c.doc_id AND a.user_id = ?
                WHERE c.doc_id = ? AND c.seq = ?
                  AND d.status = 'ready'
                  AND ( (? IN ('admin','internal')) OR (d.visibility = 'external' AND d.published = TRUE) )
                """, uid, docId, seq, role);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        Map<String, Object> r = rows.get(0);
        return ResponseEntity.ok(Map.of(
                "docId", r.get("doc_id"),
                "seq", r.get("seq"),
                "title", r.get("title"),
                "content", r.get("content")));
    }
}
