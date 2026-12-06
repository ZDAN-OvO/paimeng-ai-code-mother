package com.zdan.paimengaicodemother.config;

import com.zdan.paimengaicodemother.constant.AppConstant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DeployPropertiesTest {

    @Test
    void usesTheLocalDeploymentHostAndRetainsTheExistingKey() {
        var deployment = new DeployProperties(AppConstant.DEFAULT_DEPLOY_BASE_URL, "http://localhost:5173");
        assertThat(deployment.getDeployUrl("s1gSxD")).isEqualTo("http://127.0.0.1/s1gSxD/");
    }

    @Test
    void acceptsASeparateHostAndOneOptionalTrailingSlash() {
        var deployment = new DeployProperties("https://sites.example.test:8443/",
                "https://studio.example.test, https://admin.example.test");
        assertThat(deployment.getDeployUrl("legacy_Key-123"))
                .isEqualTo("https://sites.example.test:8443/legacy_Key-123/");
        assertThat(deployment.isOnHost("SITES.example.test.")).isTrue();
    }

    @Test
    void usesASeparateInternalOriginOnlyForScreenshotting() {
        var deployment = new DeployProperties("https://sites.example.test:8443/",
                "https://studio.example.test", "http://host.docker.internal/");
        String deployUrl = deployment.getDeployUrl("legacy_Key-123");

        assertThat(deployUrl).isEqualTo("https://sites.example.test:8443/legacy_Key-123/");
        assertThat(deployment.getScreenshotUrl(deployUrl))
                .isEqualTo("http://host.docker.internal/legacy_Key-123/");
    }

    @Test
    void keepsThePublicDeployUrlForScreenshottingWithoutAnInternalOrigin() {
        var deployment = new DeployProperties("https://sites.example.test:8443/",
                "https://studio.example.test");
        String deployUrl = deployment.getDeployUrl("legacy_Key-123");

        assertThat(deployment.getScreenshotUrl(deployUrl)).isEqualTo(deployUrl);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "//sites.example.test", "ftp://sites.example.test", "https://fixture:fixture@sites.example.test",
            "https://@sites.example.test", "https://sites.example.test?", "https://sites.example.test#",
            "https://sites.example.test/path", "https://sites.example.test/.", "https://sites.example.test//",
            "https://sites.example.test:65536", "http://127.0.0.01"
    })
    void rejectsInvalidOrigins(String baseUrl) {
        assertThatIllegalArgumentException().isThrownBy(() -> new DeployProperties(baseUrl, "http://localhost:5173"))
                .withMessageContaining("PAIMENG_DEPLOY_BASE_URL");
    }

    @Test
    void rejectsTheApiAndTrustedFrontendHostsRegardlessOfPort() {
        String trustedFrontends = "https://studio.example.test, https://admin.example.test:8443";
        for (String baseUrl : new String[]{"http://localhost:8080", "http://ADMIN.example.test.:80"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new DeployProperties(baseUrl, trustedFrontends))
                    .withMessageContaining("不同主机");
        }
    }

    @Test
    void rejectsAnInvalidScreenshotOrigin() {
        assertThatIllegalArgumentException().isThrownBy(() -> new DeployProperties(
                        "https://sites.example.test", "http://localhost:5173", "ftp://host.docker.internal"))
                .withMessageContaining("PAIMENG_SCREENSHOT_BASE_URL");
    }
}
