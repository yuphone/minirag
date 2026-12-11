package com.ragkb.web;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 占位页的切片测试：只验"能渲染出 index 视图"，不验业务（此时也没有业务）。
 */
@WebMvcTest(PageController.class)
class PageControllerTest {

    /** Spring 注入的 MockMvc；不用起端口。 */
    @Autowired
    private MockMvc mvc;

    /** 首页必须返回 200 且视图名为 index，防止模板路径写错导致线上 500。 */
    @Test
    void indexRenders() throws Exception {
        mvc.perform(get("/"))
           .andExpect(status().isOk())
           .andExpect(view().name("index"));
    }
}
