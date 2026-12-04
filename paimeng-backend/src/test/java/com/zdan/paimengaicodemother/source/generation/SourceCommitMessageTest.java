package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.SourceWorkspace.PreparedCommit;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SourceCommitMessageTest {
    @Test
    void leavesTokenLimitsToGateway() throws Exception {
        var json = new ObjectMapper();
        var captured = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            captured.set(json.readTree(exchange.getRequestBody()));
            byte[] body = """
                    {"choices":[{"message":{"content":"更新博客页面"}}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            var workspace = mock(LockedWorkspace.class);
            var prepared = new PreparedCommit("parent", "tree");
            when(workspace.diffDraft(eq(prepared), anyInt())).thenReturn("+<h1>博客</h1>");
            var endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var service = new SourceCommitMessage(json, new SourceContentGuard(new ChatImageProperties("", 900)),
                    endpoint, "test-model", "fixture-key", Duration.ofSeconds(3));

            assertThat(service.suggest(workspace, prepared, "SUCCEEDED", "默认说明")).isEqualTo("更新博客页面");
            assertThat(captured.get()).isNotNull();
            assertThat(captured.get().has("max_input_tokens")).isFalse();
            assertThat(captured.get().has("max_output_tokens")).isFalse();
            assertThat(captured.get().has("max_tokens")).isFalse();
            assertThat(captured.get().has("max_completion_tokens")).isFalse();
            assertThat(captured.get().path("model").asText()).isEqualTo("test-model");
            assertThat(captured.get().path("messages").get(1).path("content").asText()).contains("博客");
        } finally {
            server.stop(0);
        }
    }
}
