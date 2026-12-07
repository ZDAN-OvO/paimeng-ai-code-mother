package com.zdan.paimengaicodemother.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zdan.paimengaicodemother.agent.AgentServiceProperties;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.config.PreviewHostInterceptor;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.ChatHistoryServiceImpl;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatHistoryProcessDetailTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void authenticatesBeforeQueryingAndMapsPythonErrors() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var upstreamCalls = new AtomicInteger();
        var upstreamStatus = new AtomicInteger(200);
        var payload = mapper.readTree("""
                {"messageId":"23","stepId":"tc-1","kind":"tool","status":"completed",
                "detail":{"kind":"tool","toolName":"readFile","arguments":"{}","output":"中文",
                "outputFormat":"code","filePath":"index.html","truncated":false}}
                """);
        server.createContext("/internal/v1/apps/1/messages/23/process-steps/tc-1", exchange -> {
            try (exchange) {
                upstreamCalls.incrementAndGet();
                byte[] bytes = mapper.writeValueAsBytes(payload);
                exchange.sendResponseHeaders(upstreamStatus.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var users = mock(UserService.class);
            var owner = User.builder().id(10L).build();
            var admin = User.builder().id(20L).userRole(UserConstant.ADMIN_ROLE).build();
            var guest = User.builder().id(30L).build();
            var actor = new AtomicReference<User>();
            when(users.getLoginUser(any())).thenAnswer(call -> actor.get());
            var apps = mock(AppService.class);
            when(apps.getById(1L)).thenReturn(App.builder().id(1L).userId(owner.getId()).build());
            var agent = new PythonAgentClient(new AgentServiceProperties(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test-token"), mapper);
            var mvc = MockMvcBuilders.standaloneSetup(
                            new ChatHistoryController(new ChatHistoryServiceImpl(apps, agent), users))
                    .addInterceptors(new PreviewHostInterceptor("127.0.0.1:8123"))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();

            assertCode(query(mvc, "1", "23", "tc-1"), ErrorCode.NOT_LOGIN_ERROR);
            actor.set(guest);
            assertCode(query(mvc, "1", "23", "tc-1"), ErrorCode.NO_AUTH_ERROR);
            actor.set(owner);
            assertCode(query(mvc, "2", "23", "tc-1"), ErrorCode.NOT_FOUND_ERROR);
            for (String invalid : new String[] {"0", "-1", "9223372036854775808", "abc"}) {
                assertCode(query(mvc, invalid, "23", "tc-1"), ErrorCode.PARAMS_ERROR);
                assertCode(query(mvc, "1", invalid, "tc-1"), ErrorCode.PARAMS_ERROR);
            }
            assertCode(query(mvc, "1", "23", "步骤"), ErrorCode.PARAMS_ERROR);
            assertCode(query(mvc, "1", "23", "a".repeat(129)), ErrorCode.PARAMS_ERROR);
            assertThat(upstreamCalls).hasValue(0);
            assertThat(query(mvc, "1", "23", "tc-1").path("data")).isEqualTo(payload);
            actor.set(admin);
            assertThat(query(mvc, "1", "23", "tc-1").path("data")).isEqualTo(payload);
            upstreamStatus.set(404);
            assertCode(query(mvc, "1", "23", "tc-1"), ErrorCode.NOT_FOUND_ERROR);
            upstreamStatus.set(422);
            assertCode(query(mvc, "1", "23", "tc-1"), ErrorCode.PARAMS_ERROR);
            assertThat(upstreamCalls).hasValue(4);
        } finally {
            server.stop(0);
        }
    }

    private JsonNode query(MockMvc mvc, String app, String message, String step) throws Exception {
        return mapper.readTree(mvc.perform(get("/api/chatHistory/app/{appId}/messages/{messageId}/process-steps/{stepId}",
                        app, message, step).contextPath("/api").header("Host", "localhost"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static void assertCode(JsonNode response, ErrorCode code) {
        assertThat(response.path("code").asInt()).isEqualTo(code.getCode());
    }
}
