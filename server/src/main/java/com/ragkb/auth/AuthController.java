package com.ragkb.auth;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录 / 登出。
 *
 * Cookie 约定：
 * - SID：HttpOnly、Path=/、SameSite=Lax，生产加 Secure；
 * - XSRF-TOKEN：可被 JS 读取（双提交模式），写操作时回填到 X-XSRF-TOKEN 头。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    /** 负责凭据校验与失败计数。 */
    private final AuthService auth;
    /** 负责会话创建/删除。 */
    private final SessionService sessions;
    /** 审计：登录成功、失败、被限流都要留痕。 */
    private final AuditService audit;
    /** 按 IP 的登录尝试限流；防止慢速撞库。 */
    private final LoginRateLimiter limiter;
    /** 生产置 true：Cookie 加 Secure；本地测试为 false 以便 http 调试。 */
    private final boolean secureCookie;

    public AuthController(AuthService auth, SessionService sessions, AuditService audit,
                          LoginRateLimiter limiter,
                          @Value("${ragkb.cookie.secure:false}") boolean secureCookie) {
        this.auth = auth;
        this.sessions = sessions;
        this.audit = audit;
        this.limiter = limiter;
        this.secureCookie = secureCookie;
    }

    /** 登录请求体；record 只承载字段。 */
    public record LoginRequest(String username, String password) {}

    /**
     * 登录：成功写 SID 与 XSRF-TOKEN 两个 cookie，并返回 role（token 同时放 body 便于脚本调用）。
     *
     * 安全口径：
     * - 同一 IP 超过窗口上限直接 429，不再校验口令；
     * - 失败、锁定、停用一律 401 且文案一致，不暴露账号是否存在；
     * - 成功前先删掉请求带来的旧 SID，防 session fixation。
     */
    @PostMapping("/login")
    public ResponseEntity<Object> login(@RequestBody LoginRequest req, HttpServletRequest request,
                                        HttpServletResponse res) {
        if (req == null || req.username() == null || req.password() == null) {
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request", "message", "用户名或密码为空"));
        }
        String ip = request.getRemoteAddr();
        if (!limiter.tryAcquire(ip)) {
            audit.append(req.username(), "login", ip, "rate-limited");
            return ResponseEntity.status(429)
                    .body(Map.of("code", "rate_limited", "message", "尝试过于频繁，请稍后再试"));
        }
        AuthService.Authed user = auth.authenticate(req.username(), req.password());
        if (user == null) {
            audit.append(req.username(), "login", "-", "denied");
            return ResponseEntity.status(401).body(Map.of("code", "auth_failed", "message", "用户名或密码错误"));
        }
        // 防 fixation：旧会话一律作废，即使它属于同一账号
        sessions.delete(cookieValue(request, "SID"));
        SessionService.Created created = sessions.create(user.id());
        audit.append(user.username(), "login", "-", "ok");
        res.addHeader("Set-Cookie", "SID=" + created.token() + "; Path=/; HttpOnly; SameSite=Lax"
                + (secureCookie ? "; Secure" : ""));
        res.addHeader("Set-Cookie", "XSRF-TOKEN=" + created.csrf() + "; Path=/; SameSite=Lax"
                + (secureCookie ? "; Secure" : ""));
        return ResponseEntity.ok(Map.of("token", created.token(), "role", user.role(),
                "mustChangePassword", user.mustChangePassword()));
    }

    /**
     * 登出：删除会话行并让两个 cookie 过期；旧 cookie 立即不可用。
     *
     * @param sid 可缺失（重复登出按成功处理），避免前端重复点击报错
     */
    @PostMapping("/logout")
    public ResponseEntity<Object> logout(@CookieValue(name = "SID", required = false) String sid,
                                         HttpServletResponse res) {
        if (sid != null) {
            sessions.delete(sid);
        }
        res.addHeader("Set-Cookie", "SID=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
        res.addHeader("Set-Cookie", "XSRF-TOKEN=; Path=/; Max-Age=0; SameSite=Lax");
        return ResponseEntity.noContent().build();
    }

    /** 从请求 cookie 取指定值；没有返回 null。 */
    private String cookieValue(HttpServletRequest req, String name) {
        if (req.getCookies() == null) {
            return null;
        }
        for (jakarta.servlet.http.Cookie c : req.getCookies()) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }
}
