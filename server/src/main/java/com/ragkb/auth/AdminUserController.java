package com.ragkb.auth;

import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 账号管理接口（仅管理员）。
 *
 * 口径：
 * - 开通 / 停用 / 启用 / 删除 / 解锁都要写审计；
 * - 不允许管理员停用或删除自己，避免把唯一管理员锁在门外；
 * - 停用即删会话，旧 cookie 下一个请求就 401；
 * - 客户账号的开通与撤销也走这里，用 role=customer 表达。
 */
@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUserController {

    private final AccountService accounts;
    private final AuthService auth;
    private final AuditService audit;

    public AdminUserController(AccountService accounts, AuthService auth, AuditService audit) {
        this.accounts = accounts;
        this.auth = auth;
        this.audit = audit;
    }

    /** 创建账号请求体。 */
    public record CreateRequest(String username, String password, String role) {}

    /** 启用/停用请求体。 */
    public record StatusRequest(Boolean enabled) {}

    /** 账号列表；只返回元数据，不含口令哈希。 */
    @GetMapping
    public ResponseEntity<Object> list(HttpServletRequest req) {
        if (!isAdmin(req)) {
            audit.append(actor(req), "user.list", "-", "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
        }
        return ResponseEntity.ok(Map.of("items", accounts.list()));
    }

    /** 开通账号：admin/internal/customer 三类都走同一接口。 */
    @PostMapping
    public ResponseEntity<Object> create(@RequestBody CreateRequest body, HttpServletRequest req) {
        if (!isAdmin(req)) {
            audit.append(actor(req), "user.create", body == null ? "-" : body.username(), "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request"));
        }
        try {
            long id = accounts.create(body.username(), body.password(), body.role());
            audit.append(actor(req), "user.create", body.username(), "ok role=" + body.role());
            return ResponseEntity.status(201)
                    .body(Map.of("id", id, "username", body.username(), "role", body.role()));
        } catch (IllegalArgumentException e) {
            audit.append(actor(req), "user.create", body.username(), "rejected");
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request", "message", e.getMessage()));
        } catch (DuplicateKeyException e) {
            audit.append(actor(req), "user.create", body.username(), "duplicate");
            return ResponseEntity.status(409).body(Map.of("code", "duplicate", "message", "用户名已存在"));
        }
    }

    /** 解锁：清零失败计数与锁定时间。 */
    @PostMapping("/{username}/unlock")
    public ResponseEntity<Object> unlock(@PathVariable String username, HttpServletRequest req) {
        if (!isAdmin(req)) {
            audit.append(actor(req), "user.unlock", username, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
        }
        if (!auth.unlock(username)) {
            audit.append(actor(req), "user.unlock", username, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        audit.append(actor(req), "user.unlock", username, "ok");
        return ResponseEntity.ok(Map.of("unlocked", true, "username", username));
    }

    /** 停用或启用；停用会立即删除该账号全部会话。 */
    @PostMapping("/{username}/status")
    public ResponseEntity<Object> status(@PathVariable String username, @RequestBody StatusRequest body,
                                         HttpServletRequest req) {
        if (!isAdmin(req)) {
            audit.append(actor(req), "user.status", username, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
        }
        if (body == null || body.enabled() == null) {
            return ResponseEntity.badRequest().body(Map.of("code", "bad_request"));
        }
        boolean enable = body.enabled();
        if (!enable && username.equals(actor(req))) {
            audit.append(actor(req), "user.status", username, "denied-self");
            return ResponseEntity.badRequest().body(Map.of("code", "self_operation", "message", "不能停用自己"));
        }
        if (!accounts.setEnabled(username, enable)) {
            audit.append(actor(req), "user.status", username, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        audit.append(actor(req), "user.status", username, enable ? "ok enabled" : "ok disabled");
        return ResponseEntity.ok(Map.of("username", username, "enabled", enable));
    }

    /** 删除账号：会话与 ACL 级联清理；不允许删除自己。 */
    @DeleteMapping("/{username}")
    public ResponseEntity<Object> delete(@PathVariable String username, HttpServletRequest req) {
        if (!isAdmin(req)) {
            audit.append(actor(req), "user.delete", username, "denied-role");
            return ResponseEntity.status(403).body(Map.of("code", "forbidden"));
        }
        if (username.equals(actor(req))) {
            audit.append(actor(req), "user.delete", username, "denied-self");
            return ResponseEntity.badRequest().body(Map.of("code", "self_operation", "message", "不能删除自己"));
        }
        if (!accounts.delete(username)) {
            audit.append(actor(req), "user.delete", username, "not-found");
            return ResponseEntity.status(404).body(Map.of("code", "not_found"));
        }
        audit.append(actor(req), "user.delete", username, "ok");
        return ResponseEntity.noContent().build();
    }

    /** 是否为管理员。 */
    private boolean isAdmin(HttpServletRequest req) {
        return "admin".equals(req.getAttribute("role"));
    }

    /** 当前操作者用户名；未登录记为 anonymous。 */
    private String actor(HttpServletRequest req) {
        Object name = req.getAttribute("username");
        return name == null ? "anonymous" : name.toString();
    }
}
