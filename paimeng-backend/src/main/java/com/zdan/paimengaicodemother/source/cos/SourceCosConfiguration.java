package com.zdan.paimengaicodemother.source.cos;

import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.http.HttpProtocol;
import com.qcloud.cos.region.Region;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 源码专用桶须为私有且从未启用版本控制。
 * 备份角色只获取 backups 和 tombstones 前缀的 GetObject、HeadObject 及有条件的 PutObject。
 * 桶策略拒绝没有防覆盖头、头部值不为 true 或改变访问控制的 PUT。
 * 清理角色独立运行，只获取 backups 前缀的 DeleteObject 和 HeadObject。
 * 部署时保持 HTTP 头和报文日志关闭。
 */
@Configuration(proxyBeanMethods = false)
public class SourceCosConfiguration {

    private static final String PREFIX = "paimeng.source.cos.";

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "paimeng.source.cos.backup", name = "enabled", havingValue = "true")
    TencentCosObjects.Backup sourceObjectStore(Environment environment) {
        return new TencentCosObjects.Backup(createObjects(environment, "backup", "cleanup"));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "paimeng.source.cos.cleanup", name = "enabled", havingValue = "true")
    TencentCosObjects.Cleanup sourceObjectCleanup(Environment environment) {
        return new TencentCosObjects.Cleanup(createObjects(environment, "cleanup", "backup"));
    }

    private TencentCosObjects createObjects(Environment environment, String role, String otherRole) {
        Binder properties = Binder.get(environment);
        String bucket = required(environment, "bucket");
        String imageBucket = properties.bind("cos.client.bucket", String.class).orElse(null);
        if (!bucket.matches("[a-z0-9][a-z0-9-]*-[0-9]+") || bucket.equals(imageBucket)) {
            throw new IllegalArgumentException("源码 COS 需要独立桶，且桶名必须带 APPID 后缀");
        }
        PrivateObjectKeys keys = new PrivateObjectKeys(required(environment, "prefix"));
        String secretId = required(environment, role + ".secret-id");
        String secretKey = required(environment, role + ".secret-key");
        if (secretId.equals(properties.bind("cos.client.secret-id", String.class).orElse(null))
                || secretId.equals(environment.getProperty(PREFIX + otherRole + ".secret-id"))
                || secretKey.equals(properties.bind("cos.client.secret-key", String.class).orElse(null))
                || secretKey.equals(environment.getProperty(PREFIX + otherRole + ".secret-key"))) {
            throw new IllegalArgumentException("源码 COS 需要独立的角色凭据");
        }

        String region = required(environment, "region");
        if (!region.matches("[a-z0-9]+(-[a-z0-9]+)+")) {
            throw new IllegalArgumentException("源码 COS 地域无效");
        }
        ClientConfig config = new ClientConfig(new Region(region));
        config.setHttpProtocol(HttpProtocol.https);
        config.setConnectionRequestTimeout(5_000);
        config.setConnectionTimeout(5_000);
        config.setSocketTimeout(30_000);
        config.setRequestTimeOutEnable(true);
        config.setRequestTimeout(300_000);
        config.setMaxErrorRetry(0);
        // SDK 使用错误响应做诊断时可能带入敏感内容。适配器只向上游返回操作和状态。
        config.setErrorLogStatusCodeThresh(Integer.MAX_VALUE);
        return new TencentCosObjects(new PrivateCosClient(new BasicCOSCredentials(secretId, secretKey), config), bucket, keys);
    }

    private static String required(Environment environment, String name) {
        String value = environment.getProperty(PREFIX + name);
        if (value == null || value.isBlank() || !value.equals(value.strip())) {
            throw new IllegalArgumentException("缺少有效的 " + PREFIX + name);
        }
        return value;
    }
}
