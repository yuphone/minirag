package com.ragkb.web;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import com.ragkb.auth.SessionService;

/**
 * 页面路由：登录页与内部工作台。
 *
 * 页面不在 /api/** 下，因此不经过 SessionInterceptor；这里显式解析会话：
 * - 无会话访问工作台 -> 302 到 /login（不渲染任何数据）；
 * - 有会话 -> 把 role/username 传给模板，按钮显隐由服务端决定（不只靠前端 JS）。
 */
@Controller
public class PageController {

    /** 会话解析（含空闲/绝对超时判定）。 */
    private final SessionService sessions;

    public PageController(SessionService sessions) {
        this.sessions = sessions;
    }

    /** 登录页：已登录用户直接进工作台；首次登录先去改密。 */
    @GetMapping("/login")
    public String login(HttpServletRequest req) {
        SessionService.Current cur = current(req);
        if (cur == null) {
            return "login";
        }
        return cur.mustChangePassword() ? "redirect:/password" : "redirect:/console";
    }

    /** 根路径：统一跳工作台（未登录会被工作台再跳到登录页）。 */
    @GetMapping("/")
    public String index() {
        return "redirect:/console";
    }

    /** 改密页：必须已登录；未登录回登录页。 */
    @GetMapping("/password")
    public String password(HttpServletRequest req) {
        return current(req) == null ? "redirect:/login" : "password";
    }

    /**
     * 内部工作台。客户账号也能登录（用于"客户看到什么"的对照），但页面不渲染发布按钮。
     */
    @GetMapping("/console")
    public String console(HttpServletRequest req, Model model) {
        SessionService.Current cur = current(req);
        if (cur == null) {
            return "redirect:/login";
        }
        if (cur.mustChangePassword()) {
            return "redirect:/password";
        }
        model.addAttribute("username", cur.username());
        model.addAttribute("role", cur.role());
        model.addAttribute("isAdmin", "admin".equals(cur.role()));
        // 上传只对内部角色开放；客户看到按钮但服务端 403 属误导，页面直接不渲染
        model.addAttribute("canUpload", "admin".equals(cur.role()) || "internal".equals(cur.role()));
        return "console";
    }

    /** 从 SID cookie 解析当前会话；无效返回 null。 */
    private SessionService.Current current(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if ("SID".equals(c.getName())) {
                return sessions.resolve(c.getValue());
            }
        }
        return null;
    }
}
