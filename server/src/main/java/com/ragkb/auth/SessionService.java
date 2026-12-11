package com.ragkb.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 自定义会话（不引入 Spring Session，避免两套会话模型并存）。
 *
 * 两条超时同时生效：
 * - 空闲超时：last_seen 超过 idle 即失效（每次访问滑动更新）；
 * - 绝对超时：created_at 超过 absolute 即失效，**不因活跃而延长**。
 *
 * 失效一律删除会话行，保证"登出/超时后旧 cookie 立刻不可用"。
 */
@Service
public class SessionService {

    /** 数据库句柄；会话存 ragkb.sess。 */
    private final JdbcTemplate jdbc;
    /** 空闲超时，默认 30 分钟（可被 ragkb.session.idle 覆盖，测试用短值）。 */
    private final Duration idle;
    /** 绝对上限，默认 12 小时，不随活跃延长。 */
    private final Duration absolute;

    public SessionService(JdbcTemplate jdbc,
                          @Value("${ragkb.session.idle:PT30M}") Duration idle,
                          @Value("${ragkb.session.absolute:PT12H}") Duration absolute) {
        this.jdbc = jdbc;
        this.idle = idle;
        this.absolute = absolute;
    }

    /**
     * 登录成功后创建会话。
     *
     * @return 会话 token（同时写入 SID cookie）与 CSRF token（写入 XSRF-TOKEN cookie）
     */
    public Created create(long userId) {
        String token = UUID.randomUUID().toString();
        String csrf = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ragkb.sess(token,user_id,csrf) VALUES (?,?,?)", token, userId, csrf);
        return new Created(token, csrf);
    }

    /**
     * 解析并校验会话；超时或不存在返回 null。
     *
     * 校验顺序：存在性 -> 绝对超时 -> 空闲超时 -> 刷新 last_seen。
     */
    public Current resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.token, s.csrf, s.created_at, s.last_seen, u.id, u.username, u.role
                FROM ragkb.sess s JOIN ragkb.app_user u ON u.id = s.user_id
                WHERE s.token = ?""", token);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Instant created = ((java.sql.Timestamp) r.get("created_at")).toInstant();
        Instant seen = ((java.sql.Timestamp) r.get("last_seen")).toInstant();
        Instant now = Instant.now();
        if (now.isAfter(created.plus(absolute)) || now.isAfter(seen.plus(idle))) {
            delete(token);
            return null;
        }
        jdbc.update("UPDATE ragkb.sess SET last_seen = now() WHERE token = ?", token);
        return new Current((Long) r.get("id"), (String) r.get("username"),
                (String) r.get("role"), (String) r.get("csrf"));
    }

    /** 删除会话（登出或超时）；不存在也视为成功，保持幂等。 */
    public void delete(String token) {
        jdbc.update("DELETE FROM ragkb.sess WHERE token = ?", token);
    }

    /** 登录新建会话的返回值。 */
    public record Created(String token, String csrf) {}

    /** 当前会话对应的用户信息。 */
    public record Current(long userId, String username, String role, String csrf) {}
}
