package com.ragkb.auth;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 修改自己的口令。
 *
 * 首次登录（must_change_pw=true）时，拦截器只放行本接口与登出；
 * 改密成功后清标记，并轮换该账号全部会话（其他设备上的旧 cookie 一并失效）。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class PasswordController {

    private final AuthService auth;
    private final SessionService sessions;
    private final AuditService audit;
    private final boolean secureCookie;

    public PasswordController(AuthService auth, SessionService sessions, AuditService audit,
                              @Value("${ragkb.cookie.secure:false}") boolean secureCookie) {
        this.auth = auth;
        this.sessions = sessions;
        this.audit = audit;
        this.secureCookie = secureCookie;
    }

    /** 改密请求体。 */
    public record ChangeRequest(String currentPassword, String newPassword) {}

    /** 修改口令；成功返回新的会话 cookie 与 role。 */
    @PostMapping("/password")
    public ResponseEntity<Object> change(@RequestBody ChangeRequest body, HttpServletRequest req,
                                         HttpServletResponse res) {
        if (body == null || body.currentPassword() == null || body.newPassword() == null) {
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request"));
        }
        long uid = (Long) req.getAttribute("uid");
        String actor = String.valueOf(req.getAttribute("username"));
        AuthService.PasswordChange result = auth.changePassword(uid, body.currentPassword(), body.newPassword());
        switch (result) {
            case DISABLED -> {
                audit.append(actor, "password.change", "-", "denied-disabled");
                return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
            }
            case BAD_CURRENT -> {
                audit.append(actor, "password.change", "-", "denied-current");
                return ResponseEntity.status(401).body(Map.of("code", "bad_credentials", "message", "当前口令不正确"));
            }
            case WEAK -> {
                audit.append(actor, "password.change", "-", "rejected-weak");
                return ResponseEntity.badRequest()
                        .body(Map.of("code", "weak_password", "message", "新口令至少 10 位且不能与当前口令相同"));
            }
            case OK -> { /* 继续轮换会话 */ }
        }
        // 改密后所有旧会话失效，再给当前浏览器签一个新会话
        sessions.deleteByUser(uid);
        SessionService.Created created = sessions.create(uid);
        audit.append(actor, "password.change", "-", "ok");
        res.addHeader("Set-Cookie", "SID=" + created.token() + "; Path=/; HttpOnly; SameSite=Lax"
                + (secureCookie ? "; Secure" : ""));
        res.addHeader("Set-Cookie", "XSRF-TOKEN=" + created.csrf() + "; Path=/; SameSite=Lax"
                + (secureCookie ? "; Secure" : ""));
        return ResponseEntity.ok(Map.of("token", created.token(), "mustChangePassword", false));
    }
}
