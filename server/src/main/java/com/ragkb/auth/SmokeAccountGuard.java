package com.ragkb.auth;

import java.util.Arrays;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动自检：生产库里不允许存在冒烟/演示账号。
 *
 * 背景：浏览器冒烟会临时创建 admin_smoke / internal_smoke / customer_smoke，
 * 这些账号口令是公开的，一旦随环境复制到生产就是后门。
 * 因此启动时检查，命中即拒绝启动；测试 profile 显式关闭。
 */
@Component
public class SmokeAccountGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SmokeAccountGuard.class);

    private final JdbcTemplate jdbc;
    /** 是否启用检查；测试 profile 置 false。 */
    private final boolean enabled;
    /** 需要拦截的用户名清单（逗号分隔）。 */
    private final List<String> usernames;
    /** 已知默认/演示口令；命中即拒绝启动（BCrypt 只能逐个比对）。 */
    private static final List<String> KNOWN_DEFAULT_PASSWORDS = List.of(
            "OpsAdmin#2026", "Smoke2026!ragkb", "Passw0rd!", "admin123",
            "changeme", "password", "12345678", "qwerty123");

    private final org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder encoder =
            new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();

    public SmokeAccountGuard(JdbcTemplate jdbc,
                             @Value("${ragkb.smoke-guard.enabled:true}") boolean enabled,
                             @Value("${ragkb.smoke-guard.usernames:admin_smoke,internal_smoke,customer_smoke}")
                             String usernames) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.usernames = Arrays.stream(usernames.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        if (!usernames.isEmpty()) {
            String placeholders = String.join(",", usernames.stream().map(u -> "?").toList());
            Integer found = jdbc.queryForObject(
                    "SELECT count(*) FROM ragkb.app_user WHERE username IN (" + placeholders + ")",
                    Integer.class, usernames.toArray());
            if (found != null && found > 0) {
                throw new IllegalStateException("检测到冒烟账号 " + usernames
                        + "：生产环境禁止启动，请先删除或改用测试 profile");
            }
        }
        List<String> weak = jdbc.query("SELECT username, pw_hash FROM ragkb.app_user", (rs, i) -> {
            String hash = rs.getString("pw_hash");
            for (String candidate : KNOWN_DEFAULT_PASSWORDS) {
                if (encoder.matches(candidate, hash)) {
                    return rs.getString("username");
                }
            }
            return null;
        }).stream().filter(java.util.Objects::nonNull).toList();
        if (!weak.isEmpty()) {
            throw new IllegalStateException("检测到使用已知默认口令的账号 " + weak
                    + "：请改密后再启动（首次管理员请用 RAGKB_INITIAL_ADMIN_PASSWORD 或随机口令）");
        }
        log.info("smoke account guard passed");
    }
}
