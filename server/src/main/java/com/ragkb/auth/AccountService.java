package com.ragkb.auth;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账号生命周期：开通、停用、启用、删除。
 *
 * 约束：
 * - 口令只以 BCrypt 存储，接口不回显任何口令；
 * - 角色只允许 admin/internal/customer 三种；
 * - 停用立即删除该账号全部会话，旧 cookie 下一个请求就 401；
 * - 删除走物理删除，doc_acl 与 sess 由外键 CASCADE 清理；
 * - 这里不做"最后一个管理员"保护，由控制器拒绝操作自己，避免管理员把自己锁死。
 */
@Service
public class AccountService {

    /** 允许创建的角色；与数据库 CHECK 约束保持一致。 */
    private static final Set<String> ROLES = Set.of("admin", "internal", "customer");
    /** 用户名规则：3–64 位字母数字与 ._-；避免空格、中文与路径字符。 */
    private static final String USERNAME_PATTERN = "^[A-Za-z0-9._-]{3,64}$";
    /** 口令最短长度；内部工作台不面向公网，但太短仍不可接受。 */
    private static final int MIN_PASSWORD = 10;

    private final JdbcTemplate jdbc;
    private final SessionService sessions;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AccountService(JdbcTemplate jdbc, SessionService sessions) {
        this.jdbc = jdbc;
        this.sessions = sessions;
    }

    /**
     * 开通账号。
     *
     * @return 新账号 id
     * @throws IllegalArgumentException 参数不合法（用户名、角色、口令长度）
     * @throws DuplicateKeyException    用户名已存在
     */
    public long create(String username, String password, String role) {
        if (username == null || !username.matches(USERNAME_PATTERN)) {
            throw new IllegalArgumentException("用户名需为 3–64 位字母、数字、点、下划线或短横线");
        }
        if (role == null || !ROLES.contains(role)) {
            throw new IllegalArgumentException("角色必须是 admin/internal/customer");
        }
        if (password == null || password.length() < MIN_PASSWORD) {
            throw new IllegalArgumentException("口令至少 " + MIN_PASSWORD + " 位");
        }
        if (find(username) != null) {
            throw new DuplicateKeyException("username exists");
        }
        return jdbc.queryForObject("""
                INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)
                RETURNING id""", Long.class, username, encoder.encode(password), role);
    }

    /**
     * 停用或启用账号。
     *
     * 停用时同时删除全部会话，保证"停用即时失效"；启用不清锁定计数，
     * 避免把一次攻击后的锁定状态顺带解除（解锁有单独接口）。
     *
     * @return true 账号存在；false 不存在
     */
    @Transactional
    public boolean setEnabled(String username, boolean enabled) {
        Map<String, Object> row = find(username);
        if (row == null) {
            return false;
        }
        long id = ((Number) row.get("id")).longValue();
        jdbc.update("UPDATE ragkb.app_user SET disabled_at = ? WHERE id = ?",
                enabled ? null : java.sql.Timestamp.from(java.time.Instant.now()), id);
        if (!enabled) {
            sessions.deleteByUser(id);
        }
        return true;
    }

    /**
     * 删除账号；会话与 ACL 由外键级联清理。
     *
     * @return true 删除成功；false 账号不存在
     */
    @Transactional
    public boolean delete(String username) {
        Map<String, Object> row = find(username);
        if (row == null) {
            return false;
        }
        long id = ((Number) row.get("id")).longValue();
        jdbc.update("DELETE FROM ragkb.doc_acl WHERE user_id = ?", id);
        jdbc.update("DELETE FROM ragkb.sess WHERE user_id = ?", id);
        jdbc.update("DELETE FROM ragkb.app_user WHERE id = ?", id);
        return true;
    }

    /** 按用户名取账号行；不存在返回 null。 */
    public Map<String, Object> find(String username) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, username, role, failed_count, locked_until, disabled_at, created_at
                FROM ragkb.app_user WHERE username = ?""", username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 列出全部账号（不含口令哈希）；仅管理员接口使用。 */
    public List<Map<String, Object>> list() {
        return jdbc.queryForList("""
                SELECT id, username, role, failed_count, locked_until, disabled_at, created_at
                FROM ragkb.app_user ORDER BY id""");
    }
}
