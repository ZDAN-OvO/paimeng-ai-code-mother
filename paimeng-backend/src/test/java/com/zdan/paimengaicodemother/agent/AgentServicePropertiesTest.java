package com.zdan.paimengaicodemother.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;

class AgentServicePropertiesTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(AgentConfiguration.class)
            .withBean(ObjectMapper.class)
            .withBean(ChatImageProperties.class,
                    () -> new ChatImageProperties("", 900));

    @Test
    void bindsDefaultsInSpringContext() {
        context.run(application -> {
            assertThat(application).hasSingleBean(PythonAgentClient.class);
            var properties = application.getBean(AgentServiceProperties.class);
            assertThat(properties.baseUrl()).isEqualTo(URI.create("http://127.0.0.1:8000"));
            assertThat(properties.memoryMode()).isEqualTo(AgentMemory.Mode.LEGACY);
        });
    }

    @ParameterizedTest
    @CsvSource({"legacy, LEGACY", "enabled, ENABLED", "read-only, READ_ONLY"})
    void bindsConfiguredMemoryMode(String setting, AgentMemory.Mode mode) {
        context.withPropertyValues("paimeng.agent.memory-mode=" + setting,
                "paimeng.agent.base-url=http://127.0.0.1:18000", "paimeng.agent.internal-token=fixture-token")
                .run(application -> {
                    assertThat(application).hasSingleBean(PythonAgentClient.class);
                    var properties = application.getBean(AgentServiceProperties.class);
                    assertThat(properties.baseUrl()).isEqualTo(URI.create("http://127.0.0.1:18000"));
                    assertThat(properties.internalToken()).isEqualTo("fixture-token");
                    assertThat(application.getBean(PythonAgentClient.class).memoryMode()).isEqualTo(mode);
                });
    }

    @Import(PythonAgentClient.class)
    static class AgentConfiguration {
    }
}
