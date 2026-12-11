package com.ragkb.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 页面级验收：登录页可访问、未登录跳转、客户看不到发布区、CSP 头存在。
 *
 * 断言的是服务端渲染结果（不只是前端 JS 隐藏），因为"按钮隐藏"必须有两层：
 * 模板不渲染 + 接口 403。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PageAccessTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private JdbcTemplate jdbc;
    private final BCryptPasswordEncoder enc = new BCryptPasswordEncoder();

    /** 每个用例重置账号，避免依赖其他测试类遗留数据。 */
    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE ragkb.audit_log, ragkb.sess, ragkb.feedback, ragkb.qa_log, ragkb.doc_acl, ragkb.chunks, ragkb.doc, ragkb.app_user RESTART IDENTITY CASCADE");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "internal_admin", enc.encode("Passw0rd!"), "admin");
        jdbc.update("INSERT INTO ragkb.app_user(username,pw_hash,role) VALUES (?,?,?)", "customer", enc.encode("Passw0rd!"), "customer");
    }

    /** 登录页必须 200 且渲染 login 视图。 */
    @Test
    void loginPageRenders() throws Exception {
        mvc.perform(get("/login"))
           .andExpect(status().isOk())
           .andExpect(view().name("login"));
    }

    /** 未登录访问工作台/资料/发布页 -> 302 到 /login，不渲染任何资料。 */
    @Test
    void consoleRedirectsWhenUnauthenticated() throws Exception {
        for (String path : new String[]{"/console", "/documents", "/admin/docs"}) {
            mvc.perform(get(path))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Location", "/login"));
        }
    }

    /** 对话页只保留聊天与导航；资料/发布入口不在此页。 */
    @Test
    void consoleRendersChatAndNavigation() throws Exception {
        Cookie admin = login("internal_admin");
        String html = mvc.perform(get("/console").cookie(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("chat-log").contains("ask-form").contains("资料")
                .contains("发布 / 授权");
        assertThat(html).doesNotContain("doc-list").doesNotContain("publish-actions");
    }

    /** 资料页：客户可看列表但不能上传；管理员有上传表单。 */
    @Test
    void documentsPageSplitsUploadByRole() throws Exception {
        Cookie customer = login("customer");
        String customerHtml = mvc.perform(get("/documents").cookie(customer))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(customerHtml).contains("doc-list").doesNotContain("upload-form");

        Cookie admin = login("internal_admin");
        String adminHtml = mvc.perform(get("/documents").cookie(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(adminHtml).contains("doc-list").contains("upload-form");
    }

    /** 发布/授权页仅管理员可进；客户被送回对话页。 */
    @Test
    void adminDocsPageOnlyForAdmin() throws Exception {
        Cookie customer = login("customer");
        mvc.perform(get("/admin/docs").cookie(customer))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", "/console"));

        Cookie admin = login("internal_admin");
        String adminHtml = mvc.perform(get("/admin/docs").cookie(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(adminHtml).contains("publish-form").contains("发布 / 授权");
    }

    /** 安全头：CSP 必须存在，否则 textContent 约定就少了第二道防线。 */
    @Test
    void cspHeaderPresent() throws Exception {
        mvc.perform(get("/login"))
           .andExpect(header().exists("Content-Security-Policy"));
    }

    /** 登录并返回 SID cookie。 */
    private Cookie login(String username) throws Exception {
        MvcResult res = mvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + username + "\",\"password\":\"Passw0rd!\"}")).andReturn();
        for (String h : res.getResponse().getHeaders("Set-Cookie")) {
            if (h.startsWith("SID=")) {
                return new Cookie("SID", h.substring(4, h.indexOf(';')));
            }
        }
        throw new IllegalStateException("login failed");
    }
}
