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

    /**
     * 改密页：必须已登录；未登录回登录页。
     *
     * <p>把会话的 mustChangePassword 传入模板，用于区分「首次登录强制改密」与「用户主动改密」：
     * 强制改密时不显示返回工作台入口，避免用户绕过改密；主动改密时显示返回链接形成闭环。</p>
     *
     * @param req   当前请求，用于解析 SID 会话
     * @param model 模板模型，写入 mustChangePassword 控制返回入口显隐
     * @return 改密页视图名；未登录时重定向到登录页
     */
    @GetMapping("/password")
    public String password(HttpServletRequest req, Model model) {
        SessionService.Current cur = current(req);
        if (cur == null) {
            return "redirect:/login";
        }
        model.addAttribute("mustChangePassword", cur.mustChangePassword());
        return "password";
    }

    /**
     * 内部工作台（对话页）。客户账号也能登录（用于"客户看到什么"的对照），但页面不渲染管理入口。
     */
    @GetMapping("/console")
    public String console(HttpServletRequest req, Model model) {
        return page(req, model, "console");
    }

    /** 资料页：列表、筛选与上传；客户可看，但不能上传。 */
    @GetMapping("/documents")
    public String documents(HttpServletRequest req, Model model) {
        return page(req, model, "documents");
    }

    /** 发布/授权页：仅管理员；其他角色回对话页，不渲染表单。 */
    @GetMapping("/admin/docs")
    public String adminDocs(HttpServletRequest req, Model model) {
        String view = page(req, model, "admin-docs");
        if (!"admin-docs".equals(view)) {
            return view;
        }
        if (!"admin".equals(model.getAttribute("role"))) {
            return "redirect:/console";
        }
        return view;
    }

    /**
     * 页面公共入口：未登录跳登录，首次登录跳改密，并把角色信息放进模板。
     *
     * @param req   当前请求
     * @param model 模板模型
     * @param view  视图名
     * @return 视图名或重定向
     */
    private String page(HttpServletRequest req, Model model, String view) {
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
        return view;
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
