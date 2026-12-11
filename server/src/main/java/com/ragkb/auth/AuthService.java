package com.ragkb.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 登录与锁定。
 *
 * 安全约定：
 * - 账号不存在与口令错误返回**同一个**结果，调用方只能拿到 null，不得区分；
 * - 连续失败达到阈值后锁定一段时间，锁定期内即使口令正确也拒绝；
 * - 锁定时仍然返回同样的失败结果，避免通过状态码枚举账号。
 */
@Service
public class AuthService {

    /** 账号与会话所在库句柄。 */
    private final JdbcTemplate jdbc;
    /** 口令哈希：BCrypt（自带盐，单次校验约几十毫秒，可接受）。 */
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    /** 连续失败阈值，默认 5 次。 */
    private final int maxFailures;
    /** 锁定时长，默认 15 分钟。 */
    private final Duration lockFor;

    public AuthService(JdbcTemplate jdbc,
                       @Value("${ragkb.login.max-failures:5}") int maxFailures,
                       @Value("${ragkb.login.lock-for:PT15M}") Duration lockFor) {
        this.jdbc = jdbc;
        this.maxFailures = maxFailures;
        this.lockFor = lockFor;
    }

    /**
     * 校验凭据并更新失败计数。
     *
     * @return 成功时返回用户行；失败、锁定、停用、账号不存在一律返回 null
     */
    public Authed authenticate(String username, String password) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, username, pw_hash, role, failed_count, locked_until, disabled_at
                FROM ragkb.app_user WHERE username = ?""", username);
        if (rows.isEmpty()) {
            // 对不存在的账号也做一次哈希校验，避免响应时间差泄露账号是否存在
            encoder.matches(password, "$2a$10$CwTycUXWue0Thq9StjUM0uJ8U8Zr5o3r8G5z0dQe1s1oXQ9F0d8Zu");
            return null;
        }
        Map<String, Object> r = rows.get(0);
        if (r.get("disabled_at") != null) {
            return null;                       // 停用与口令错误同一结果，不泄露账号状态
        }
        Instant lockedUntil = r.get("locked_until") == null
                ? null : ((java.sql.Timestamp) r.get("locked_until")).toInstant();
        if (lockedUntil != null && Instant.now().isBefore(lockedUntil)) {
            return null;                       // 锁定期内不校验口令，也不泄露"已锁定"
        }
        if (!encoder.matches(password, (String) r.get("pw_hash"))) {
            int failed = ((Number) r.get("failed_count")).intValue() + 1;
            if (failed >= maxFailures) {
                jdbc.update("UPDATE ragkb.app_user SET failed_count = 0, locked_until = ? WHERE id = ?",
                        java.sql.Timestamp.from(Instant.now().plus(lockFor)), r.get("id"));
            } else {
                jdbc.update("UPDATE ragkb.app_user SET failed_count = ? WHERE id = ?", failed, r.get("id"));
            }
            return null;
        }
        jdbc.update("UPDATE ragkb.app_user SET failed_count = 0, locked_until = NULL WHERE id = ?", r.get("id"));
        return new Authed((Long) r.get("id"), (String) r.get("username"), (String) r.get("role"));
    }

    /**
     * 管理员解锁：清零失败计数并清掉锁定时间。
     *
     * @return true 账号存在且已解锁；false 账号不存在
     */
    public boolean unlock(String username) {
        return jdbc.update("UPDATE ragkb.app_user SET failed_count = 0, locked_until = NULL WHERE username = ?",
                username) > 0;
    }

    /** 登录成功后的用户快照；不含口令与计数。 */
    public record Authed(long id, String username, String role) {}
}
