package com.ragkb.auth;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 注册会话/CSRF 拦截器；放行登录、探针与静态资源。 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    /** 唯一的拦截器；顺序靠拦截器内部逻辑保证（先会话后 CSRF）。 */
    private final SessionInterceptor interceptor;

    public WebConfig(SessionInterceptor interceptor) {
        this.interceptor = interceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/v1/auth/login");
    }
}
