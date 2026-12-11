package com.ragkb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 生产骨架入口：只负责启动 Spring 容器、加载外部配置与执行 Flyway 迁移。
 *
 * 设计约束：
 * - 不在此类里放任何业务装配；
 * - 配置全部来自环境变量（见 application.yml），仓库不存密钥；
 * - 数据库不可用时启动应给出清晰错误，而不是静默降级。
 */
@SpringBootApplication
@EnableScheduling
public class ServerApplication {

    /** 标准入口；参数原样交给 Spring，不自定义解析。 */
    public static void main(String[] args) {
        SpringApplication.run(ServerApplication.class, args);
    }
}
