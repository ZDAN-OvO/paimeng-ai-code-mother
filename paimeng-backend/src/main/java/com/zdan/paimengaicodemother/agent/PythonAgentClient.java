package com.zdan.paimengaicodemother.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.dto.chathistory.ChatHistoryQueryRequest;
import com.zdan.paimengaicodemother.model.entity.ChatHistory;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.utils.SensitiveImageReferences;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
@EnableConfigurationProperties(AgentServiceProperties.class)
public class PythonAgentClient {
    private static final Duration INPUT_VALIDATION_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final DateTimeFormatter HISTORY_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss");

    private final AgentServiceProperties properties;
    private final ObjectMapper mapper;
    private final ObjectReader strictJson;
    private final SensitiveImageReferences sensitiveImages;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public PythonAgentClient(AgentServiceProperties properties, ObjectMapper mapper) {
        this(properties, mapper, new ChatImageProperties("", 900));
    }

    @Autowired
    public PythonAgentClient(AgentServiceProperties properties, ObjectMapper mapper, ChatImageProperties images) {
        this.properties = properties;
        this.mapper = mapper;
        this.strictJson = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        this.sensitiveImages = new SensitiveImageReferences(images.privateBucket());
    }

    public AgentMemory.Mode memoryMode() {
        return properties.memoryMode();
    }

    public void validateInput(String message) {
        JsonNode result;
        try {
            var response = send(withBody(request("input/validate", INPUT_VALIDATION_TIMEOUT), "POST",
                    Map.of("message", message)));
            if (response.statusCode() != 200) {
                throw validationUnavailable();
            }
            result = strictJson.readTree(response.body());
        } catch (AgentException | IOException error) {
            throw validationUnavailable();
        }
        if (result == null || !result.isObject() || !result.path("valid").isBoolean()) {
            throw validationUnavailable();
        }
        if (result.path("valid").booleanValue()) {
            if (result.size() != 1) {
                throw validationUnavailable();
            }
            return;
        }
        if (result.size() != 2 || !result.path("code").isTextual()) {
            throw validationUnavailable();
        }
        String reason = switch (result.path("code").textValue()) {
            case "TOO_LONG" -> "输入内容过长，不要超过 1000 字";
            case "EMPTY" -> "输入内容不能为空";
            case "UNSAFE" -> "输入包含不当内容，请修改后重试";
            case "INVALID_TEXT" -> "请填写有效指令或上传图片";
            default -> throw validationUnavailable();
        };
        throw new BusinessException(ErrorCode.PARAMS_ERROR, reason);
    }

    private static BusinessException validationUnavailable() {
        return new BusinessException(ErrorCode.OPERATION_ERROR, "暂时无法校验输入，请稍后重试");
    }

    public String route(String initPrompt) {
        return json("routing/code-gen-type", "POST", Map.of("initPrompt", initPrompt), JsonNode.class)
                .path("codeGenType").asText();
    }

    public HistoryPage appHistory(long appId, int pageSize, LocalDateTime time, Long lastId) {
        return appHistory(appId, pageSize, time, lastId, REQUEST_TIMEOUT);
    }

    public boolean hasHistory(long appId) {
        return !appHistory(appId, 1, null, null, Duration.ofSeconds(2)).records().isEmpty();
    }

    private HistoryPage appHistory(long appId, int pageSize, LocalDateTime time, Long lastId, Duration timeout) {
        var query = UriComponentsBuilder.fromPath(appPath(appId) + "/messages").queryParam("pageSize", pageSize);
        if (time != null) {
            query.queryParam("lastCreateTime", time.format(HISTORY_TIME));
        }
        if (lastId != null) {
            query.queryParam("lastId", lastId);
        }
        return exchange(request(query.build().toUriString(), timeout).GET().build(), HistoryPage.class);
    }

