package com.ragkb.auth;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 首个管理员引导。
 *
 * 仓库与文档都不写任何默认口令。启动时若库中没有任何 admin：
 * - 优先用环境变量 RAGKB_INITIAL_ADMIN_PASSWORD 指定的口令创建；
 * - 未提供则生成 24 字节随机口令，并在日志里打印一次（只此一次）。
 * 两种情况都必须首次登录改密（must_change_pw = true）。
 *
 * 账号已存在时不做任何修改，避免覆盖运维自己改过的口令。
 */
@Component
@Order(10)
public class InitialAdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(InitialAdminBootstrap.class);

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final String username;
    private final String password;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final SecureRandom random = new SecureRandom();

    public InitialAdminBootstrap(JdbcTemplate jdbc,
                                 @Value("${ragkb.bootstrap.enabled:true}") boolean enabled,
                                 @Value("${ragkb.bootstrap.username:ops_admin}") String username,
                                 @Value("${ragkb.bootstrap.password:}") String password) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        if (hasAdmin()) {
            return;
        }
        String generated = createInitialAdmin();
        if (generated != null) {
            if (password == null || password.isBlank()) {
                log.warn("已创建首个管理员 [{}]，一次性口令：{}（首次登录必须改密）", username, generated);
            } else {
                log.warn("已创建首个管理员 [{}]，口令来自 RAGKB_INITIAL_ADMIN_PASSWORD（首次登录必须改密）", username);
            }
        }
    }

    /**
     * 创建初始管理员；返回最终使用的口令，便于测试与一次性日志。
     *
     * @return 口令；已有 admin 时返回 null
     */
    @Transactional
    public String createInitialAdmin() {
        if (hasAdmin()) {
            return null;
        }
        String pwd = password == null || password.isBlank() ? randomPassword() : password;
        if (pwd.length() < 10) {
            throw new IllegalStateException("RAGKB_INITIAL_ADMIN_PASSWORD 至少 10 位");
        }
        jdbc.update("""
                INSERT INTO ragkb.app_user(username,pw_hash,role,must_change_pw)
                VALUES (?,?, 'admin', TRUE)""", username, encoder.encode(pwd));
        return pwd;
    }

    /** 库中是否已有管理员。 */
    private boolean hasAdmin() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.app_user WHERE role = 'admin'", Integer.class);
        return count != null && count > 0;
    }

    /** 24 字节随机口令，base64url 后 32 字符。 */
    private String randomPassword() {
        byte[] raw = new byte[24];
        random.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /** 仅测试用：列出当前管理员用户名。 */
    List<String> adminUsernames() {
        return jdbc.queryForList("SELECT username FROM ragkb.app_user WHERE role='admin'", String.class);
    }
}
