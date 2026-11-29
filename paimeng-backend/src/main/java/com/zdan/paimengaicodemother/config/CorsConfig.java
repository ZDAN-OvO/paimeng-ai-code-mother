package com.zdan.paimengaicodemother.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.Arrays;

/**
 * 全局跨域问题解决
 *
 * @author LXH
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {
    private final String[] frontendOrigins;
    private final PreviewHostInterceptor previewHosts;

    public CorsConfig(
            @Value("${PAIMENG_FRONTEND_ORIGINS:http://localhost:5173}") String configuredOrigins,
            PreviewHostInterceptor previewHosts) {
        this.frontendOrigins = Arrays.stream(configuredOrigins.split(","))
                .map(String::trim).filter(origin -> !origin.isEmpty() && !origin.equals("*")).toArray(String[]::new);
        this.previewHosts = previewHosts;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(previewHosts);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // 覆盖所有请求
        registry.addMapping("/**")
                // 允许发送 Cookie
                .allowCredentials(true)
                .allowedOrigins(frontendOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("*");
    }
}
