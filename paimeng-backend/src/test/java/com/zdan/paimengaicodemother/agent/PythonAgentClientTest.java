package com.zdan.paimengaicodemother.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zdan.paimengaicodemother.config.JsonConfig;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.controller.ChatHistoryController;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.dto.chathistory.ChatHistoryQueryRequest;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.ChatHistory;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.UserService;
import com.zdan.paimengaicodemother.service.impl.ChatHistoryServiceImpl;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class PythonAgentClientTest {
    private static final String TOKEN = "test-token";
    private static final long APP = 1900000000000000001L;
    private static final long USER = 1900000000000000002L;
    private static final String TIME = "2026-11-25T21:32:00";
    private static final String TASK = "4caf46cc-6873-42f5-b11c-f9aeeca1af68";
    private static final String PROCESS = """
            {"version":1,"startedAt":"2026-11-25T12:31:58Z","finishedAt":"2026-11-25T12:32:00Z",
             "durationMs":2000,"outcome":"success","items":[{"id":"reply-1","kind":"reply","text":"先查看页面"}]}
            """;

    private final ObjectMapper mapper = new JsonConfig().jacksonObjectMapper(new Jackson2ObjectMapperBuilder());
    private HttpServer server;
    private PythonAgentClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        client = new PythonAgentClient(new AgentServiceProperties(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), TOKEN), mapper);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void validatesTheExactInputAndMapsOnlyKnownRejectionsToFixedMessages() throws Exception {
        var status = new AtomicInteger(200);
        var response = new AtomicReference<>("{\"valid\":true}");
        var body = new AtomicReference<byte[]>();
        var method = new AtomicReference<String>();
        var token = new AtomicReference<String>();
        server.createContext("/internal/v1/input/validate", exchange -> {
            method.set(exchange.getRequestMethod());
            token.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            body.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, status.get(), response.get());
        });

        String example = "测试😀\n";
        client.validateInput(example);
        assertThat(method.get()).isEqualTo("POST");
        assertThat(token.get()).isEqualTo(TOKEN);
        assertThat(mapper.readTree(body.get())).isEqualTo(mapper.createObjectNode().put("message", example));

        response.set("{\"valid\":false,\"code\":\"INVALID_TEXT\"}");
        String invalidUnicode = "无效文本" + (char) 0xd800;
        assertThatThrownBy(() -> client.validateInput(invalidUnicode))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode());
                    assertThat(error).hasMessage("请填写有效指令或上传图片");
                });
        assertThat(mapper.readTree(body.get()).path("message").textValue()).isEqualTo(invalidUnicode);

        var reasons = java.util.Map.of("TOO_LONG", "输入内容过长，不要超过 1000 字",
                "EMPTY", "输入内容不能为空", "UNSAFE", "输入包含不当内容，请修改后重试");
        reasons.forEach((code, reason) -> {
            response.set("{\"valid\":false,\"code\":\"" + code + "\"}");
            assertThatThrownBy(() -> client.validateInput(example))
                    .isInstanceOfSatisfying(BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode());
                        assertThat(error).hasMessage(reason);
                    });
        });

        response.set("{\"valid\":true}");
        for (int unexpected : List.of(201, 204, 401, 422, 503)) {
            status.set(unexpected);
            assertValidationUnavailable();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "{}", "{\"valid\":\"true\"}", "{\"valid\":true,\"code\":null}",
            "{\"valid\":true,\"valid\":true}", "{\"valid\":true} {}", "{\"valid\":true",
            "{\"valid\":false}", "{\"valid\":false,\"code\":12}", "{\"valid\":false,\"code\":\"OTHER\"}",
            "{\"valid\":false,\"code\":\"UNSAFE\",\"extra\":null}"})
    void rejectsUnexpectedInputValidationResponses(String response) {
        server.createContext("/internal/v1/input/validate", exchange -> respond(exchange, 200, response));
        assertValidationUnavailable();
    }

    @Test
    void inputValidationDeadlineCoversAnIncompleteResponseBody() throws Exception {
        var headersSent = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        server.createContext("/internal/v1/input/validate", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                headersSent.countDown();
                try {
                    finish.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var request = callers.submit(this::assertValidationUnavailable);
            try {
                assertThat(headersSent.await(5, TimeUnit.SECONDS)).isTrue();
                request.get(4, TimeUnit.SECONDS);
            } finally {
                finish.countDown();
            }
        }
    }

    private void assertValidationUnavailable() {
        assertThatThrownBy(() -> client.validateInput("测试"))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.OPERATION_ERROR.getCode());
                    assertThat(error).hasMessage("暂时无法校验输入，请稍后重试");
                });
    }

    @Test
    void onlyExactRegistrationRejectionSkipsHistoryCommit() {
        String exact = "{\"detail\":{\"code\":\"INVALID_INPUT\"}}";
        var status = new AtomicInteger(422);
        var body = new AtomicReference<>(exact);
        server.createContext("/internal/v1/apps/" + APP + "/messages", exchange ->
                respond(exchange, status.get(), body.get()));
        assertThat(client.registerFailedGeneration(APP, TASK, Long.toString(USER), "旧消息")).isFalse();
        assertThatThrownBy(() -> client.commitResult(APP,
                new PythonAgentClient.CommitResult(TASK, "failed", "", null, null)))
                .isInstanceOfSatisfying(PythonAgentClient.AgentException.class,
                        error -> assertThat(error.status()).isEqualTo(422));

        status.set(404);
        assertThatThrownBy(() -> client.registerFailedGeneration(APP, TASK, Long.toString(USER), "旧消息"))
                .isInstanceOfSatisfying(PythonAgentClient.AgentException.class,
                        error -> assertThat(error.status()).isEqualTo(404));

        status.set(422);
        for (String response : List.of("{\"detail\":\"INVALID_INPUT\"}",
                "{\"detail\":{\"code\":\"INVALID_INPUT\",\"msg\":\"other\"}}",
                "{\"detail\":{\"code\":\"OTHER\",\"code\":\"INVALID_INPUT\"}}")) {
            body.set(response);
            assertThatThrownBy(() -> client.registerFailedGeneration(APP, TASK, Long.toString(USER), "旧消息"))
                    .isInstanceOfSatisfying(PythonAgentClient.AgentException.class,
                            error -> assertThat(error.status()).isEqualTo(422));
        }
        status.set(200);
        assertThat(client.registerFailedGeneration(APP, TASK, Long.toString(USER), "旧消息")).isTrue();
    }

    @Test
    void encodesStepIdAndPreservesPythonStatusAndResponse() throws Exception {
        var status = new AtomicInteger(200);
        var paths = new ArrayList<String>();
        var response = """
                {"messageId":"1900000000000000002","stepId":"tc:1._-","kind":"tool","status":"completed",
                "detail":{"kind":"tool","arguments":"{}","output":"完成"}}
                """;
        server.createContext("/internal/v1/apps/" + APP + "/messages/" + USER + "/process-steps/", exchange -> {
            paths.add(exchange.getRequestURI().getRawPath());
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestHeaders().getFirst("X-Internal-Token")).isEqualTo(TOKEN);
            respond(exchange, status.get(), response);
        });

        assertThat(client.processStepDetail(APP, USER, "tc:1._-")).isEqualTo(mapper.readTree(response));
        for (int code : List.of(404, 422)) {
            status.set(code);
            assertThatThrownBy(() -> client.processStepDetail(APP, USER, "tc:1._-"))
                    .isInstanceOfSatisfying(PythonAgentClient.AgentException.class,
                            error -> assertThat(error.status()).isEqualTo(code));
        }
        assertThat(paths).hasSize(3).allMatch(path -> path.equals(
                "/internal/v1/apps/" + APP + "/messages/" + USER + "/process-steps/tc%3A1._-"));
    }

    @Test
    void historyCursorRoundTripsFromPythonThroughJavaAndBackWithoutLosingTheSecondOrId() throws Exception {
        var received = new ArrayList<String>();
        server.createContext("/internal/v1/apps/" + APP + "/messages", exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            received.add(query);
            boolean nextPage = query.contains("lastId");
            long id = nextPage ? APP - 2 : APP - 1;
            String generation = nextPage ? "" : ",\"taskId\":\"" + TASK + "\",\"processRecord\":" + PROCESS;
            respond(exchange, 200, """
                    {"records":[{"id":"%d","appId":"%d","userId":"%d","messageType":"ai","message":"正文",
                    "createTime":"%s","updateTime":"%s","isDelete":0%s}],"totalRow":2}
                    """.formatted(id, APP, USER, TIME, TIME, generation));
        });

        AppService apps = mock(AppService.class);
        when(apps.getById(APP)).thenReturn(App.builder().id(APP).userId(USER).build());
        UserService users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(USER).build());
        var service = new ChatHistoryServiceImpl(apps, client);
        var mvc = MockMvcBuilders.standaloneSetup(new ChatHistoryController(service, users))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();

        var page = mapper.readTree(mvc.perform(get("/chatHistory/app/{id}", APP).param("pageSize", "1"))
                .andReturn().getResponse().getContentAsByteArray()).path("data");
        assertThat(page.path("totalRow").isIntegralNumber()).isTrue();
        assertThat(page.path("totalRow").asInt()).isEqualTo(2);
        var first = page.at("/records/0");
        assertThat(first.path("id").textValue()).isEqualTo(Long.toString(APP - 1));
        assertThat(first.path("createTime").textValue()).isEqualTo(TIME);
        assertThat(first.path("appId").textValue()).isEqualTo(Long.toString(APP));
        assertThat(first.path("userId").textValue()).isEqualTo(Long.toString(USER));
        assertThat(first.path("taskId").textValue()).isEqualTo(TASK);
        assertThat(first.path("processRecord")).isEqualTo(mapper.readTree(PROCESS));

        var second = mapper.readTree(mvc.perform(get("/chatHistory/app/{id}", APP)
                        .param("pageSize", "1").param("lastId", first.path("id").textValue())
                        .param("lastCreateTime", first.path("createTime").textValue()))
                .andReturn().getResponse().getContentAsByteArray()).at("/data/records/0");
        assertThat(second.path("id").textValue()).isEqualTo(Long.toString(APP - 2));
        assertThat(second.has("taskId")).isFalse();
        assertThat(second.path("processRecord").isNull()).isTrue();

        var guest = User.builder().id(USER + 1).build();
        assertThatThrownBy(() -> service.listAppChatHistoryByPage(APP, 1, null, null, guest))
                .isInstanceOf(BusinessException.class);
        assertThat(received).containsExactly("pageSize=1",
                "pageSize=1&lastCreateTime=" + TIME + "&lastId=" + (APP - 1));

        var admin = User.builder().id(USER + 1).userRole(UserConstant.ADMIN_ROLE).build();
        assertThat(service.listAppChatHistoryByPage(APP, 1, null, null, admin).getRecords())
                .extracting(ChatHistory::getTaskId).containsExactly(TASK);
    }

    @Test
    void adminHistoryReturnsStructuredAndLegacyRecordsWithoutChangingTheProcess() throws Exception {
        server.createContext("/internal/v1/admin/messages/page", exchange -> respond(exchange, 200,
                "{\"records\":[{\"message\":\"摘要\",\"processRecord\":" + PROCESS
                        + "},{\"message\":\"旧消息\",\"processRecord\":null}],\"totalRow\":2}"));
        var mvc = MockMvcBuilders.standaloneSetup(new ChatHistoryController(
                        new ChatHistoryServiceImpl(mock(AppService.class), client), mock(UserService.class)))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();

        var records = mapper.readTree(mvc.perform(post("/chatHistory/admin/list/page/vo")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"pageNum\":1,\"pageSize\":10}"))
                .andReturn().getResponse().getContentAsByteArray()).at("/data/records");
        assertThat(records.get(0).path("processRecord")).isEqualTo(mapper.readTree(PROCESS));
        assertThat(records.get(1).path("processRecord").isNull()).isTrue();
    }

    @Test
    void sendsAdminFiltersAndPreservesInternalAuthenticationAndResultObject() throws Exception {
        var admin = new AtomicReference<String>();
        var registered = new AtomicReference<String>();
        var committed = new AtomicReference<String>();
        var incomingHeader = new AtomicReference<String>();
        server.createContext("/internal/v1/admin/messages/page", exchange -> {
            admin.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"records\":[],\"totalRow\":0}");
        });
        server.createContext("/internal/v1/apps/" + APP + "/messages/commit-result", exchange -> {
            committed.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{}");
        });
        server.createContext("/internal/v1/apps/" + APP + "/messages", exchange -> {
            registered.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{}");
        });
        server.createContext("/internal/v1/routing/code-gen-type", exchange -> {
            incomingHeader.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            respond(exchange, 200, "{\"codeGenType\":\"html\"}");
        });
        server.createContext("/internal/v1/apps/" + APP + "/history", exchange -> respond(exchange, 204, null));

        var query = new ChatHistoryQueryRequest();
        query.setAppId(APP);
        query.setSortField("createTime");
        query.setSortOrder("ascend");
        query.setLastCreateTime(LocalDateTime.parse(TIME));
        query.setPageNum(3);
        assertThat(client.adminHistory(query).records()).isEmpty();
        assertThat(mapper.readTree(admin.get()).path("lastCreateTime").asText()).isEqualTo(TIME);
        assertThat(mapper.readTree(admin.get()).path("pageNum").asInt()).isEqualTo(3);
        assertThat(mapper.readTree(admin.get()).path("appId").textValue()).isEqualTo(Long.toString(APP));
        assertThat(client.route("测试")).isEqualTo("html");
        assertThat(incomingHeader.get()).isEqualTo(TOKEN);
        client.deleteHistory(APP);

        client.registerFailedGeneration(APP, TASK, Long.toString(USER), "原始内容");
        assertThat(mapper.readTree(registered.get()).path("taskId").textValue()).isEqualTo(TASK);
        assertThat(mapper.readTree(registered.get()).path("messageType").textValue()).isEqualTo("user");
        var image = new ChatImageVO(APP, ChatImageVO.contentUrl(APP), "image/png", 75, 2, 2);
        client.registerFailedGeneration(APP, TASK, Long.toString(USER), "原始内容", List.of(image));
        var attachment = mapper.readTree(registered.get()).at("/attachments/0");
        assertThat(attachment.path("id").textValue()).isEqualTo(Long.toString(APP));
        assertThat(attachment.path("url").textValue()).isEqualTo(ChatImageVO.contentUrl(APP));
        assertThat(registered.get()).doesNotContain("inputImageUrl", "executionToken");

        var build = mapper.readTree("{\"ok\":true}");
        var process = mapper.readTree(PROCESS);
        client.commitResult(APP, new PythonAgentClient.CommitResult(TASK, "success", "中文", build, process));
        var posted = mapper.readTree(committed.get());
        assertThat(posted.path("buildResult")).isEqualTo(build);
        assertThat(posted.path("processRecord")).isEqualTo(process);
        client.commitResult(APP, new PythonAgentClient.CommitResult(TASK, "failed", "", null, null));
        assertThat(mapper.readTree(committed.get()).path("buildResult").isNull()).isTrue();
        assertThat(mapper.readTree(committed.get()).path("processRecord").isNull()).isTrue();
    }

    @Test
    void parsesProcessReplyAndMultilineSseAndDistinguishesAbruptEofFromCandidateResult() throws Exception {
        var reply = new AtomicReference<>(": keepalive\r\nevent: process_reply\r\n"
                + "data: {\"itemId\":\"reply-1\",\"text\":\"先查看页面\"}\r\n\r\n"
                + "event: delta\r\ndata: {\"text\":\r\ndata: \"  中文  \"}\r\n\r\n"
                + "event: completed\r\ndata: {\"content\":\"  中文  \","
                + "\"processRecord\":" + mapper.writeValueAsString(mapper.readTree(PROCESS)) + "}\r\n\r\n");
        server.createContext("/internal/v1/generation/runs", exchange -> respond(exchange, 200, reply.get()));

        var request = new PythonAgentClient.GenerationRequest(Long.toString(APP), Long.toString(USER), TASK, "html", "prompt");
        var events = new ArrayList<PythonAgentClient.GenerationEvent>();
        client.generate(request, events::add);
        assertThat(events).extracting(PythonAgentClient.GenerationEvent::type)
                .containsExactly("process_reply", "delta", "completed");
        assertThat(events.getFirst().data().path("itemId").asText()).isEqualTo("reply-1");
        assertThat(events.get(1).data().path("text").asText()).isEqualTo("  中文  ");
        assertThat(events.getLast().data().path("processRecord")).isEqualTo(mapper.readTree(PROCESS));
        reply.set("event: delta\ndata: {\"text\":\"unfinished\"}\n\n");
        assertThatThrownBy(() -> client.generate(request, events::add))
                .isInstanceOf(PythonAgentClient.AgentException.class).hasMessageContaining("关闭");
    }

    @Test
    void cancellationCallsOnlyTheTaskScopedPythonEndpointAndRejectsUnknownStatuses() {
        var reply = new AtomicReference<>("pending");
        var request = new AtomicReference<List<String>>();
        server.createContext("/internal/v1/generation/runs/" + TASK + "/cancel", exchange -> {
            request.set(List.of(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("X-Internal-Token")));
            respond(exchange, 200, "{\"status\":\"" + reply.get() + "\"}");
        });
        assertThat(client.cancelGeneration(TASK)).isEqualTo(PythonAgentClient.CancelStatus.PENDING);
        assertThat(request.get()).containsExactly("POST", TOKEN);
        reply.set("stopped");
        assertThat(client.cancelGeneration(TASK)).isEqualTo(PythonAgentClient.CancelStatus.STOPPED);
        reply.set("unknown");
        assertThatThrownBy(() -> client.cancelGeneration(TASK)).isInstanceOf(PythonAgentClient.AgentException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesTheActualHttpConnectionBeforeOrAfterResponseHeaders(boolean headersSent) throws Exception {
        try (var socketServer = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var requestArrived = new CountDownLatch(1);
            var frameArrived = new CountDownLatch(1);
            var peerClosed = callers.submit(() -> {
                try (var socket = socketServer.accept()) {
                    socket.setSoTimeout(5000);
                    var input = socket.getInputStream();
                    var headers = new ByteArrayOutputStream();
                    for (int next; (next = input.read()) != -1; ) {
                        headers.write(next);
                        if (headers.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                            break;
                        }
                    }
                    int length = headers.toString(StandardCharsets.US_ASCII).lines()
                            .filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                            .mapToInt(line -> Integer.parseInt(line.substring("content-length:".length()).trim()))
                            .findFirst().orElseThrow();
                    assertThat(input.readNBytes(length)).hasSize(length);
                    if (headersSent) {
                        byte[] frame = "event: process_reply\ndata: {}\n\n".getBytes(StandardCharsets.US_ASCII);
                        String prefix = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                                + "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(frame.length) + "\r\n";
                        var output = socket.getOutputStream();
                        output.write(prefix.getBytes(StandardCharsets.US_ASCII));
                        output.write(frame);
                        output.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                        output.flush();
                    }
                    requestArrived.countDown();
                    try {
                        assertThat(input.read()).isEqualTo(-1);
                    } catch (SocketException closed) {
                        // Windows 也可能把对端关流报告为连接重置。
                    }
                    return System.nanoTime();
                }
            });

            var rawClient = new PythonAgentClient(new AgentServiceProperties(
                    URI.create("http://127.0.0.1:" + socketServer.getLocalPort()), TOKEN), mapper);
            var request = new PythonAgentClient.GenerationRequest(Long.toString(APP), Long.toString(USER),
                    TASK, "html", "test");
            try (var active = new PythonAgentClient.ActiveRun()) {
                var readerClosed = callers.submit(() -> {
                    assertThatThrownBy(() -> rawClient.generate(request, active, frame -> frameArrived.countDown()))
                            .isInstanceOf(PythonAgentClient.AgentException.class);
                    return System.nanoTime();
                });
                assertThat(requestArrived.await(5, TimeUnit.SECONDS)).isTrue();
                if (headersSent) {
                    assertThat(frameArrived.await(5, TimeUnit.SECONDS)).isTrue();
                }
                long started = System.nanoTime();
                active.close();
                long latestClose = Math.max(readerClosed.get(1, TimeUnit.SECONDS),
                        peerClosed.get(1, TimeUnit.SECONDS));
                assertThat(latestClose - started).isBetween(0L, TimeUnit.SECONDS.toNanos(1));
            }
        }
    }

    private static void respond(HttpExchange exchange, int status, String content) throws IOException {
        try (exchange) {
            byte[] body = content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
