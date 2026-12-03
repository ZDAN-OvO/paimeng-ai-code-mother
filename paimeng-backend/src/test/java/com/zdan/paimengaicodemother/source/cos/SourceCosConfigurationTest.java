package com.zdan.paimengaicodemother.source.cos;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SourceCosConfigurationTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(SourceCosConfiguration.class);

    @Test
    void defaultsToNoCosBeans() {
        context.run(application -> {
            assertThat(application).doesNotHaveBean(PrivateObjectStore.class);
            assertThat(application).doesNotHaveBean(PrivateObjectCleanup.class);
        });
    }

    @Test
    void startsEachRoleWithItsOwnEnvironmentConfiguration() {
        ApplicationContextRunner withLocation = context.withPropertyValues(
                "paimeng.source.cos.bucket=local-source-1234567890",
                "paimeng.source.cos.region=ap-guangzhou",
                "paimeng.source.cos.prefix=local/source");
        withLocation.withInitializer(application -> application.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("synthetic-env", Map.of(
                                "PAIMENG_SOURCE_COS_BACKUP_ENABLED", "true",
                                "PAIMENG_SOURCE_COS_BACKUP_SECRET_ID", "backup-id",
                                "PAIMENG_SOURCE_COS_BACKUP_SECRET_KEY", "backup-only"))))
                .run(application -> {
                    assertThat(application).hasSingleBean(PrivateObjectStore.class);
                    assertThat(application).doesNotHaveBean(PrivateObjectCleanup.class);
                });
        withLocation.withPropertyValues(
                        "paimeng.source.cos.cleanup.enabled=true",
                        "paimeng.source.cos.cleanup.secret-id=cleanup-id",
                        "paimeng.source.cos.cleanup.secret-key=cleanup-only")
                .run(application -> {
                    assertThat(application).doesNotHaveBean(PrivateObjectStore.class);
                    assertThat(application).hasSingleBean(PrivateObjectCleanup.class);
                });
    }

    @Test
    void rejectsImageBucketOrSharedCredentialsWithoutPrintingThem() {
        ApplicationContextRunner backup = context.withPropertyValues(
                "paimeng.source.cos.bucket=local-source-1234567890",
                "paimeng.source.cos.region=ap-guangzhou",
                "paimeng.source.cos.prefix=local/source",
                "paimeng.source.cos.backup.enabled=true",
                "paimeng.source.cos.backup.secret-id=backup-id",
                "paimeng.source.cos.backup.secret-key=backup-only");

        backup.withPropertyValues("cos.client.bucket=local-source-1234567890")
                .run(application -> assertThat(application).getFailure()
                        .hasRootCauseMessage("源码 COS 需要独立桶，且桶名必须带 APPID 后缀"));
        backup.withPropertyValues("cos.client.secretKey=backup-only")
                .run(application -> assertThat(application).getFailure()
                        .hasRootCauseMessage("源码 COS 需要独立的角色凭据"));
        backup.withPropertyValues("paimeng.source.cos.cleanup.secret-id=backup-id")
                .run(application -> assertThat(application).getFailure()
                        .hasRootCauseMessage("源码 COS 需要独立的角色凭据"));
    }
}