    public HistoryPage adminHistory(ChatHistoryQueryRequest query) {
        ObjectNode body = mapper.valueToTree(query);
        if (query.getLastCreateTime() != null) {
            body.put("lastCreateTime", query.getLastCreateTime().format(HISTORY_TIME));
        }
        if (query.getSortField() == null || query.getSortField().isBlank()) {
            body.remove("sortField");
        }
        if (body.has("sortField") && "ascend".equals(query.getSortOrder())) {
            body.put("sortOrder", "ascend");
        } else {
            body.put("sortOrder", "descend");
        }
        if (query.getMessageType() == null || query.getMessageType().isBlank()) {
            body.remove("messageType");
        } else {
            body.put("messageType", query.getMessageType().stripTrailing().toLowerCase(java.util.Locale.ROOT));
        }
        return json("admin/messages/page", "POST", body, HistoryPage.class);
    }

    public JsonNode processStepDetail(long appId, long messageId, String stepId) {
        String path = UriComponentsBuilder.newInstance()
                .path(appPath(appId)).pathSegment("messages", "{messageId}", "process-steps", "{stepId}")
                .encode().buildAndExpand(messageId, stepId).toUriString();
        return json(path, "GET", null, JsonNode.class);
    }

    public void deleteHistory(long appId) {
        json(appPath(appId) + "/history", "DELETE", null, Void.class);
    }

    public boolean registerFailedGeneration(long appId, String taskId, String userId, String message) {
        return registerFailedGeneration(appId, taskId, userId, message, List.of());
    }

    public boolean registerFailedGeneration(long appId, String taskId, String userId, String message,
                                            List<ChatImageVO> attachments) {
        var body = mapper.createObjectNode().put("taskId", taskId).put("userId", userId)
                .put("messageType", "user").put("message", message);
        if (!attachments.isEmpty()) {
            body.set("attachments", mapper.valueToTree(attachments));
        }
        var response = send(withBody(request(appPath(appId) + "/messages", REQUEST_TIMEOUT), "POST", body));
        if (response.statusCode() == 422 && rejectedHistoryInput(response.body())) {
            return false;
        }
        requireSuccess(response.statusCode(), response.body());
        return true;
    }

    private boolean rejectedHistoryInput(byte[] body) {
        try {
            JsonNode error = strictJson.readTree(body);
            if (error == null || !error.isObject() || error.size() != 1) {
                return false;
            }
            JsonNode detail = error.path("detail");
            return detail.isObject() && detail.size() == 1 && "INVALID_INPUT".equals(detail.path("code").textValue());
        } catch (IOException ignored) {
            return false;
        }
    }

    public void commitResult(long appId, CommitResult result) {
        // Python 的历史接口沿用原有契约，终态事件标识由 Java 持久化和发送。
        ObjectNode payload = mapper.valueToTree(result);
        payload.remove("eventId");
        json(appPath(appId) + "/messages/commit-result", "POST", payload, Void.class);
    }

    public CancelStatus cancelGeneration(String taskId) {
        var request = request("generation/runs/" + taskId + "/cancel", CANCEL_TIMEOUT);
        return switch (exchange(withBody(request, "POST", null), JsonNode.class).path("status").asText()) {
            case "stopped" -> CancelStatus.STOPPED;
            case "pending" -> CancelStatus.PENDING;
            default -> throw new AgentException("Python 返回未知取消状态", null);
        };
    }

    public void generate(GenerationRequest body, Consumer<GenerationEvent> consumer) {
        try (var run = new ActiveRun()) {
            generate(body, run, consumer);
        }
    }

    public void generate(GenerationRequest body, ActiveRun run, Consumer<GenerationEvent> consumer) {
        var request = request("generation/runs", REQUEST_TIMEOUT).header("Accept", "text/event-stream");
        try {
            var pending = run.start(http, withBody(request, "POST", body));
            var response = pending.get();
            requireSuccess(response.statusCode(), null);
            try (var lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                readEvents(lines, consumer);
            }
        } catch (IOException | ExecutionException | CancellationException error) {
            throw new AgentException("读取生成事件失败", error);
        } catch (InterruptedException error) {
            run.close();
            Thread.currentThread().interrupt();
            throw new AgentException("读取生成事件被中断", error);
        }
    }

