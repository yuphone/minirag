package com.ragkb.api;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 存活探针。
 *
 * 为什么只做存活：bootstrap 阶段还没有业务表与依赖，探数据库会让"库没起来"被误判为进程挂了。
 * 就绪探针等有了业务表与检索依赖再加，避免两个概念混用。
 */
@RestController
public class HealthController {

    /**
     * GET /healthz：始终 200，仅表示进程能响应请求。
     *
     * @return status 固定 UP；service 便于多实例区分；ts 为服务器时间，用于排查时钟漂移
     */
    @GetMapping("/healthz")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "ragkb-server");
        body.put("ts", Instant.now().toString());
        return body;
    }
}
