package com.zdan.paimengaicodemother.config;

import com.zdan.paimengaicodemother.constant.AppConstant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class DeployProperties {

    private static final Pattern HTTP_ORIGIN = Pattern.compile(
            "https?://(?:[a-z0-9.-]+|\\[[a-f0-9:.]+\\])(?::\\d+)?/?", Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_CANONICAL_IPV4 = Pattern.compile("(^|\\.)0\\d+");
    private static final String INVALID_ORIGIN = "PAIMENG_DEPLOY_BASE_URL 必须是 HTTP(S) 站点来源";

    private final String baseUrl;
    private final String hostname;

    public DeployProperties(
            @Value("${paimeng.deploy-base-url:" + AppConstant.DEFAULT_DEPLOY_BASE_URL + "}") String configured,
            @Value("${PAIMENG_FRONTEND_ORIGINS:http://localhost:5173}") String frontendOrigins) {
        String value = configured.strip();
        try {
            URI origin = URI.create(value);
            if (!HTTP_ORIGIN.matcher(value).matches() || origin.getHost() == null || origin.getPort() > 65535) {
                throw new IllegalArgumentException(INVALID_ORIGIN);
            }
            hostname = normalizeHost(origin.getHost());
            if (hostname.matches("[0-9.]+") && NON_CANONICAL_IPV4.matcher(hostname).find()) {
                throw new IllegalArgumentException(INVALID_ORIGIN);
            }
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(INVALID_ORIGIN);
        }

        if (isOnHost("localhost") || Arrays.stream(frontendOrigins.split(","))
                .map(String::strip)
                .filter(origin -> !origin.isEmpty() && !origin.equals("*"))
                .map(URI::create)
                .map(URI::getHost)
                .anyMatch(this::isOnHost)) {
            throw new IllegalArgumentException("PAIMENG_DEPLOY_BASE_URL 必须与平台 API 和受信前端使用不同主机");
        }
        baseUrl = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    public boolean isOnHost(String host) {
        return host != null && hostname.equals(normalizeHost(host));
    }

    public String getDeployUrl(String deployKey) {
        return baseUrl + "/" + deployKey + "/";
    }

    public String getReleaseUrl(String deployKey, UUID release) {
        return baseUrl + "/_paimeng-release/" + deployKey + "/" + release + "/";
    }

    private static String normalizeHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        if (normalized.contains(":")) {
            try {
                // IPv6 地址可以有多种文本写法。这里只解析地址字面量。
                return InetAddress.getByName(normalized).getHostAddress();
            } catch (UnknownHostException ignored) {
                return normalized;
            }
        }
        return normalized;
    }
}
