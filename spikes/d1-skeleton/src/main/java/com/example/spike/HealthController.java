package com.example.spike;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查端点：返回服务状态、启动时间与运行时 JDK 版本。
 * 用途是"D1 能不能跑起来"，不是生产级健康检查（不探数据库、不探下游）。
 */
@RestController
public class HealthController {

    /**
     * GET /healthz：始终 200，仅表示进程可响应。
     * 字段说明：status 固定 UP；java 取自运行时属性，用于确认实际 JDK 版本。
     */
    @GetMapping("/healthz")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "spike-d1");
        body.put("ts", Instant.now().toString());
        body.put("java", System.getProperty("java.version"));
        return body;
    }
}