    public enum CancelStatus {
        STOPPED, PENDING
    }

    public static final class ActiveRun implements AutoCloseable {
        private CompletableFuture<HttpResponse<InputStream>> pending;
        private InputStream stream;
        private boolean closed;

        private synchronized CompletableFuture<HttpResponse<InputStream>> start(HttpClient http, HttpRequest request) {
            if (closed) {
                throw new CancellationException();
            }
            pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            pending.thenAccept(response -> attachStream(response.body()));
            return pending;
        }

        private void attachStream(InputStream body) {
            synchronized (this) {
                if (!closed) {
                    stream = body;
                    return;
                }
            }
            closeStream(body);
        }

        @Override
        public void close() {
            CompletableFuture<?> request;
            InputStream body;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                request = pending;
                body = stream;
            }
            if (request != null) {
                request.cancel(true);
            }
            closeStream(body);
        }

        private static void closeStream(InputStream body) {
            if (body != null) {
                try {
                    body.close();
                } catch (IOException ignored) {
                    // 连接关闭失败时，数据库仍保留取消意图，Python 停止确认由恢复器重试。
                }
            }
        }
    }

    private void readEvents(BufferedReader lines, Consumer<GenerationEvent> consumer) throws IOException {
        String type = null;
        var data = new StringBuilder();
        var pendingDelta = new StringBuilder();
        for (String line; (line = lines.readLine()) != null; ) {
            if (line.isEmpty()) {
                if (type != null && !data.isEmpty()) {
                    JsonNode event = readEvent(data);
                    boolean terminal = type.equals("completed") || type.equals("failed") || type.equals("cancelled");
                    if (type.equals("delta")) {
                        String text = event.path("text").asText();
                        // 含 ASCII 的片段可能携带跨帧 URL。等摘要完成后再脱敏输出。
                        if (!pendingDelta.isEmpty() || text.chars().anyMatch(c -> c >= '!' && c <= '~')) {
                            pendingDelta.append(text);
                        } else {
                            consumer.accept(new GenerationEvent(type, sensitiveImages.redact(event)));
                        }
                    } else {
                        if (terminal) {
                            emitPendingDelta(consumer, pendingDelta);
                        }
                        consumer.accept(new GenerationEvent(sensitiveImages.redact(type), sensitiveImages.redact(event)));
                    }
                    if (terminal) {
                        return;
                    }
                }
                type = null;
                data.setLength(0);
            } else if (line.startsWith("event:")) {
                type = sseValue(line, 6);
            } else if (line.startsWith("data:")) {
                if (!data.isEmpty()) {
                    data.append('\n');
                }
                data.append(sseValue(line, 5));
            }
        }
        emitPendingDelta(consumer, pendingDelta);
        throw new AgentException("生成连接在结果事件前关闭", null);
    }

    private JsonNode readEvent(StringBuilder data) {
        try {
            return mapper.readTree(data.toString());
        } catch (JsonProcessingException error) {
            throw new AgentException("生成事件格式无效", null);
        }
    }

    private void emitPendingDelta(Consumer<GenerationEvent> consumer, StringBuilder pending) {
        if (!pending.isEmpty()) {
            consumer.accept(new GenerationEvent("delta",
                    mapper.createObjectNode().put("text", sensitiveImages.redact(pending.toString()))));
            pending.setLength(0);
        }
    }


    private static String sseValue(String line, int from) {
        if (line.length() > from && line.charAt(from) == ' ') {
            from++;
        }
        return line.substring(from);
    }

    private <T> T json(String path, String method, Object body, Class<T> resultType) {
        return exchange(withBody(request(path, REQUEST_TIMEOUT), method, body), resultType);
    }

    private <T> T exchange(HttpRequest request, Class<T> resultType) {
        var response = send(request);
        requireSuccess(response.statusCode(), response.body());
        try {
            return resultType == Void.class ? null : mapper.readValue(response.body(), resultType);
        } catch (IOException error) {
            throw new AgentException("Python 内部请求失败", error);
        }
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            // 请求期限覆盖完整响应体，防止历史复查持续占用准入锁。
            return pending.get(request.timeout().orElse(REQUEST_TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            throw new AgentException("Python 内部请求失败", error);
        } catch (TimeoutException error) {
            pending.cancel(true);
            throw new AgentException("Python 内部请求超时", error);
        } catch (InterruptedException error) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new AgentException("Python 内部请求被中断", error);
        }
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        var uri = URI.create(properties.baseUrl().toString().replaceFirst("/+$", "") + "/internal/v1/" + path);
        return HttpRequest.newBuilder(uri).header("X-Internal-Token", properties.internalToken()).timeout(timeout);
    }

    private HttpRequest withBody(HttpRequest.Builder request, String method, Object body) {
        try {
            if (body == null) {
                return request.method(method, HttpRequest.BodyPublishers.noBody()).build();
            }
            return request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
        } catch (IOException e) {
            throw new AgentException("Python 内部请求序列化失败", e);
        }
    }

    private static String appPath(long appId) {
        return "apps/" + appId;
    }

    private void requireSuccess(int status, byte[] body) {
        if (status >= 200 && status < 300) {
            return;
        }
        boolean missingGenerationUser = false;
        if (status == 404 && body != null) {
            try {
                JsonNode error = mapper.readTree(body);
                missingGenerationUser = error != null && "生成任务对应的用户消息不存在".equals(error.path("detail").asText());
            } catch (IOException ignored) {
                // 普通 404 保留为错误，不据此补写历史。
            }
        }
        throw new AgentException(status, missingGenerationUser);
    }

    public record HistoryPage(List<ChatHistory> records, long totalRow) {
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record GenerationRequest(String appId, String userId, String taskId, String codeGenType, String message,
                                    List<ChatImageVO> attachments, String executionToken,
                                    AgentMemory.Snapshot memory, String workspaceMode) {
        public GenerationRequest(String appId, String userId, String taskId, String codeGenType, String message,
                                 List<ChatImageVO> attachments, String executionToken, AgentMemory.Snapshot memory) {
            this(appId, userId, taskId, codeGenType, message, attachments, executionToken, memory, null);
        }
        public GenerationRequest(String appId, String userId, String taskId, String codeGenType, String message,
                                 List<ChatImageVO> attachments, String executionToken) {
            this(appId, userId, taskId, codeGenType, message, attachments, executionToken, null);
        }

        public GenerationRequest(String appId, String userId, String taskId, String codeGenType, String message) {
            this(appId, userId, taskId, codeGenType, message, List.of(), null, null);
        }
    }

    public record GenerationEvent(String type, JsonNode data) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CommitResult(String taskId, String status, String content, JsonNode buildResult, JsonNode processRecord,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String eventId) {
        public CommitResult(String taskId, String status, String content, JsonNode buildResult, JsonNode processRecord) {
            this(taskId, status, content, buildResult, processRecord, null);
        }
    }

    public static class AgentException extends RuntimeException {
        private final int status;

        private final boolean missingGenerationUser;

        AgentException(int status, boolean missingGenerationUser) {
            super("Python 内部接口返回 HTTP " + status);
            this.status = status;
            this.missingGenerationUser = missingGenerationUser;
        }

        AgentException(String message, Throwable cause) {
            super(message, cause);
            this.status = 0;
            this.missingGenerationUser = false;
        }

        public boolean missingGenerationUser() {
            return missingGenerationUser;
        }

        public int status() {
            return status;
        }
    }
}
