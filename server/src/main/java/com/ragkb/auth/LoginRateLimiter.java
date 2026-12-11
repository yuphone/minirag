package com.ragkb.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 登录接口的按 IP 限流（滑动窗口）。
 *
 * 口径：同一 IP 在 window 内最多 max 次登录尝试，超过直接 429，不再校验口令。
 * 为什么放在应用层：网关限流属于部署项，尚未落地；先保证单实例也不会被慢速撞库打穿。
 *
 * 限制（已知）：
 * - 计数在内存里，多实例部署时每个实例各算一份，需要网关/Redis 才能全局一致；
 * - 只取 req.getRemoteAddr()，部署在反向代理后必须由代理传递真实 IP 或改用网关限流，
 *   否则所有请求会被算成同一个 IP。
 */
@Component
public class LoginRateLimiter {

    /** 窗口内允许的最大尝试次数。 */
    private final int max;
    /** 窗口长度。 */
    private final Duration window;
    /** IP -> 该 IP 最近的尝试时间戳；ConcurrentHashMap 保证多线程安全。 */
    private final Map<String, Deque<Instant>> hits = new ConcurrentHashMap<>();

    public LoginRateLimiter(@Value("${ragkb.login.rate-limit.max:20}") int max,
                            @Value("${ragkb.login.rate-limit.window:PT5M}") Duration window) {
        this.max = max;
        this.window = window;
    }

    /**
     * 判断该 IP 是否还允许一次登录尝试，并把本次计入。
     *
     * @param ip 客户端 IP；为空时统一按 unknown 处理，避免绕过
     * @return true 允许；false 已超过窗口上限
     */
    public boolean tryAcquire(String ip) {
        String key = ip == null || ip.isBlank() ? "unknown" : ip;
        Instant now = Instant.now();
        Instant floor = now.minus(window);
        Deque<Instant> q = hits.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst().isBefore(floor)) {
                q.pollFirst();
            }
            if (q.size() >= max) {
                return false;
            }
            q.addLast(now);
            return true;
        }
    }

    /** 清空全部计数；仅测试与运维排障使用。 */
    public void reset() {
        hits.clear();
    }
}
