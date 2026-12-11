package com.ragkb.auth;

import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 资料可见性与发布状态。
 *
 * 过滤规则（关键，曾写反过一次）：
 * - 内部角色：ACL 内全部可见，**不看 published**（发布只管对外）；
 * - 客户角色：必须 ACL + visibility='external' + published=true 三者同时满足；
 * - ACL 默认拒绝：doc_acl 没有行就看不到。
 */
@Service
public class DocService {

    /** 资料表与 ACL 表所在库句柄。 */
    private final JdbcTemplate jdbc;

    public DocService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 当前账号可见的资料列表；客户不会看到内部资料，也不会得到"存在但无权"的提示。 */
    public List<Map<String, Object>> listVisible(long userId, String role) {
        String sql = """
                SELECT d.doc_id, d.title, d.visibility, d.published, d.status, d.updated_at
                FROM ragkb.doc d
                JOIN ragkb.doc_acl a ON a.doc_id = d.doc_id AND a.user_id = ?
                WHERE (? IN ('admin','internal')) OR (d.visibility = 'external' AND d.published = TRUE)
                ORDER BY d.doc_id
                """;
        return jdbc.queryForList(sql, userId, role);
    }

    /**
     * 发布/下线。当前仅 admin；名单细化（2–3 人 + MFA）属于 auth-hardening。
     *
     * @return 受影响行数，0 表示文档不存在
     */
    public int setPublished(String docId, boolean published) {
        return jdbc.update("UPDATE ragkb.doc SET published = ?, updated_at = now() WHERE doc_id = ?",
                published, docId);
    }
}
