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
        if (!enabled || usernames.isEmpty()) {
            return;
        }
        String placeholders = String.join(",", usernames.stream().map(u -> "?").toList());
        Integer found = jdbc.queryForObject(
                "SELECT count(*) FROM ragkb.app_user WHERE username IN (" + placeholders + ")",
                Integer.class, usernames.toArray());
        if (found != null && found > 0) {
            throw new IllegalStateException("检测到冒烟账号 " + usernames
                    + "：生产环境禁止启动，请先删除或改用测试 profile");
        }
        log.info("smoke account guard passed");
    }
}
