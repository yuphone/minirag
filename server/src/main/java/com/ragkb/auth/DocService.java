package com.ragkb.auth;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 资料可见性、发布状态与按人授权。
 *
 * 过滤规则（关键，曾写反过一次）：
 * - 内部角色：ACL 内全部可见，**不看 published**（发布只管对外）；
 * - 客户角色：必须 ACL + visibility='external' + published=true 三者同时满足；
 * - ACL 默认拒绝：doc_acl 没有行就看不到。
 *
 * 授权会改 doc_acl；给客户角色授权时同步把 visibility 提升为 external（避免"授权了仍看不到"），
 * 但不会自动改回：管理员可显式切回 internal，此时客户即使有 ACL 也看不到（纯内部资料隔离）。
 */
@Service
public class DocService {

    /** 资料表、ACL 表与账号表所在库句柄。 */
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

    /**
     * 切换资料可见范围：external 允许客户在满足发布+ACL 时可见；internal 仅内部角色可见。
     *
     * <p>内部角色（admin/internal）的可见性由 ACL 决定，与本字段无关；
     * 因此把资料设为 external 不会"泄露"给客户，客户仍需 published=true 且有 ACL。</p>
     *
     * @param docId      资料 id，必须存在
     * @param visibility 目标可见范围，只允许 internal/external
     * @return 受影响行数，0 表示资料不存在或取值非法
     */
    public int setVisibility(String docId, String visibility) {
        if (!"internal".equals(visibility) && !"external".equals(visibility)) {
            return 0;
        }
        return jdbc.update("UPDATE ragkb.doc SET visibility = ?, updated_at = now() WHERE doc_id = ?",
                visibility, docId);
    }

    /**
     * 读取资料当前可见范围。
     *
     * @param docId 资料 id
     * @return internal 或 external；资料不存在时返回空
     */
    public String visibility(String docId) {
        return jdbc.queryForObject("SELECT visibility FROM ragkb.doc WHERE doc_id = ?",
                String.class, docId);
    }

    /**
     * 文档是否存在。
     *
     * 授权前先判断，避免对不存在的 docId 写入 doc_acl 时抛外键异常（500）。
     *
     * @param docId 资料 id
     * @return true 表示存在
     */
    public boolean exists(String docId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM ragkb.doc WHERE doc_id = ?",
                Integer.class, docId);
        return n != null && n > 0;
    }

    /**
     * 当前授权名单。
     *
     * @param docId 资料 id
     * @return 每行含账号 id、username、role，按 username 排序
     */
    public List<Map<String, Object>> acl(String docId) {
        return jdbc.queryForList("""
                SELECT u.id, u.username, u.role
                FROM ragkb.doc_acl a
                JOIN ragkb.app_user u ON u.id = a.user_id
                WHERE a.doc_id = ?
                ORDER BY u.username
                """, docId);
    }

    /**
     * 批量授权：只处理存在的用户名；已授权的进 skipped，未知的进 unknown。
     *
     * @param docId     资料 id
     * @param usernames 去重后的用户名
     * @return 变更结果，调用方据此回显与写审计
     */
    public AclChange grant(String docId, List<String> usernames) {
        Map<String, Long> ids = idsByUsername(usernames);
        Set<Long> existing = new HashSet<>(jdbc.queryForList(
                "SELECT user_id FROM ragkb.doc_acl WHERE doc_id = ?", Long.class, docId));
        List<String> changed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String username : usernames) {
            Long userId = ids.get(username);
            if (userId == null) {
                unknown.add(username);
            } else if (existing.contains(userId)) {
                skipped.add(username);
            } else {
                jdbc.update("INSERT INTO ragkb.doc_acl(doc_id,user_id) VALUES (?,?) "
                        + "ON CONFLICT (doc_id,user_id) DO NOTHING", docId, userId);
                changed.add(username);
            }
        }
        // 给客户角色授权时自动提升为 external：否则客户即使有 ACL 也看不到（visibility 门未开）。
        // 只升不降：管理员可显式切回 internal 实现"纯内部资料隔离"。
        if (!changed.isEmpty() && hasCustomer(changed)) {
            jdbc.update("UPDATE ragkb.doc SET visibility = 'external', updated_at = now() WHERE doc_id = ?",
                    docId);
        }
        return new AclChange(changed, skipped, unknown);
    }

    /**
     * 判断本次授权的用户名中是否含 customer 角色（一次查询，避免逐个查库）。
     *
     * @param usernames 本次实际新增授权的用户名
     * @return 至少一个属于 customer 角色时返回 true
     */
    private boolean hasCustomer(List<String> usernames) {
        if (usernames.isEmpty()) {
            return false;
        }
        String placeholders = String.join(",", Collections.nCopies(usernames.size(), "?"));
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.app_user WHERE role = 'customer' AND username IN ("
                        + placeholders + ")", Integer.class, usernames.toArray());
        return n != null && n > 0;
    }

    /**
     * 批量取消授权：只删存在的用户名；本来就没有授权的进 skipped。
     *
     * @param docId     资料 id
     * @param usernames 去重后的用户名
     * @return 变更结果
     */
    public AclChange revoke(String docId, List<String> usernames) {
        Map<String, Long> ids = idsByUsername(usernames);
        List<String> changed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String username : usernames) {
            Long userId = ids.get(username);
            if (userId == null) {
                unknown.add(username);
                continue;
            }
            int n = jdbc.update("DELETE FROM ragkb.doc_acl WHERE doc_id = ? AND user_id = ?",
                    docId, userId);
            if (n > 0) {
                changed.add(username);
            } else {
                skipped.add(username);
            }
        }
        return new AclChange(changed, skipped, unknown);
    }

    /**
     * 一次查出用户名到账号 id 的映射，避免逐个查库。
     *
     * @param usernames 非空用户名列表
     * @return 只有存在的用户名；不存在的不在 map 中
     */
    private Map<String, Long> idsByUsername(List<String> usernames) {
        if (usernames.isEmpty()) {
            return Collections.emptyMap();
        }
        String placeholders = String.join(",", Collections.nCopies(usernames.size(), "?"));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, username FROM ragkb.app_user WHERE username IN (" + placeholders + ")",
                usernames.toArray());
        Map<String, Long> out = new HashMap<>();
        for (Map<String, Object> row : rows) {
            out.put((String) row.get("username"), ((Number) row.get("id")).longValue());
        }
        return out;
    }

    /**
     * 授权变更结果。
     *
     * @param changed 本次实际新增/删除的用户名
     * @param skipped 已存在（授权）或本来没有（取消）的用户名
     * @param unknown 账号表中不存在的用户名
     */
    public record AclChange(List<String> changed, List<String> skipped, List<String> unknown) {}
}
