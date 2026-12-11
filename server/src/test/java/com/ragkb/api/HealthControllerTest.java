package com.ragkb.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import com.ragkb.auth.SessionInterceptor;

/**
 * 存活探针的切片测试。
 *
 * 用 @WebMvcTest 只加载 Web 层：不启动数据源与 Flyway，因此 CI 无数据库也能通过。
 */
@WebMvcTest(HealthController.class)
class HealthControllerTest {

    /** Spring 注入的 MockMvc，用于在不启端口的情况下发请求。 */
    /** 切片测试不加载数据源，这里用 mock 顶替会话拦截器（WebConfig 依赖它）。 */
    @MockBean
    private SessionInterceptor sessionInterceptor;

    @Autowired
    private MockMvc mvc;

    /** /healthz 必须 200 且 status=UP，否则滚动发布会把健康实例摘掉。 */
    @Test
    void healthzReturnsUp() throws Exception {
        mvc.perform(get("/healthz"))
           .andExpect(status().isOk())
           .andExpect(jsonPath("$.status").value("UP"))
           .andExpect(jsonPath("$.service").value("ragkb-server"));
    }
}
