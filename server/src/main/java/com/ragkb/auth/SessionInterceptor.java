package com.ragkb.auth;

import java.io.IOException;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 会话与 CSRF 拦截器。
 *
 * 规则：
 * - 登录接口放行；其余 /api/v1/** 必须带有效 SID cookie，否则 401；
 * - 写操作（POST/PUT/PATCH/DELETE）必须带 X-XSRF-TOKEN，且与 sess.csrf 相等，否则 403；
 * - 通过后把 uid/username/role 放进 request attribute，控制器直接取。
 */
@Component
public class SessionInterceptor implements HandlerInterceptor {

    /** 会话解析与超时判定都由它负责，拦截器不重复实现规则。 */
    private final SessionService sessions;

    public SessionInterceptor(SessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws IOException {
        String path = req.getRequestURI();
        if (path.equals("/api/v1/auth/login") || path.startsWith("/healthz") || !path.startsWith("/api/")) {
            return true;
        }
        String token = cookie(req, "SID");
        SessionService.Current cur = sessions.resolve(token);
        if (cur == null) {
            write(res, 401, "unauthorized", "未登录或会话已失效");
            return false;
        }
        // 首次登录必须改密：只放行改密与登出，其余接口一律 403
        if (cur.mustChangePassword()
                && !path.equals("/api/v1/auth/password")
                && !path.equals("/api/v1/auth/logout")) {
            write(res, 403, "password_change_required", "请先修改初始口令");
            return false;
        }
        String method = req.getMethod();
        boolean mutating = method.equals("POST") || method.equals("PUT")
                || method.equals("PATCH") || method.equals("DELETE");
        if (mutating) {
            String sent = req.getHeader("X-XSRF-TOKEN");
            if (sent == null || !sent.equals(cur.csrf())) {
                write(res, 403, "csrf", "CSRF 校验失败");
                return false;
            }
        }
        req.setAttribute("uid", cur.userId());
        req.setAttribute("username", cur.username());
        req.setAttribute("role", cur.role());
        return true;
    }

    /** 读指定名字的 cookie；没有则返回 null。 */
    private String cookie(HttpServletRequest req, String name) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    /** 统一错误体，前端按 code 分支，不解析 message。 */
    private void write(HttpServletResponse res, int status, String code, String message) throws IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        res.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
