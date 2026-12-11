package com.example.spike;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * D1 骨架入口：只验证 JDK 18 上 Spring Boot 3.3.5 能否编译、启动、响应。
 * 不含任何业务逻辑，也不连数据库。
 */
@SpringBootApplication
public class SpikeApplication {

    /** 标准启动入口；参数原样交给 Spring，不做自定义解析。 */
    public static void main(String[] args) {
        SpringApplication.run(SpikeApplication.class, args);
    }
}
