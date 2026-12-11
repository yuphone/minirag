package com.ragkb.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 自定义会话（不引入 Spring Session，避免两套会话模型并存）。
 *
 * 安全约定：
 * - SID 用 256 位随机值，库里只存 SHA-256，读库拿不到可直接使用的 token；
 * - 登录成功先删掉请求带来的旧 SID（防 session fixation），再签新会话；
 * - 停用/删除账号时按 user_id 清空会话，旧 cookie 立刻不可用；
 * - 过期行由定时任务清理，避免 sess 表无限增长。
 *
 * 两条超时同时生效：
 * - 空闲超时：last_seen 超过 idle 即失效（每次访问滑动更新）；
 * - 绝对超时：created_at 超过 absolute 即失效，**不因活跃而延长**。
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /** 数据库句柄；会话存 ragkb.sess。 */
    private final JdbcTemplate jdbc;
    /** 空闲超时，默认 30 分钟（可被 ragkb.session.idle 覆盖，测试用短值）。 */
    private final Duration idle;
    /** 绝对上限，默认 12 小时，不随活跃延长。 */
    private final Duration absolute;
    /** 是否启用过期清理；测试可关闭，避免定时任务干扰断言。 */
    private final boolean cleanupEnabled;
    /** token 随机源；256 位足够抵抗枚举。 */
    private final SecureRandom random = new SecureRandom();

    public SessionService(JdbcTemplate jdbc,
                          @Value("${ragkb.session.idle:PT30M}") Duration idle,
                          @Value("${ragkb.session.absolute:PT12H}") Duration absolute,
                          @Value("${ragkb.session.cleanup-enabled:true}") boolean cleanupEnabled) {
        this.jdbc = jdbc;
        this.idle = idle;
        this.absolute = absolute;
        this.cleanupEnabled = cleanupEnabled;
    }

    /**
     * 登录成功后创建会话。
     *
     * @return 会话 token（写入 SID cookie，库里只存其哈希）与 CSRF token
     */
    public Created create(long userId) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String csrf = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ragkb.sess(token_hash,user_id,csrf) VALUES (?,?,?)",
                sha256(token), userId, csrf);
        return new Created(token, csrf);
    }

    /**
     * 解析并校验会话；超时、账号停用或不存在返回 null。
     *
     * 校验顺序：存在性 -> 是否停用 -> 绝对超时 -> 空闲超时 -> 刷新 last_seen。
     */
    public Current resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.csrf, s.created_at, s.last_seen, u.id, u.username, u.role, u.disabled_at, u.must_change_pw
                FROM ragkb.sess s JOIN ragkb.app_user u ON u.id = s.user_id
                WHERE s.token_hash = ?""", sha256(token));
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        if (r.get("disabled_at") != null) {
            // 兜底：停用操作已删会话；若仍有残留（并发写入等），这里再拒绝一次
            delete(token);
            return null;
        }
        Instant created = ((java.sql.Timestamp) r.get("created_at")).toInstant();
        Instant seen = ((java.sql.Timestamp) r.get("last_seen")).toInstant();
        Instant now = Instant.now();
        if (now.isAfter(created.plus(absolute)) || now.isAfter(seen.plus(idle))) {
            delete(token);
            return null;
        }
        jdbc.update("UPDATE ragkb.sess SET last_seen = now() WHERE token_hash = ?", sha256(token));
        return new Current((Long) r.get("id"), (String) r.get("username"),
                (String) r.get("role"), (String) r.get("csrf"),
                Boolean.TRUE.equals(r.get("must_change_pw")));
    }

    /** 删除会话（登出或超时）；不存在也视为成功，保持幂等。 */
    public void delete(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        jdbc.update("DELETE FROM ragkb.sess WHERE token_hash = ?", sha256(token));
    }

    /** 停用/删除账号时清空该用户全部会话，保证"立即失效"。 */
    public int deleteByUser(long userId) {
        return jdbc.update("DELETE FROM ragkb.sess WHERE user_id = ?", userId);
    }

    /**
     * 清理过期会话行；返回删除条数。
     *
     * 默认每 10 分钟跑一次，可用 ragkb.session.cleanup-enabled 关闭。
     */
    @Scheduled(fixedDelayString = "${ragkb.session.cleanup-ms:600000}")
    public int purgeExpired() {
        if (!cleanupEnabled) {
            return 0;
        }
        int removed = jdbc.update("""
                DELETE FROM ragkb.sess
                WHERE created_at < now() - make_interval(secs => ?)
                   OR last_seen < now() - make_interval(secs => ?)""",
                (double) absolute.getSeconds(), (double) idle.getSeconds());
        if (removed > 0) {
            log.info("purged {} expired sessions", removed);
        }
        return removed;
    }

    /** token 的 SHA-256 十六进制；只用于入库与查询，不写日志。 */
    public static String sha256(String token) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 登录新建会话的返回值。 */
    public record Created(String token, String csrf) {}

    /** 当前会话对应的用户信息。 */
    public record Current(long userId, String username, String role, String csrf,
                          boolean mustChangePassword) {}
}
