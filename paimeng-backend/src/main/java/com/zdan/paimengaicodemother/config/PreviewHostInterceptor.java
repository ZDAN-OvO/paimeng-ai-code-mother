package com.zdan.paimengaicodemother.config;

import com.zdan.paimengaicodemother.controller.StaticResourceController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class PreviewHostInterceptor implements HandlerInterceptor {
    private final Set<String> previewHosts;

    public PreviewHostInterceptor(@Value("${PAIMENG_PREVIEW_HOSTS:127.0.0.1:8123}") String configuredHosts) {
        previewHosts = Arrays.stream(configuredHosts.split(","))
                .map(host -> host.trim().toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String host = request.getHeader("Host");
        boolean previewHost = host != null && previewHosts.contains(host.toLowerCase(Locale.ROOT));
        boolean previewRoute = handler instanceof HandlerMethod method
                && StaticResourceController.class.isAssignableFrom(method.getBeanType());
        if (previewHost == previewRoute) {
            return true;
        }
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        return false;
    }
}
