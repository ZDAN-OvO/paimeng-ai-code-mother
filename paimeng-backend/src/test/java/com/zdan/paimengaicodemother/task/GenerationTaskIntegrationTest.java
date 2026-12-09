package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zdan.paimengaicodemother.agent.AgentMemory.Change;
import com.zdan.paimengaicodemother.agent.AgentMemory.Mode;
import com.zdan.paimengaicodemother.agent.AgentMemory.Operation;
import com.zdan.paimengaicodemother.agent.AgentMemory.Region;
import com.zdan.paimengaicodemother.agent.AgentMemory.Stage;
import com.zdan.paimengaicodemother.agent.AgentServiceProperties;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.config.JsonConfig;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.controller.AppController;
import com.zdan.paimengaicodemother.controller.ChatHistoryController;
import com.zdan.paimengaicodemother.controller.ChatImageController;
import com.zdan.paimengaicodemother.controller.InternalChatImageController;
import com.zdan.paimengaicodemother.controller.StaticResourceController;
import com.zdan.paimengaicodemother.controller.UserController;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.cutover.WriteAdmissionAspect;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.GlobalExceptionHandler;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.ratelimiter.aspect.RateLimitAspect;
import com.zdan.paimengaicodemother.service.UserProfileMemoryService;
import com.zdan.paimengaicodemother.service.AppService;
import com.zdan.paimengaicodemother.service.ChatImageService;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.service.impl.AppServiceImpl;
import com.zdan.paimengaicodemother.service.impl.ChatHistoryServiceImpl;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.service.ProjectDownloadService;
import com.zdan.paimengaicodemother.service.UserService;
import io.lettuce.core.RedisURI;
import java.io.IOException;
import java.io.Serializable;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.hamcrest.Matchers.containsString;
import static com.zdan.paimengaicodemother.task.ProcessDetailBudgetTest.audit;
import static com.zdan.paimengaicodemother.task.ProcessDetailBudgetTest.build;

@EnabledIfEnvironmentVariable(named = "PG_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
@EnabledIfEnvironmentVariable(named = "TASK_REDIS_URL", matches = "rediss?://.+/2")
class GenerationTaskIntegrationTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String BODY = "第一行\n第二行";
    private static final String OLD = "<p>旧预览</p>";
    private static final String NEW = "<p>新预览</p>";
    private static final Crash CRASH = new Crash();
    private static final String STARTED = "2026-11-25T12:31:58Z";
    private static final String FINISHED = "2026-11-25T12:32:00Z";
    private static final String SIGNED = "https://private.example.invalid/image?q-signature=fake";

    @TempDir
    Path root;

    private final ObjectMapper mapper = new JsonConfig().jacksonObjectMapper(new Jackson2ObjectMapperBuilder());
    private final String prefix = "java-task-integration:" + UUID.randomUUID() + ":";
    private final long user = ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE - 100L);
    private final long app = user + 1;
    private final AtomicReference<CrashPoint> crash = new AtomicReference<>();
    private final AtomicInteger runs = new AtomicInteger();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger cancellationRequests = new AtomicInteger();
    private final AtomicInteger verificationRequests = new AtomicInteger();
    private final AtomicBoolean dropCancellationNotice = new AtomicBoolean();
    private final AtomicReference<Supplier<String>> cancelScript = new AtomicReference<>(() -> "stopped");
    private final AtomicReference<Runnable> beforeTerminalPublication = new AtomicReference<>(() -> { });
    private final AtomicReference<Runnable> afterTerminalPublication = new AtomicReference<>(() -> { });
    private final AtomicReference<Runnable> afterGeneration = new AtomicReference<>(() -> { });
    private final AtomicInteger registrationRequests = new AtomicInteger();
    private final AtomicReference<String> registrationError = new AtomicReference<>();
    private final AtomicBoolean skipGenerationRegistration = new AtomicBoolean();
    private final AtomicReference<Consumer<String>> beforeValidation = new AtomicReference<>(message -> { });
    private final AtomicInteger forcedCommitStatus = new AtomicInteger();
    private final AtomicInteger forcedDeleteStatus = new AtomicInteger();
    private final AtomicReference<Runnable> deleteHistoryHook = new AtomicReference<>(() -> { });
    private final AtomicReference<Runnable> getHistoryHook = new AtomicReference<>(() -> { });
    private final Map<String, JsonNode> registeredAttachments = new ConcurrentHashMap<>();
    private final Map<String, String> registered = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> committed = new ConcurrentHashMap<>();
    private final AtomicReference<Mode> memoryMode = new AtomicReference<>(Mode.LEGACY);
    private final AtomicReference<RunScript> runScript = new AtomicReference<>(this::completeNormally);
    private final List<GenerationTaskCoordinator> coordinators = new ArrayList<>();
    private final CosManager cos = mock(CosManager.class);
    private HikariDataSource db;
    private JdbcTemplate jdbc;
    private LettuceConnectionFactory redisConnection;
    private StringRedisTemplate redis;
    private WriteBarrier writeBarrier;
    private final RedisScript<String> barrierScript =
            RedisScript.of(new ClassPathResource("cutover/write-barrier.lua"), String.class);
    private HttpServer server;
    private ExecutorService httpWorkers;
    private WorkspaceProperties workspace;
    private TaskEventStreamService events;
    private GenerationTaskStore store;
    private FaultyWorkspace manager;
    private PythonAgentClient agent;

    @BeforeEach
    void prepare() throws IOException {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(System.getenv("PG_TEST_JDBC_URL"));
        config.setUsername(System.getenv("PG_TEST_USERNAME"));
        config.setPassword(System.getenv("PG_TEST_PASSWORD"));
        config.setMaximumPoolSize(5);
        db = new HikariDataSource(config);
        jdbc = new JdbcTemplate(db);
        addApp(app);

        TaskRedisConfig redisConfig = new TaskRedisConfig();
        redisConnection = redisConfig.taskRedisConnectionFactory(System.getenv("TASK_REDIS_URL"));
        redisConnection.afterPropertiesSet();
        redis = redisConfig.taskRedisTemplate(redisConnection);
        redis.afterPropertiesSet();
        writeBarrier = new WriteBarrier(redis, prefix + "barrier");
        assertThat(barrierCommand("init", UUID.randomUUID().toString())).isEqualTo("ok");
        events = new TaskEventStreamService(redis, mapper, prefix, Duration.ofSeconds(6)) {
            @Override
            void publishCancellation(UUID id) {
                if (!dropCancellationNotice.get()) {
                    super.publishCancellation(id);
                }
            }

            @Override
            void appendPersistedTerminal(GenerationTask task, Object payload) {
                beforeTerminalPublication.get().run();
                if (task.status() == GenerationTask.Status.CANCELLED) {
                    crashAt(CrashPoint.AFTER_CANCEL_TERMINAL);
                }
                super.appendPersistedTerminal(task, payload);
                afterTerminalPublication.get().run();
                if (task.status() == GenerationTask.Status.CANCELLED) {
                    crashAt(CrashPoint.AFTER_CANCEL_EVENT);
                }
            }
        };

        workspace = new WorkspaceProperties(root.toString(), "code_output", "code_staging", "code_deploy", "screenshots");
        manager = new FaultyWorkspace(workspace);
        store = new GenerationTaskStore(db);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpWorkers);
        server.createContext("/internal/v1/input/validate", exchange -> {
            try (exchange) {
                String message = mapper.readTree(exchange.getRequestBody()).path("message").textValue();
                int status = 200;
                String body = "{\"valid\":true}";
                if ("预检不可用".equals(message)) {
                    status = 503;
                    body = "{}";
                } else if (message.length() > 1000) {
                    body = "{\"valid\":false,\"code\":\"TOO_LONG\"}";
                }
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.createContext("/internal/v1/generation/runs", this::generate);
        server.createContext("/internal/v1/apps/", this::history);
        server.start();
        agent = new PythonAgentClient(new AgentServiceProperties(URI.create("http://127.0.0.1:"
                + server.getAddress().getPort()), "test-token"), mapper) {
            @Override
            public void validateInput(String message) {
                beforeValidation.get().accept(message);
                super.validateInput(message);
            }

            @Override
            public Mode memoryMode() {
                return memoryMode.get();
            }

            @Override
            public void generate(GenerationRequest request, ActiveRun run, Consumer<GenerationEvent> output) {
                try {
                    super.generate(request, run, output);
                } finally {
                    afterGeneration.get().run();
                }
            }

            @Override
            public void commitResult(long appId, CommitResult result) {
                crashAt(CrashPoint.BEFORE_HISTORY);
                super.commitResult(appId, result);
                crashAt(CrashPoint.AFTER_HISTORY);
            }
        };
    }

    @Test
    void directWriterSurvivesTerminalAndRedisExpiryUntilPythonConfirmsExit() throws Exception {
        var files = new WorkspaceFiles(new com.zdan.paimengaicodemother.config.ChatImageProperties("", 900));
        var runner = new GenerationTaskCoordinator(store, events, manager, mock(GenerationRateLimitService.class),
                agent, mapper, writeBarrier, cos, files);
        coordinators.add(runner);
        var observed = new AtomicReference<JsonNode>();
        cancelScript.set(() -> "pending");
        runScript.set((exchange, body) -> {
            observed.set(body);
            Files.writeString(manager.directPaths(app, "html").current().resolve("index.html"), NEW);
            startEvents(exchange);
            send(exchange, "failed", Map.of("code", "GENERATION_FAILED", "message", "模型调用中断"));
        });
        UUID id = runner.submit(app, "固定目录", "direct-pending", user).taskId();
        await().atMost(WAIT).until(() -> store.terminalDelivered(id));
        assertThat(observed.get().path("workspaceMode").asText()).isEqualTo("direct");
        assertThat(store.byId(id).writerPending()).isTrue();
        assertThat(store.byId(id).paths().staging()).isNull();
        assertThat(store.byId(id).paths().backup()).isNull();
        assertThat(store.byId(id).paths().current().resolve("index.html")).hasContent(NEW);
        assertThat(workspace.getCodeStagingRootDir()).doesNotExist();
        assertThat(mapper.readTree(store.byId(id).commitPayload()).path("eventId").asText()).isEqualTo(id.toString());
        assertThat(runner.submit(app, "", "direct-pending", user).reused()).isTrue();
        assertThat(runner.submit(app, "继续", "direct-next", user).code()).isEqualTo("WRITER_PENDING");
        assertThatThrownBy(() -> runner.authorizeExecution(app, id, observed.get().path("executionToken").asText()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> runner.deleteApp(app)).isInstanceOf(BusinessException.class);
        redis.delete(redis.keys(prefix + "stream:" + id + "*"));

        var restarted = new GenerationTaskCoordinator(store, events, manager, mock(GenerationRateLimitService.class),
                agent, mapper, writeBarrier, cos, files);
        coordinators.add(restarted);
        restarted.runOrRecover(id, app);
        assertThat(events.available(id)).isFalse();
        assertThat(store.pending()).contains(new GenerationTaskStore.RecoveryTask(id, app));
        assertThat(store.byId(id).writerPending()).isTrue();
        cancelScript.set(() -> "stopped");
        restarted.runOrRecover(id, app);
        assertThat(store.byId(id).writerPending()).isFalse();
        assertThat(store.pending()).doesNotContain(new GenerationTaskStore.RecoveryTask(id, app));
        assertThat(events.available(id)).isFalse();
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void directCancellationRetriesOnePersistedEventAndKeepsTheWorkspaceUntilWriterExit() throws Exception {
        UUID id = UUID.randomUUID();
        var paths = manager.directPaths(app, "html");
        var task = GenerationTask.direct(id, app, user, "direct-cancel", "html", "停止生成", paths);
        var lease = events.acquire(app, id);
        assertThat(lease).isNotNull();
        store.ownDelivery(app, session -> {
            session.create(task, List.of(), () -> { }, Mode.LEGACY);
            session.startDirectWriter(id, lease.token());
            assertThat(session.requestCancel(id)).isTrue();
        });
        Files.createDirectories(paths.current());
        Files.writeString(paths.current().resolve("index.html"), NEW);
        cancelScript.set(() -> "pending");
        crash.set(CrashPoint.AFTER_CANCEL_EVENT);

        var beforeRestart = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> beforeRestart.runOrRecover(id, app)).isSameAs(CRASH);
        beforeRestart.shutdown();
        var interrupted = store.byId(id);
        assertThat(interrupted.status()).isEqualTo(GenerationTask.Status.CANCELLED);
        assertThat(interrupted.writerPending()).isTrue();
        assertThat(store.terminalDelivered(id)).isFalse();
        String originalCursor = events.terminalId(id);
        assertThat(originalCursor).isNotNull();
        assertThat(mapper.readTree(interrupted.commitPayload()).path("eventId").asText()).isEqualTo(id.toString());
        assertThat(jdbc.queryForObject("SELECT event_id FROM generation_terminal_event WHERE task_id = ?",
                UUID.class, id)).isEqualTo(id);

        var restarted = coordinator(mock(GenerationRateLimitService.class));
        restarted.runOrRecover(id, app);
        assertThat(store.terminalDelivered(id)).isTrue();
        assertThat(events.terminalId(id)).isEqualTo(originalCursor);
        assertThat(events.read(id, "0-0")).filteredOn(event -> "cancelled".equals(event.getValue().get("event")))
                .hasSize(1);
        assertThat(restarted.submit(app, "继续", "while-stopping", user).code()).isEqualTo("WRITER_PENDING");
        assertThat(cleaned(id)).isFalse();

        cancelScript.set(() -> "stopped");
        restarted.runOrRecover(id, app);
        assertThat(store.byId(id).writerPending()).isFalse();
        assertThat(cleaned(id)).isTrue();
        assertThat(paths.current().resolve("index.html")).hasContent(NEW);
        assertThat(workspace.getCodeStagingRootDir()).doesNotExist();
        assertThat(committed).hasSize(1);
        assertThat(runs.get()).isZero();
    }

    @Test
    void directChatOnlySucceedsWithLegacyMemoryAndAnUnchangedWorkspace() throws Exception {
        var engine = new GenerationTaskCoordinator(store, events, manager, mock(GenerationRateLimitService.class),
                agent, mapper, writeBarrier, cos,
                new WorkspaceFiles(new com.zdan.paimengaicodemother.config.ChatImageProperties("", 900)));
        coordinators.add(engine);
        runScript.set((exchange, request) -> {
            assertThat(request.has("memory")).isFalse();
            startEvents(exchange);
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true));
        });
        UUID id = engine.submit(app, "解释版本", "direct-chat-only", user).taskId();
        await().atMost(WAIT).until(() -> store.terminalDelivered(id));
        assertThat(store.byId(id).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        assertThat(store.byId(id).chatOnly()).isTrue();
        assertThat(workspace.getCodeStagingRootDir()).doesNotExist();
    }

    @Test
    void directValidationRejectsOldBuildAndPublishesOnlyReauthorizedReferencedImages() throws Exception {
        long imageId = user + 10;
        String privateKey = insertImage(imageId, app);
        String publicKey = privateKey.replace("chat-attachments/", "public-assets/");
        String url = "https://public.example.invalid/" + publicKey;
        when(cos.publicUrl(publicKey)).thenReturn(url);
        var engine = new GenerationTaskCoordinator(store, events, manager, mock(GenerationRateLimitService.class),
                agent, mapper, writeBarrier, cos,
                new WorkspaceFiles(new com.zdan.paimengaicodemother.config.ChatImageProperties("", 900)));
        coordinators.add(engine);
        Path project = manager.directPaths(app, "html").current();
        runScript.set((exchange, body) -> {
            UUID id = UUID.fromString(body.path("taskId").asText());
            String token = body.path("executionToken").asText();
            assertThat(engine.reserveImage(app, id, imageId, token)).isEqualTo(url);
            Files.writeString(project.resolve("index.html"), "<img src=\"" + url + "\">");
            startEvents(exchange);
            send(exchange, "failed", Map.of("code", "GENERATION_FAILED", "message", "模型调用中断"));
        });
        UUID failedId = engine.submit(app, "使用图片", "direct-image-failed", user).taskId();
        await().atMost(WAIT).until(() -> cleaned(failedId));
        var failed = store.byId(failedId);
        assertThat(failed.status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(failed.imageAssetReservations()).extracting(ImageAssetReservation::publicUrl).containsExactly(url);
        assertThat(published(imageId)).isFalse();
        assertThat(project.resolve("index.html")).hasContent("<img src=\"" + url + "\">");

        var internal = MockMvcBuilders.standaloneSetup(new InternalChatImageController(engine,
                new AgentServiceProperties(URI.create("http://localhost"), "test-token"))).build();
        var callbackFailure = new AtomicReference<Throwable>();
        runScript.set((exchange, body) -> {
            UUID id = UUID.fromString(body.path("taskId").asText());
            String token = body.path("executionToken").asText();
            String endpoint = "/internal/v1/apps/" + app + "/tasks/" + id + "/workspace/";
            try {
                var authorized = Map.of("executionToken", token);
                internal.perform(post(endpoint + "assets/preflight").contentType(MediaType.APPLICATION_JSON)
                                .content(mapper.writeValueAsString(authorized)))
                        .andExpect(status().isUnauthorized());
                internal.perform(post(endpoint + "assets/preflight").contentType(MediaType.APPLICATION_JSON)
                                .header("X-Internal-Token", "test-token").content(mapper.writeValueAsString(authorized)))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.message").value(containsString("重新预留")));
                assertThat(engine.reserveImage(app, id, imageId, token)).isEqualTo(url);
                engine.startValidation(app, id, token, "old");
                engine.preflightAssets(app, id, token);
                String tree = WorkspaceGitFixture.commit(project, "已确认素材");
                engine.startValidation(app, id, token, "new");
                assertThatThrownBy(() -> engine.completeValidation(app, id, token, "old", tree, null))
                        .isInstanceOf(WorkspaceConflict.class);
                assertThatThrownBy(() -> engine.startValidation(app, id, token, "old")).isInstanceOf(WorkspaceConflict.class);
                engine.completeValidation(app, id, token, "new", tree, null);
                engine.completeValidation(app, id, token, "new", tree, null);
                // 验证完成后恢复了同一文件的草稿，结算仍以已验证版本读取素材。
                Files.writeString(project.resolve("index.html"), "<p>尚未完成的改动</p>");
            } catch (Throwable error) {
                callbackFailure.set(error);
                throw new IOException(error);
            }
            startEvents(exchange);
            send(exchange, "completed", Map.of("content", BODY));
        });
        UUID id = engine.submit(app, "确认既有图片", "direct-validation", user).taskId();
        await().atMost(WAIT).until(() -> store.terminalDelivered(id));
        assertThat(callbackFailure.get()).isNull();
        assertThat(store.byId(id).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        assertThat(store.byId(id).assetPublishManifest()).extracting(ImageAssetReservation::imageId).containsExactly(imageId);
        assertThat(published(imageId)).isTrue();
        verify(cos).copyToPublic(privateKey, publicKey);
        assertThat(store.byId(id).paths().current().resolve("index.html")).hasContent("<p>尚未完成的改动</p>");
    }

    @Test
    void initWithoutExplicitImagesInheritsTheAppSnapshotAndSendsOnlyStableAttachments() throws Exception {
        long imageId = user + 10;
        String key = insertImage(imageId, app);
        jdbc.update("UPDATE app SET init_image_ids = CAST(? AS jsonb) WHERE id = ?",
                mapper.writeValueAsString(List.of(imageId)), app);
        assertThat(store.app(app).getInitImageIds()).containsExactly(imageId);
        var request = new AtomicReference<JsonNode>();
        runScript.set((exchange, body) -> {
            request.set(body);
            completeNormally(exchange, body);
        });
        var quota = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(quota);
        var submission = coordinator.submit(app, "参考图", "init:" + app, user, List.of());
        await().atMost(WAIT).until(() -> store.byId(submission.taskId()).status() == GenerationTask.Status.SUCCEEDED);
        JsonNode attachment = request.get().at("/attachments/0");
        assertThat(attachment.path("id").textValue()).isEqualTo(Long.toString(imageId));
        assertThat(attachment.path("url").textValue()).isEqualTo(ChatImageVO.contentUrl(imageId));
        assertThat(attachment.size()).isEqualTo(6);
        assertThat(request.get().path("executionToken").asText()).isNotBlank();
        assertThat(request.get().toString()).doesNotContain(key, "inputImageUrl");
        assertThat(jdbc.queryForObject("""
                SELECT jsonb_typeof(image_attachments->0->'id') FROM generation_task WHERE task_id = ?
                """, String.class, submission.taskId())).isEqualTo("string");
        assertThat(coordinator.submit(app, "", "init:" + app, user, null).reused()).isTrue();
        verify(quota).acquire();
    }

    @Test
    void rejectedBindingAndFailedTaskInsertRollBackBeforeAValidImageOnlyRetry() {
        long free = user + 10;
        long elsewhere = user + 11;
        long otherApp = app + 1;
        addApp(otherApp);
        insertImage(free, null);
        insertImage(elsewhere, otherApp);
        var quota = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(quota);
        assertThatThrownBy(() -> coordinator.submit(app, "", "new", user, List.of(free, elsewhere)))
                .isInstanceOf(BusinessException.class);
        assertThat(boundApp(free)).isNull();
        assertThat(store.activeOrRecent(app)).isNull();
        verifyNoInteractions(quota);

        GenerationTask existing = seedTask();
        assertThatThrownBy(() -> store.admission(app, session -> {
            session.create(existing, List.of(free), quota::acquire);
            return null;
        })).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(boundApp(free)).isNull();
        verifyNoInteractions(quota);
        jdbc.update("UPDATE generation_task SET status = 'FAILED', cleaned_at = clock_timestamp() WHERE task_id = ?",
                existing.id());
        assertThat(coordinator.submit(app, "", "init:" + app, user, null).code()).isEqualTo("TASK_EXISTS");

        var submission = coordinator.submit(app, "", "new", user, List.of(free, free));
        await().atMost(WAIT).until(() -> store.byId(submission.taskId()).status() == GenerationTask.Status.SUCCEEDED);
        var successful = store.byId(submission.taskId());
        assertThat(successful.message()).isEqualTo(ChatImageService.IMAGE_ONLY_PROMPT);
        assertThat(successful.imageAttachments()).extracting(ChatImageVO::id).containsExactly(free);
        assertThat(boundApp(free)).isEqualTo(app);
        assertThat(boundApp(elsewhere)).isEqualTo(otherApp);
        verify(quota).acquire();
    }

    @Test
    void cancellationReleasesTheAppWhileTheGenerationQuotaAndImageUploadLimitStaySeparate() throws Exception {
        addApp(app + 1);
        var working = new CountDownLatch(1);
        var releaseGeneration = new CountDownLatch(1);
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "process_reply", Map.of("itemId", "reply-quota", "text", "生成中"));
            working.countDown();
            waitFor(releaseGeneration);
        });
        var users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(user).build());
        var imageService = mock(ChatImageService.class);
        long imageId = user + 10;
        when(imageService.upload(eq(user), any())).thenReturn(new ChatImageVO(imageId,
                ChatImageVO.contentUrl(imageId), "image/png", 75, 2, 2));
        RedisURI uri = RedisURI.create(System.getenv("TASK_REDIS_URL"));
        Config config = new Config();
        var connection = config.useSingleServer().setAddress((uri.isSsl() ? "rediss://" : "redis://")
                + uri.getHost() + ":" + uri.getPort()).setDatabase(uri.getDatabase())
                .setConnectionMinimumIdleSize(1).setSubscriptionConnectionMinimumIdleSize(1);
        if (uri.getPassword() != null) {
            connection.setPassword(new String(uri.getPassword()));
        }
        var limiter = Redisson.create(config);
        try {
            var aspect = new RateLimitAspect(limiter, users);
            var rate = new AspectJProxyFactory(new GenerationRateLimitService());
            rate.addAspect(aspect);
            var uploads = new AspectJProxyFactory(new ChatImageController(imageService, users));
            uploads.addAspect(aspect);
            var coordinator = coordinator(rate.getProxy());
            var mvc = MockMvcBuilders.standaloneSetup(new AppController(mock(AppService.class), users,
                            mock(ProjectDownloadService.class), workspace, coordinator, null), uploads.getProxy())
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            var submission = submit(mvc, app, "generation");
            assertThat(submission.path("code").asInt()).isZero();
            var id = UUID.fromString(submission.at("/data/taskId").asText());
            assertThat(working.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.submit(app, "重复准入", "conflicting", user).conflict()).isTrue();
            assertThat(cancel(mvc, id).at("/data/status").asText()).isEqualTo("running");
            await().atMost(WAIT).until(() -> cleaned(id));
            assertThat(redis.hasKey(prefix + "lease:" + app)).isFalse();
            assertThat(submit(mvc, app, "immediately-after-cancel").path("code").asInt()).isEqualTo(42900);
            var part = new MockMultipartFile("file", "test.png", "image/png", new byte[]{1});
            for (int count = 1; count <= 21; count++) {
                var response = mvc.perform(multipart("/app/chat/images/upload").file(part))
                        .andReturn().getResponse();
                var body = mapper.readTree(response.getContentAsByteArray());
                assertThat(body.path("code").asInt()).isEqualTo(count <= 20 ? 0 : 42900);
            }
            assertThat(submit(mvc, app + 1, "another").path("code").asInt()).isEqualTo(42900);
        } finally {
            releaseGeneration.countDown();
            limiter.getRateLimiter("rate_limit:user:" + user).delete();
            limiter.getRateLimiter("rate_limit:chat-image-upload:user:" + user).delete();
            limiter.shutdown();
        }
    }

    @Test
    void internalImageAccessRequiresTheInternalTokenCurrentLeaseAndAnAllowedImage() throws Exception {
        long current = user + 10;
        long previous = user + 11;
        long foreign = user + 12;
        addApp(app + 1);
        String key = insertImage(current, null);
        insertImage(previous, app);
        insertImage(foreign, app + 1);
        var task = seedTask(List.of(current));
        var coordinator = coordinator(mock(GenerationRateLimitService.class));
        var lease = events.acquire(app, task.id());
        assertThat(lease).isNotNull();
        when(cos.signPrivate(key)).thenReturn(SIGNED);
        when(cos.publicUrl(anyString())).thenAnswer(call -> "https://public.example.invalid/" + call.getArgument(0));
        var enabled = new AgentServiceProperties(URI.create("http://127.0.0.1"), "internal-test-token");
        var disabled = new AgentServiceProperties(enabled.baseUrl(), " ");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new InternalChatImageController(coordinator, enabled)).build();
        MockMvc noToken = MockMvcBuilders.standaloneSetup(new InternalChatImageController(coordinator, disabled)).build();
        String path = "/internal/v1/apps/" + app + "/tasks/" + task.id() + "/image-attachments";
        String args = mapper.writeValueAsString(Map.of("executionToken", lease.token(), "imageIds", List.of(current)));
        var request = post(path + "/sign").contentType(MediaType.APPLICATION_JSON).content(args);
        mvc.perform(request).andExpect(status().isUnauthorized());
        mvc.perform(request.header("X-Internal-Token", "wrong")).andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/sign").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(path + "/sign").contentType(MediaType.APPLICATION_JSON).content("{")
                .header("X-Internal-Token", enabled.internalToken())).andExpect(status().isBadRequest());
        noToken.perform(post(path + "/sign").contentType(MediaType.APPLICATION_JSON).content(args)
                .header("X-Internal-Token", enabled.internalToken())).andExpect(status().isUnauthorized());
        verifyNoInteractions(cos);
        var response = mvc.perform(post(path + "/sign").contentType(MediaType.APPLICATION_JSON).content(args)
                        .header("X-Internal-Token", enabled.internalToken()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn();
        JsonNode signed = mapper.readTree(response.getResponse().getContentAsByteArray()).at("/images/0");
        assertThat(signed.path("id").asText()).isEqualTo(Long.toString(current));
        assertThat(signed.path("inputImageUrl").asText()).isEqualTo(SIGNED);

        assertThatThrownBy(() -> coordinator.signImages(app, task.id(), lease.token(), List.of(previous)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> coordinator.reserveImage(app, task.id(), foreign, lease.token()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> coordinator.reserveImage(app + 1, task.id(), previous, lease.token()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> coordinator.reserveImage(app, task.id(), previous, "forged"))
                .isInstanceOf(BusinessException.class);
        var reservation = mvc.perform(post(path + "/" + previous + "/reserve-public")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("executionToken", lease.token())))
                        .header("X-Internal-Token", enabled.internalToken()))
                .andExpect(status().isOk()).andReturn();
        String first = mapper.readTree(reservation.getResponse().getContentAsByteArray()).path("publicUrl").asText();
        assertThat(first).startsWith("https://public.example.invalid/public-assets/");
        assertThat(coordinator.reserveImage(app, task.id(), previous, lease.token())).isEqualTo(first);
        assertThat(store.byId(task.id()).imageAssetReservations()).hasSize(1);
        assertThat(jdbc.queryForObject("""
                SELECT jsonb_typeof(image_asset_reservations->0->'imageId') FROM generation_task WHERE task_id = ?
                """, String.class, task.id())).isEqualTo("string");
        assertThat(published(previous)).isFalse();

        expireLease();
        assertThatThrownBy(() -> coordinator.signImages(app, task.id(), lease.token(), List.of(current)))
                .isInstanceOf(BusinessException.class);
        var replacement = events.acquire(app, task.id());
        assertThat(replacement).isNotNull();
        jdbc.update("UPDATE generation_task SET status = 'FAILED' WHERE task_id = ?", task.id());
        assertThatThrownBy(() -> coordinator.reserveImage(app, task.id(), previous, replacement.token()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void publishFailureRecoversThePersistedSubsetWithoutRunningTheModelAgain() throws Exception {
        long copied = user + 10;
        long retry = user + 11;
        long unused = user + 12;
        long oldImage = user + 13;
        String copiedKey = insertImage(copied, app);
        String retryKey = insertImage(retry, app);
        insertImage(unused, app);
        String oldKey = insertImage(oldImage, app).replace("chat-attachments/", "public-assets/");
        String oldUrl = "https://public.example.invalid/" + oldKey;
        UUID oldId = UUID.randomUUID();
        var old = new GenerationTask(oldId, app, user, "old-request", "html", "旧任务", GenerationTask.Status.RUNNING,
                null, null, null, null, manager.paths(app, "html", oldId), null, false, false);
        store.admission(app, session -> {
            session.create(old, List.of(), () -> { });
            session.reserveImage(old, new ImageAssetReservation(oldId, oldImage, oldKey, oldUrl));
            session.prepareCommit(oldId, "{\"status\":\"failed\"}", null, null, null, List.of(), false, List.of());
            session.recordCommit(oldId);
            session.finish(oldId, GenerationTask.Status.FAILED);
            session.cleaned(oldId);
            return null;
        });
        var task = seedTask();
        var coordinator = coordinator(mock(GenerationRateLimitService.class));
        when(cos.publicUrl(anyString())).thenAnswer(call -> "https://public.example.invalid/" + call.getArgument(0));
        var copies = new ArrayList<String>();
        doAnswer(call -> {
            String key = call.getArgument(0);
            copies.add(key);
            if (key.equals(retryKey) && copies.size() == 2) {
                throw new BusinessException(com.zdan.paimengaicodemother.exception.ErrorCode.OPERATION_ERROR,
                        "模拟 COS 不可用");
            }
            return null;
        }).when(cos).copyToPublic(anyString(), anyString());
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            String token = request.path("executionToken").asText();
            String first = coordinator.reserveImage(app, task.id(), copied, token);
            String ignored = coordinator.reserveImage(app, task.id(), unused, token);
            String second = coordinator.reserveImage(app, task.id(), retry, token);
            Files.writeString(staging(request).resolve("index.html"),
                    "<img src=\"" + second + "\"><img src=\"" + first + "\"><img src=\"" + oldUrl + "\"><p>"
                            + ignored + "</p>");
            send(exchange, "completed", Map.of("content", BODY, "processRecord", process("success")));
        });
        assertThatThrownBy(() -> coordinator.runOrRecover(task.id(), app)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("模拟 COS 不可用");
        var held = store.byId(task.id());
        assertThat(held.status()).isEqualTo(GenerationTask.Status.COMMITTING);
        assertThat(held.phase()).isEqualTo(GenerationTask.Phase.DELIVERED);
        assertThat(held.assetPublishManifest()).extracting(ImageAssetReservation::imageId).containsExactly(copied, retry);
        assertThat(held.imageAssetReservations()).extracting(ImageAssetReservation::imageId)
                .containsExactly(copied, unused, retry);
        assertThat(attempts.get()).isZero();
        assertThat(published(copied)).isTrue();
        assertThat(published(retry)).isFalse();
        assertThat(published(unused)).isFalse();
        assertThat(published(oldImage)).isFalse();
        assertThatThrownBy(() -> store.snapshotDeliveredWorkspace(app, () -> "visible"))
                .isInstanceOf(WorkspaceDeliveryInProgressException.class);

        // 恢复应持久化清单中剩余的素材，即使已交付目录现在没有可重新提取的引用。
        Files.writeString(task.paths().current().resolve("index.html"), NEW);
        expireLease();
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        assertThat(store.snapshotDeliveredWorkspace(app, () -> "visible")).isEqualTo("visible");
        assertThat(runs.get()).isEqualTo(1);
        assertThat(attempts.get()).isEqualTo(1);
        assertThat(copies).containsExactly(copiedKey, retryKey, retryKey);
        assertThat(published(retry)).isTrue();
        assertThat(published(unused)).isFalse();
        assertThat(published(oldImage)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neverCopiesAReferencedReservationWhenGenerationOrDeliveryFails(boolean failsDuringDelivery) {
        long imageId = user + 10;
        insertImage(imageId, app);
        var task = seedTask();
        var coordinator = coordinator(mock(GenerationRateLimitService.class));
        when(cos.publicUrl(anyString())).thenAnswer(call -> "https://public.example.invalid/" + call.getArgument(0));
        manager.failDelivery = failsDuringDelivery;
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            String url = coordinator.reserveImage(app, task.id(), imageId, request.path("executionToken").asText());
            Files.writeString(staging(request).resolve("index.html"), "<img src=\"" + url + "\">");
            send(exchange, failsDuringDelivery ? "completed" : "failed", Map.of("content", BODY));
        });
        coordinator.runOrRecover(task.id(), app);
        var saved = store.byId(task.id());
        assertThat(saved.status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(saved.imageAssetReservations()).hasSize(1);
        assertThat(published(imageId)).isFalse();
        verify(cos, org.mockito.Mockito.never()).copyToPublic(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ownerAndAdminCancelBeforePythonRegistersAndKeepOrderedAttachments(boolean admin) throws Exception {
        long first = user + 11;
        long second = user + 10;
        insertImage(first, null);
        insertImage(second, null);
        GenerationTask task = seedTask(List.of(first, second));
        manager.prepare(task);
        var engine = coordinator(mock(GenerationRateLimitService.class));
        var actor = new AtomicReference<>(User.builder().id(user + 50).userRole(UserConstant.DEFAULT_ROLE).build());
        var mvc = cancellationMvc(engine, actor, null);

        assertThat(cancel(mvc, task.id()).path("code").asInt()).isEqualTo(ErrorCode.NO_AUTH_ERROR.getCode());
        assertThat(store.byId(task.id()).cancelRequestedAt()).isNull();
        assertThat(cancellationRequests.get()).isZero();
        actor.set(admin ? User.builder().id(user + 50).userRole(UserConstant.ADMIN_ROLE).build()
                : User.builder().id(user).userRole(UserConstant.DEFAULT_ROLE).build());
        assertThat(cancel(mvc, task.id()).at("/data/status").asText()).isEqualTo("running");
        await().atMost(WAIT).until(() -> cleaned(task.id()));
        var saved = store.byId(task.id());
        assertThat(saved.cancelRequestedAt()).isNotNull();
        assertThat(saved.status()).isEqualTo(GenerationTask.Status.CANCELLED);
        assertThat(saved.resultCommitted()).isTrue();
        assertThat(Files.exists(task.paths().staging())).isFalse();
        assertThat(runs.get()).isZero();
        assertThat(registrationRequests.get()).isEqualTo(1);
        assertThat(mapper.readTree(saved.commitPayload()).at("/processRecord/items")).isEmpty();
        assertTerminalMatchesCommit(task.id(), "cancelled");
        var repeated = cancel(mvc, task.id());
        assertThat(repeated.at("/data/status").asText()).isEqualTo("cancelled");
        assertThat(store.byId(task.id()).cancelRequestedAt()).isEqualTo(saved.cancelRequestedAt());
        assertThat(committed).hasSize(1);

        actor.set(User.builder().id(user).build());
        assertCancelledHistory(mvc, first, second);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteNotificationClosesTheWorkerWithinOneSecondEvenWhenPythonCancelTimesOut(boolean headersSent)
            throws Exception {
        exerciseRemoteCancellation(headersSent, false);
    }

    @Test
    void persistentCancellationStopsTheRemoteWorkerWhenRedisNotificationIsLost() throws Exception {
        exerciseRemoteCancellation(true, true);
    }

    private void exerciseRemoteCancellation(boolean headersSent, boolean fallback) throws Exception {
        var task = seedTask();
        dropCancellationNotice.set(fallback);
        var remoteStore = new GenerationTaskStore(db) {
            @Override
            boolean cancelRequested(UUID id) {
                return fallback && super.cancelRequested(id);
            }
        };
        var execution = coordinator(mock(GenerationRateLimitService.class), remoteStore);
        execution.startCancellationListener();
        var requester = coordinator(mock(GenerationRateLimitService.class));
        var streaming = new CountDownLatch(1);
        var letHttpRunEnd = new CountDownLatch(1);
        var cancelCalled = new CountDownLatch(1);
        var allowStopReply = new CountDownLatch(1);
        var closedAt = new java.util.concurrent.CompletableFuture<Long>();
        afterGeneration.set(() -> closedAt.complete(System.nanoTime()));
        cancelScript.set(() -> {
            cancelCalled.countDown();
            waitFor(allowStopReply);
            return "stopped";
        });
        runScript.set((exchange, request) -> {
            if (headersSent) {
                startEvents(exchange);
                send(exchange, "process_reply", Map.of("itemId", "reply-test", "text", "已接收片段"));
            }
            streaming.countDown();
            waitFor(letHttpRunEnd);
        });
        try (var calls = Executors.newVirtualThreadPerTaskExecutor()) {
            var worker = calls.submit(() -> execution.runOrRecover(task.id(), app));
            try {
                assertThat(streaming.await(5, TimeUnit.SECONDS)).isTrue();
                if (headersSent) {
                    await().atMost(WAIT).until(() -> events.available(task.id()));
                }
                long requestedAt = System.nanoTime();
                var response = calls.submit(() -> requester.cancel(task.id(), User.builder().id(user).build()));
                assertThat(cancelCalled.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(closedAt.get(fallback ? 5 : 1, TimeUnit.SECONDS) - requestedAt)
                        .isBetween(0L, TimeUnit.SECONDS.toNanos(fallback ? 5 : 1));
                assertThat(response.isDone()).isFalse();
                assertThat(response.get(5, TimeUnit.SECONDS).status()).isEqualTo("running");
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.CANCELLED);
                assertThat(cleaned(task.id())).isFalse();
                assertThat(Files.exists(task.paths().staging())).isTrue();
                assertTerminalMatchesCommit(task.id(), "cancelled");
                if (headersSent) {
                    assertThat(committed.get(task.id().toString()).at("/processRecord/items/0/text").asText())
                            .isEqualTo("已接收片段");
                }
            } finally {
                allowStopReply.countDown();
                letHttpRunEnd.countDown();
            }
            worker.get(10, TimeUnit.SECONDS);
        }
        requester.runOrRecover(task.id(), app);
        assertThat(cleaned(task.id())).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = CrashPoint.class, names = {"AFTER_HISTORY", "AFTER_CANCEL_TERMINAL", "AFTER_CANCEL_EVENT"})
    void cancellationRestartsFromTheFirstPayloadAcrossAllThreeCrashPoints(CrashPoint point) throws Exception {
        var task = seedTask();
        manager.prepare(task);
        var build = Map.of("success", false, "attempt", 1, "stage", "build");
        var processLease = events.acquire(app, task.id());
        assertThat(events.append(processLease, "status", Map.of("phase", "process_reply",
                "itemId", "reply-before-restart", "text", "曾收到的回复"), false)).isTrue();
        assertThat(events.append(processLease, "status", Map.of("phase", "building", "itemId", "bld-1",
                "attempt", 1, "status", "failed", "buildResult", build), false)).isTrue();
        events.release(app, task.id());
        store.ownDelivery(app, session -> {
            session.start(task.id());
            assertThat(session.requestCancel(task.id())).isTrue();
        });
        crash.set(point);
        var beforeRestart = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> beforeRestart.runOrRecover(task.id(), app)).isSameAs(CRASH);
        var interrupted = store.byId(task.id());
        JsonNode persisted = mapper.readTree(interrupted.commitPayload());
        assertThat(committed.get(task.id().toString())).isEqualTo(persisted);
        assertThat(persisted.path("content").asText()).isEqualTo("已停止生成");
        assertThat(persisted.at("/processRecord/items/0/text").asText()).isEqualTo("曾收到的回复");
        assertThat(persisted.path("buildResult")).isEqualTo(mapper.valueToTree(build));
        assertThat(interrupted.resultCommitted()).isEqualTo(point != CrashPoint.AFTER_HISTORY);
        assertThat(cleaned(task.id())).isFalse();
        assertThat(Files.exists(task.paths().staging())).isTrue();

        TaskEventStreamService.Lease newLease = null;
        if (point != CrashPoint.AFTER_HISTORY) {
            assertThat(interrupted.status()).isEqualTo(GenerationTask.Status.CANCELLED);
            var next = seedTask(List.of(), "next");
            newLease = events.acquire(app, next.id());
            assertThat(newLease).isNotNull();
            assertThat(events.available(next.id())).isFalse();
        }
        String originalTerminal = events.terminalId(task.id());
        assertThat(originalTerminal != null).isEqualTo(point == CrashPoint.AFTER_CANCEL_EVENT);

        var afterRestart = coordinator(mock(GenerationRateLimitService.class));
        afterRestart.runOrRecover(task.id(), app);
        String recoveredTerminal = events.terminalId(task.id());
        afterRestart.runOrRecover(task.id(), app);
        assertThat(events.terminalId(task.id())).isEqualTo(recoveredTerminal);
        if (originalTerminal != null) {
            assertThat(recoveredTerminal).isEqualTo(originalTerminal);
        }
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.CANCELLED);
        assertThat(store.byId(task.id()).failureCode()).isNull();
        assertThat(mapper.readTree(store.byId(task.id()).commitPayload())).isEqualTo(persisted);
        assertThat(cleaned(task.id())).isTrue();
        assertThat(Files.exists(task.paths().staging())).isFalse();
        assertThat(committed).hasSize(1);
        assertThat(runs.get()).isZero();
        assertTerminalMatchesCommit(task.id(), "cancelled");
        if (newLease != null) {
            assertThat(events.renew(newLease)).isTrue();
            assertThat(events.available(newLease.taskId())).isFalse();
            assertThat(events.terminalId(newLease.taskId())).isNull();
        }
    }

    @Test
    void pendingStopAndBusyWorkspaceLockBothLeaveCancellationCleanupRecoverable() throws Exception {
        var terminalPublisher = new AtomicReference<Thread>();
        beforeTerminalPublication.set(() -> terminalPublisher.set(Thread.currentThread()));
        var task = seedTask();
        manager.prepare(task);
        cancelScript.set(() -> "pending");
        var engine = coordinator(mock(GenerationRateLimitService.class));
        var owner = User.builder().id(user).build();
        assertThat(engine.cancel(task.id(), owner).status()).isEqualTo("running");
        await().atMost(WAIT).until(() -> events.terminalId(task.id()) != null);
        // Redis 终态可见时，原线程可能还持有终态锁；等它退出后再模拟重启。
        Thread publisher = terminalPublisher.get();
        assertThat(publisher).isNotNull();
        publisher.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(publisher.isAlive()).isFalse();
        assertThat(store.byId(task.id()).resultCommitted()).isTrue();
        assertThat(cleaned(task.id())).isFalse();
        assertThat(Files.exists(task.paths().staging())).isTrue();

        var restarted = coordinator(mock(GenerationRateLimitService.class));
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var preparation = callers.submit(() -> store.withTaskWorkspace(task.id(), true, session -> {
                locked.countDown();
                waitFor(release);
                return true;
            }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                cancelScript.set(() -> "stopped");
                restarted.runOrRecover(task.id(), app);
                assertThat(cleaned(task.id())).isFalse();
                assertThat(Files.exists(task.paths().staging())).isTrue();
            } finally {
                release.countDown();
            }
            preparation.get(5, TimeUnit.SECONDS);
        }
        restarted.runOrRecover(task.id(), app);
        assertThat(cleaned(task.id())).isTrue();
        assertThat(Files.exists(task.paths().staging())).isFalse();
    }

    @Test
    void redisReadFailureLeavesCancellationPendingInsteadOfSavingAnEmptySnapshot() throws Exception {
        var task = seedTask();
        store.ownDelivery(app, session -> session.requestCancel(task.id()));
        String stream = prefix + "stream:" + task.id();
        redis.opsForValue().set(stream, "模拟读取失败");
        var engine = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> engine.runOrRecover(task.id(), app)).hasStackTraceContaining("WRONGTYPE");
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.RUNNING);
        assertThat(store.byId(task.id()).commitPayload()).isNull();
        assertThat(committed).isEmpty();

        redis.delete(stream);
        events.release(app, task.id());
        var prior = events.acquire(app, task.id());
        assertThat(events.append(prior, "status", Map.of("phase", "process_reply", "itemId", "reply-1",
                "text", "恢复前的过程"), false)).isTrue();
        events.release(app, task.id());
        engine.runOrRecover(task.id(), app);
        assertThat(committed.get(task.id().toString()).at("/processRecord/items/0/text").asText()).isEqualTo("恢复前的过程");
        assertTerminalMatchesCommit(task.id(), "cancelled");
    }

    @Test
    void cancellationWinsTheDeliveryLockAndRejectsOldCallbacksWhileStillRunning() throws Exception {
        long first = user + 11;
        long second = user + 10;
        insertImage(first, null);
        insertImage(second, null);
        var task = seedTask(List.of(first, second));
        var owner = User.builder().id(user).credentialVersion(0L).build();
        Files.createDirectories(task.paths().current());
        Files.writeString(task.paths().current().resolve("index.html"), OLD);
        var generation = coordinator(mock(GenerationRateLimitService.class));
        var requester = coordinator(mock(GenerationRateLimitService.class));
        var token = new AtomicReference<String>();
        var receivedResult = new CountDownLatch(1);
        var allowSettlement = new CountDownLatch(1);
        when(cos.publicUrl(anyString())).thenAnswer(call -> "https://public.example.invalid/" + call.getArgument(0));
        afterGeneration.set(() -> {
            receivedResult.countDown();
            waitFor(allowSettlement);
        });
        runScript.set((exchange, request) -> {
            token.set(request.path("executionToken").asText());
            String url = generation.reserveImage(app, task.id(), second, token.get());
            startEvents(exchange);
            send(exchange, "process_reply", Map.of("itemId", "reply-1", "text", "部分过程"));
            Files.writeString(staging(request).resolve("index.html"), "<img src=\"" + url + "\">");
            send(exchange, "completed", Map.of("content", BODY, "buildResult", Map.of("success", true)));
        });
        var subscriptions = subscriptions(generation);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var worker = callers.submit(() -> generation.runOrRecover(task.id(), app));
            try {
                assertThat(receivedResult.await(5, TimeUnit.SECONDS)).isTrue();
                var mvc = cancellationMvc(requester, new AtomicReference<>(owner), subscriptions);
                var firstTab = mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id())).andReturn();
                var secondTab = mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id())).andReturn();
                var legacy = mvc.perform(get("/app/chat/gen/code").param("appId", Long.toString(app))
                        .param("message", "接收已有任务")).andReturn();
                var internal = MockMvcBuilders.standaloneSetup(new InternalChatImageController(generation,
                        new AgentServiceProperties(URI.create("http://127.0.0.1"), "api-token"))).build();
                String authPath = "/internal/v1/apps/" + app + "/tasks/" + task.id() + "/authorize-execution";
                var credential = mapper.writeValueAsString(Map.of("executionToken", token.get()));
                internal.perform(post(authPath).contentType(MediaType.APPLICATION_JSON).content(credential))
                        .andExpect(status().isUnauthorized());
                internal.perform(post(authPath).contentType(MediaType.APPLICATION_JSON)
                                .header("X-Internal-Token", "api-token").content("{\"executionToken\":\"wrong\"}"))
                        .andExpect(status().isForbidden());
                internal.perform(post(authPath).contentType(MediaType.APPLICATION_JSON)
                                .header("X-Internal-Token", "api-token").content(credential))
                        .andExpect(status().isNoContent());

                assertThat(cancel(mvc, task.id()).at("/data/status").asText()).isEqualTo("running");
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.RUNNING);
                assertThat(store.byId(task.id()).cancelRequestedAt()).isNotNull();
                assertThatThrownBy(() -> generation.signImages(app, task.id(), token.get(), List.of(first)))
                        .isInstanceOf(BusinessException.class);
                assertThatThrownBy(() -> generation.reserveImage(app, task.id(), second, token.get()))
                        .isInstanceOf(BusinessException.class);
                internal.perform(post(authPath).contentType(MediaType.APPLICATION_JSON)
                                .header("X-Internal-Token", "api-token").content(credential))
                        .andExpect(status().isForbidden());

                allowSettlement.countDown();
                worker.get(5, TimeUnit.SECONDS);
                assertThat(cleaned(task.id())).isTrue();
                assertThat(responseStream(firstTab)).contains("event:cancelled", "部分过程");
                assertThat(responseStream(secondTab)).contains("event:cancelled", "部分过程");
                assertThat(responseStream(legacy)).contains("event:business-error", "已停止生成");
                assertThat(verificationRequests.get()).isZero();
                assertThat(Files.readString(task.paths().current().resolve("index.html"))).isEqualTo(OLD);
                assertThat(published(second)).isFalse();
                verify(cos, org.mockito.Mockito.never()).copyToPublic(anyString(), anyString());
                assertThatThrownBy(() -> generation.signImages(app, task.id(), token.get(), List.of(first)))
                        .isInstanceOf(BusinessException.class);
                assertThatThrownBy(() -> generation.reserveImage(app, task.id(), second, token.get()))
                        .isInstanceOf(BusinessException.class);
                assertThat(registrationRequests.get()).isZero();
                assertCancelledHistory(mvc, first, second);
                assertTerminalMatchesCommit(task.id(), "cancelled");
            } finally {
                allowSettlement.countDown();
            }
        } finally {
            subscriptions.shutdown();
        }
    }

    @Test
    void deliveryWinsTheLockAndCancellationCannotChangeTheCommittedWorkspace() throws Exception {
        var task = seedTask();
        manager.holdDelivery = true;
        var generation = coordinator(mock(GenerationRateLimitService.class));
        var requester = coordinator(mock(GenerationRateLimitService.class));
        var owner = User.builder().id(user).build();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var delivery = callers.submit(() -> generation.runOrRecover(task.id(), app));
            try {
                assertThat(manager.insideMove.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(requester.cancel(task.id(), owner).code()).isEqualTo("TASK_COMMITTING");
                assertThat(store.byId(task.id()).cancelRequestedAt()).isNull();
            } finally {
                manager.allowMove.countDown();
            }
            delivery.get(5, TimeUnit.SECONDS);
        }
        assertThat(Files.readString(task.paths().current().resolve("index.html"))).isEqualTo(NEW);
        assertThat(requester.cancel(task.id(), owner).code()).isEqualTo("TASK_ALREADY_FINISHED");
        assertThat(cancellationRequests.get()).isZero();
        assertTerminalMatchesCommit(task.id(), "done");
    }

    @Test
    void previewRespondsImmediatelyAfterTheSubscriberReceivesDone() throws Exception {
        var task = seedTask();
        var owner = new AtomicReference<>(User.builder().id(user).credentialVersion(0L).build());
        var worker = coordinator(mock(GenerationRateLimitService.class));
        var atPublication = new CountDownLatch(1);
        var finishPublication = new CountDownLatch(1);
        afterTerminalPublication.set(() -> {
            atPublication.countDown();
            waitFor(finishPublication);
        });
        var subscriptions = subscriptions(worker);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var stream = cancellationMvc(worker, owner, subscriptions)
                    .perform(get("/app/chat/tasks/{taskId}/events", task.id())).andReturn();
            var delivery = callers.submit(() -> worker.runOrRecover(task.id(), app));
            try {
                assertThat(atPublication.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(responseStream(stream)).contains("event:done");
                var preview = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store))
                        .setControllerAdvice(new GlobalExceptionHandler()).build();
                var html = preview.perform(get("/api/static/html_" + app + "/index.html").contextPath("/api"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(html).contains(NEW);
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
            } finally {
                finishPublication.countDown();
            }
            delivery.get(5, TimeUnit.SECONDS);
        } finally {
            subscriptions.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulDeliveryWaitsForPreviewBeforeResyncAndActiveResponse(boolean expiredCursor) throws Exception {
        var task = seedTask();
        var savedSuccess = new CountDownLatch(1);
        var unlockDelivery = new CountDownLatch(1);
        var publishTerminal = new CountDownLatch(1);
        beforeTerminalPublication.set(() -> waitFor(publishTerminal));
        var workerStore = new GenerationTaskStore(db) {
            @Override
            <T> T lockDelivery(long appId, Function<Session, T> work) {
                return super.lockDelivery(appId, session -> {
                    T result = work.apply(session);
                    if (result instanceof GenerationTask finished && finished.status() == GenerationTask.Status.SUCCEEDED) {
                        savedSuccess.countDown();
                        waitFor(unlockDelivery);
                    }
                    return result;
                });
            }
        };
        var rate = mock(GenerationRateLimitService.class);
        var writer = coordinator(rate, workerStore);
        var reader = coordinator(rate);
        var owner = new AtomicReference<>(User.builder().id(user).credentialVersion(0L).build());
        var subscriptions = subscriptions(reader);
        var mvc = cancellationMvc(reader, owner, subscriptions);
        var preview = MockMvcBuilders.standaloneSetup(new StaticResourceController(workspace, store))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String previewPath = "/api/static/html_" + app + "/index.html";
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var delivery = callers.submit(() -> writer.runOrRecover(task.id(), app));
            try {
                assertThat(savedSuccess.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
                assertThat(events.terminalId(task.id())).isNull();
                preview.perform(get(previewPath).contextPath("/api")).andExpect(status().isConflict());

                String cursor = expiredCursor ? "1-1" : events.read(task.id(), "0-0").getLast().getId().getValue();
                var stream = mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id())
                        .header("Last-Event-ID", cursor)).andReturn();
                var active = callers.submit(() -> mvc.perform(get("/app/chat/tasks/active")
                        .param("appId", Long.toString(app))).andExpect(status().isOk()).andReturn());

                // 两个请求都已抵达交付屏障，或在旧实现中提早返回。无需猜测线程何时开始。
                await().atMost(WAIT).until(() -> waitingDeliveryReaders()
                        + (active.isDone() ? 1 : 0)
                        + (stream.getResponse().getContentAsByteArray().length > 0 ? 1 : 0) == 2);
                assertSoftly(softly -> {
                    softly.assertThat(new String(stream.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8))
                            .as("生成结果仍被交付锁保护时，订阅不得要求回源").isEmpty();
                    softly.assertThat(active.isDone())
                            .as("生成结果仍被交付锁保护时，active 不得返回成功").isFalse();
                });

                unlockDelivery.countDown();
                assertThat(responseStream(stream)).contains("event:status", "resync_required").doesNotContain("event:done");
                var result = mapper.readTree(active.get(5, TimeUnit.SECONDS).getResponse().getContentAsByteArray());
                assertThat(result.at("/data/status").asText()).isEqualTo("succeeded");
                assertThat(result.at("/data/resultCommitted").asBoolean()).isTrue();
                assertThat(events.terminalId(task.id())).isNull();
                var html = preview.perform(get(previewPath).contextPath("/api"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(html).contains(NEW);
            } finally {
                unlockDelivery.countDown();
                publishTerminal.countDown();
            }
            delivery.get(5, TimeUnit.SECONDS);
            assertTerminalMatchesCommit(task.id(), "done");
        } finally {
            subscriptions.shutdown();
        }
    }

    private int waitingDeliveryReaders() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM pg_locks, (SELECT hashtextextended(?, 0) AS lock_key) delivery
                WHERE locktype = 'advisory' AND NOT granted AND mode = 'ShareLock'
                  AND classid = ((lock_key >> 32) & 4294967295) AND objid = (lock_key & 4294967295)
                """, Integer.class, "delivery:" + app);
    }

    @Test
    void writeBarrierRejectsNewCancellationAndWaitsForTheInFlightRequestBeforeResuming() throws Exception {
        var task = seedTask();
        var engine = coordinator(mock(GenerationRateLimitService.class));
        var mvc = cancellationMvc(engine, new AtomicReference<>(User.builder().id(user).build()), null);
        var stopping = new CountDownLatch(1);
        var allowStop = new CountDownLatch(1);
        cancelScript.set(() -> {
            stopping.countDown();
            waitFor(allowStop);
            return "stopped";
        });
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var inFlight = callers.submit(() -> cancel(mvc, task.id()));
            try {
                assertThat(stopping.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(barrierEntries().values()).anyMatch(value -> value.toString().contains("cancelTask"));
                String epoch = pauseWrites();
                assertThat(cancel(mvc, task.id()).path("message").asText()).contains("正在停写维护");
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");
                assertThat(barrierCommand("resume", epoch)).isEqualTo("wrong-mode");
                allowStop.countDown();
                assertThat(inFlight.get(5, TimeUnit.SECONDS).path("code").asInt()).isZero();
                await().atMost(WAIT).untilAsserted(() -> {
                    assertThat(cleaned(task.id())).isTrue();
                    assertThat(barrierEntries()).hasSize(2);
                });
                assertThat(barrierCommand("seal", epoch)).matches("[0-9]+[.][0-9]{6}");
                var next = seedTask(List.of(), "next-after-cutover");
                assertThat(cancel(mvc, next.id()).path("message").asText()).contains("正在停写维护");
                assertThat(store.byId(next.id()).cancelRequestedAt()).isNull();
                assertThat(barrierCommand("resume", epoch)).isEqualTo("ok");
                assertThat(cancel(mvc, next.id()).at("/data/status").asText()).isEqualTo("running");
                await().atMost(WAIT).until(() -> cleaned(next.id()));
            } finally {
                allowStop.countDown();
            }
        }
    }

    @Test
    void authoritativePythonCancellationPreservesItsTimestampsStepsAndBuildResult() throws Exception {
        var task = seedTask();
        var engine = coordinator(mock(GenerationRateLimitService.class));
        var build = Map.of("attempt", 2, "success", false, "stage", "build");
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "process_reply", Map.of("itemId", "reply-fallback", "text", "Java 只收到的片段"));
            send(exchange, "cancelled", Map.of("content", "未完成的正文", "processRecord", process("cancelled"),
                    "buildResult", build));
        });
        engine.runOrRecover(task.id(), app);
        var saved = store.byId(task.id());
        assertThat(saved.status()).isEqualTo(GenerationTask.Status.CANCELLED);
        assertThat(saved.cancelRequestedAt()).isNotNull();
        assertThat(cancellationRequests.get()).isZero();
        assertThat(cleaned(task.id())).isTrue();
        var history = committed.get(task.id().toString());
        assertThat(history.path("processRecord")).isEqualTo(process("cancelled"));
        assertThat(history.path("buildResult")).isEqualTo(mapper.valueToTree(build));
        assertThat(history.path("content").asText()).isEqualTo("已停止生成");
        assertTerminalMatchesCommit(task.id(), "cancelled");
    }

    @Test
    void cancelledSubscriberResyncsWhenTheProcessStreamEndsBeforeTheTerminalWasPublished() throws Exception {
        var task = seedTask();
        var lease = events.acquire(app, task.id());
        assertThat(events.append(lease, "status", Map.of("phase", "process_reply",
                "itemId", "reply-before-resync", "text", "第一步"), false)).isTrue();
        events.release(app, task.id());
        store.ownDelivery(app, session -> session.requestCancel(task.id()));
        crash.set(CrashPoint.AFTER_CANCEL_TERMINAL);
        var worker = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> worker.runOrRecover(task.id(), app)).isSameAs(CRASH);
        assertThat(events.available(task.id())).isTrue();
        assertThat(events.terminalId(task.id())).isNull();
        var subscriptions = subscriptions(worker);
        try {
            var owner = User.builder().id(user).credentialVersion(0L).build();
            var stream = cancellationMvc(worker, new AtomicReference<>(owner), subscriptions)
                    .perform(get("/app/chat/tasks/{taskId}/events", task.id())).andReturn();
            assertThat(responseStream(stream)).contains("第一步", "resync_required");
        } finally {
            subscriptions.shutdown();
        }
    }

    @AfterEach
    void close() {
        try {
            coordinators.forEach(GenerationTaskCoordinator::shutdown);
            if (server != null) {
                server.stop(0);
                httpWorkers.shutdownNow();
            }
            if (jdbc != null) {
                jdbc.update("DELETE FROM workspace_publication WHERE app_id IN (?, ?)", app, app + 1);
                jdbc.update("DELETE FROM generation_task WHERE user_id = ?", user);
                jdbc.update("DELETE FROM user_image_attachment WHERE user_id = ?", user);
                jdbc.update("DELETE FROM generation_history_deletion WHERE app_id IN (?, ?)", app, app + 1);
                jdbc.update("DELETE FROM app WHERE \"userId\" = ?", user);
                jdbc.update("DELETE FROM public.\"user\" WHERE id = ?", user);
            }
        } finally {
            if (db != null) {
                db.close();
            }
            if (redisConnection != null) {
                try {
                    if (redis != null) {
                        // 只清理本用例独有的键前缀。
                        redis.delete(redis.keys(prefix + "*"));
                    }
                } finally {
                    redisConnection.destroy();
                }
            }
        }
    }

    @Test
    void revokedCredentialClosesBothEventStreamsWhileTheTaskStillCompletes() throws Exception {
        jdbc.update("""
                INSERT INTO public."user" (id, "userAccount", "userPassword") VALUES (?, ?, 'fixture-digest')
                """, user, "task-credentials-fixture-" + user);
        var finishTask = new CountDownLatch(1);
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "delta", Map.of("text", "改密前的内容"));
            waitFor(finishTask);
            send(exchange, "delta", Map.of("text", "after-credential-change"));
            Files.writeString(staging(request).resolve("index.html"), NEW);
            send(exchange, "completed", Map.of("content", BODY, "buildResult", Map.of("success", true)));
        });
        var task = seedTask();
        var coordinator = coordinator(mock(GenerationRateLimitService.class));
        var users = mock(UserService.class);
        when(users.isCredentialVersionCurrent(anyLong(), anyLong())).thenAnswer(call -> jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM public."user" WHERE id = ? AND "isDelete" = 0 AND "credentialVersion" = ?
                )
                """, Boolean.class, call.<Long>getArgument(0), call.<Long>getArgument(1)));
        var sessionVersion = new AtomicLong(0);
        when(users.getLoginUser(any())).thenAnswer(call -> {
            long version = sessionVersion.get();
            if (!users.isCredentialVersionCurrent(user, version)) {
                throw new BusinessException(ErrorCode.NOT_LOGIN_ERROR);
            }
            return User.builder().id(user).credentialVersion(version).build();
        });
        var subscriptions = new TaskEventSubscriptions(coordinator, store, events, mapper, users);
        var mvc = MockMvcBuilders.standaloneSetup(new AppController(null, users, null, workspace, coordinator,
                        subscriptions))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8)).build();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var generation = callers.submit(() -> coordinator.runOrRecover(task.id(), app));
            try {
                var modern = mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id()))
                        .andExpect(status().isOk()).andReturn();
                var legacy = mvc.perform(get("/app/chat/gen/code").param("appId", Long.toString(app))
                        .param("message", "旧入口")).andExpect(status().isOk()).andReturn();
                await().atMost(WAIT).untilAsserted(() -> {
                    assertThat(modern.getResponse().getContentAsString(StandardCharsets.UTF_8))
                            .contains("改密前的内容");
                    assertThat(legacy.getResponse().getContentAsString(StandardCharsets.UTF_8))
                            .contains("改密前的内容");
                });
                jdbc.update("""
                        UPDATE public."user" SET "credentialVersion" = 1 WHERE id = ?
                        """, user);
                assertThat(responseStream(modern)).doesNotContain("after-credential-change", "event:done");
                assertThat(responseStream(legacy)).doesNotContain("after-credential-change", "event:done");
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.RUNNING);
                mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id())).andExpect(status().isUnauthorized());
                var rejected = mvc.perform(get("/app/chat/gen/code").param("appId", Long.toString(app))
                        .param("message", "旧会话继续请求")).andReturn();
                assertThat(rejected.getResponse().getContentAsString(StandardCharsets.UTF_8))
                        .contains("event: business-error", Integer.toString(ErrorCode.NOT_LOGIN_ERROR.getCode()));
                finishTask.countDown();
                generation.get(10, TimeUnit.SECONDS);
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
                sessionVersion.set(1);
                var resumed = mvc.perform(get("/app/chat/tasks/{taskId}/events", task.id()))
                        .andExpect(status().isOk()).andReturn();
                assertThat(responseStream(resumed)).contains("after-credential-change", "event:done");
            } finally {
                finishTask.countDown();
            }
        } finally {
            subscriptions.shutdown();
            jdbc.update("DELETE FROM public.\"user\" WHERE id = ?", user);
        }
    }

    @Test
    void parallelPostAndLegacyAttachToOneTaskAndOnlyANewTaskConsumesQuota() throws Exception {
        addApp(app + 1);
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "delta", Map.of("text", "第一行\n"));
            entered.countDown();
            waitFor(finish);
            send(exchange, "process_reply", Map.of("itemId", "reply-1", "text", "先检查页面结构"));
            send(exchange, "tool_start", Map.of("itemId", "tc-call-1", "toolName", "writeFile", "label", "修改文件",
                    "target", "index.html", "isError", false));
            send(exchange, "tool_result", Map.of("itemId", "tc-call-1", "toolName", "writeFile", "label", "修改文件",
                    "target", "index.html", "summary", "工具失败", "isError", true));
            send(exchange, "build_status", Map.of("itemId", "bld-1", "attempt", 1, "phase", "building",
                    "label", "构建", "status", "failed", "summary", "构建失败", "message", "构建失败"));
            send(exchange, "build_status", Map.of("itemId", "bld-2", "attempt", 2, "phase", "repairing",
                    "label", "修复", "status", "completed", "summary", "构建成功", "message", "构建通过"));
            Files.writeString(staging(request).resolve("index.html"), NEW);
            send(exchange, "delta", Map.of("text", "第二行"));
            send(exchange, "completed", Map.of("content", BODY, "buildResult", Map.of("success", true),
                    "processRecord", process("success")));
        });
        var users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(user).credentialVersion(0L).build());
        RedisURI uri = RedisURI.create(System.getenv("TASK_REDIS_URL"));
        Config redissonConfig = new Config();
        var connection = redissonConfig.useSingleServer().setAddress((uri.isSsl() ? "rediss://" : "redis://") + uri.getHost() + ":" + uri.getPort())
                .setDatabase(0).setConnectionMinimumIdleSize(1).setSubscriptionConnectionMinimumIdleSize(1);
        if (uri.getPassword() != null) {
            connection.setPassword(new String(uri.getPassword()));
        }
        var limiterRedis = Redisson.create(redissonConfig);
        String rateKey = "rate_limit:user:" + user;
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var proxy = new AspectJProxyFactory(new GenerationRateLimitService());
            proxy.addAspect(new RateLimitAspect(limiterRedis, users));
            GenerationTaskCoordinator coordinator = coordinator(proxy.getProxy());
            var subscriptions = subscriptions(coordinator);
            try {
                var apps = mock(AppService.class);
                when(apps.getById(app)).thenReturn(App.builder().id(app).userId(user).build());
                MockMvc mvc = MockMvcBuilders.standaloneSetup(new AppController(apps, users,
                                mock(ProjectDownloadService.class), workspace, coordinator, subscriptions),
                                new ChatHistoryController(new ChatHistoryServiceImpl(apps, agent), users))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
                var gate = new CountDownLatch(1);
                var first = callers.submit(() -> {
                    waitFor(gate);
                    return submit(mvc, app, "request");
                });
                var duplicate = callers.submit(() -> {
                    waitFor(gate);
                    return submit(mvc, app, "request");
                });
                gate.countDown();
                JsonNode response = first.get(10, TimeUnit.SECONDS).path("data");
                JsonNode repeated = duplicate.get(10, TimeUnit.SECONDS).path("data");
                UUID id = UUID.fromString(response.path("taskId").asText());
                assertThat(repeated.path("taskId").asText()).isEqualTo(id.toString());
                assertThat(List.of(response.path("reused").asBoolean(), repeated.path("reused").asBoolean()))
                        .containsExactlyInAnyOrder(true, false);
                assertThat(response.path("appId").textValue()).isEqualTo(Long.toString(app));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

                var conflict = submit(mvc, app, "other").path("data");
                assertThat(conflict.path("taskId").asText()).isEqualTo(id.toString());
                assertThat(conflict.path("conflict").asBoolean()).isTrue();
                assertThat(submit(mvc, app + 1, "other").path("code").asInt()).isEqualTo(42900);
                assertThatThrownBy(() -> coordinator.deleteApp(app)).isInstanceOf(BusinessException.class)
                        .hasMessageContaining("正在生成");
                assertThat(coordinator.active(app, user).taskId()).isEqualTo(id);

                MvcResult legacy = mvc.perform(get("/app/chat/gen/code").param("appId", Long.toString(app))
                                .param("message", "旧入口").accept(MediaType.TEXT_EVENT_STREAM)).andReturn();
                MvcResult original = mvc.perform(get("/app/chat/tasks/{id}/events", id)).andReturn();
                var firstFrame = events.read(id, "0-0").getFirst();
                String after = firstFrame.getId().getValue();
                MvcResult reconnected = mvc.perform(get("/app/chat/tasks/{id}/events", id)
                        .header("Last-Event-ID", after).param("lastEventId", "1-1")).andReturn();
                finish.countDown();

                String full = responseStream(original);
                String resumed = responseStream(reconnected);
                String oldContract = responseStream(legacy);
                assertThat(full).contains("id:" + after, "event:message", "event:status", "event:done",
                        "\"tool_failed\"", "\"building\"", "\"repairing\"", "\"committing\"");
                assertThat(full).contains("\"phase\":\"process_reply\"", "\"text\":\"先检查页面结构\"",
                        "\"itemId\":\"tc-call-1\"", "\"label\":\"修改文件\"", "\"target\":\"index.html\"",
                        "\"summary\":\"工具失败\"", "\"isError\":true",
                        "\"itemId\":\"bld-2\"", "\"status\":\"completed\"", "\"summary\":\"构建成功\"");
                assertThat(resumed).isEqualTo(full.substring(full.indexOf("\n\n") + 2));
                assertThat(oldContract).contains("第一行", "第二行", "event:done")
                        .doesNotContain("event:message", "\"phase\"", "先检查页面结构");
                assertThat(runs.get()).isEqualTo(1);
                assertThat(committed).hasSize(1);
                assertThat(committed.get(id.toString()).path("content").textValue()).isEqualTo(BODY);
                assertTerminalMatchesCommit(id, "done");
                assertThat(committed.get(id.toString()).path("processRecord")).isEqualTo(process("success"));
                var history = mapper.readTree(mvc.perform(get("/chatHistory/app/{id}", app))
                        .andReturn().getResponse().getContentAsByteArray()).at("/data/records/0");
                assertThat(history.path("processRecord")).isEqualTo(process("success"));
                assertThat(history.path("message").asText()).isEqualTo(BODY);
                await().atMost(WAIT).untilAsserted(() -> assertThat(coordinator.active(app, user).status()).isEqualTo("succeeded"));
                assertThat(coordinator.active(app, user).resultCommitted()).isTrue();
                assertThat(coordinator.active(app, user).streamAvailable()).isTrue();

                redis.delete(prefix + "stream:" + id);
                MvcResult expired = mvc.perform(get("/app/chat/tasks/{id}/events", id)
                        .param("lastEventId", after)).andReturn();
                assertThat(responseStream(expired)).contains("event:status", "resync_required").doesNotContain("event:done");
                assertThat(coordinator.active(app, user).streamAvailable()).isFalse();
                assertThat(coordinator.active(app, user).taskId()).isEqualTo(id);
            } finally {
                finish.countDown();
                subscriptions.shutdown();
            }
        } finally {
            limiterRedis.getRateLimiter(rateKey).delete();
            limiterRedis.shutdown();
        }
    }

    @ParameterizedTest
    @EnumSource(value = CrashPoint.class, names = {"AFTER_BACKUP", "AFTER_CURRENT", "BEFORE_HISTORY", "AFTER_HISTORY",
            "BEFORE_RESTORE", "AFTER_RESTORE", "NEW_APP_DELIVERY_FAILED"})
    void resumesFromThePersistedPhaseWithoutRepeatingTheRunOrDuplicatingHistory(CrashPoint point) throws Exception {
        boolean newApp = point == CrashPoint.NEW_APP_DELIVERY_FAILED;
        boolean mustRestore = point == CrashPoint.BEFORE_RESTORE || point == CrashPoint.AFTER_RESTORE || newApp;
        GenerationTask task = seedTask();
        if (!newApp) {
            Files.createDirectories(task.paths().current());
            Files.writeString(task.paths().current().resolve("index.html"), OLD);
        }
        manager.failDelivery = mustRestore;
        crash.set(point);
        var before = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> before.runOrRecover(task.id(), app)).isSameAs(CRASH);
        before.shutdown();

        GenerationTask saved = store.byId(task.id());
        assertThat(saved.status()).isEqualTo(GenerationTask.Status.COMMITTING);
        String expectedHistory = mustRestore ? "生成目录切换失败\n\n" + BODY : BODY;
        assertThat(mapper.readTree(saved.commitPayload()).path("content").asText()).isEqualTo(expectedHistory);
        if (mustRestore) {
            assertThat(saved.phase()).isEqualTo(GenerationTask.Phase.RESTORING);
            assertThat(mapper.readTree(saved.commitPayload()).path("status").asText()).isEqualTo("failed");
        }
        if (point == CrashPoint.AFTER_BACKUP) {
            assertThat(saved.phase()).isEqualTo(GenerationTask.Phase.CURRENT_TO_BACKUP);
            assertThat(saved.paths().current()).doesNotExist();
            assertThat(saved.paths().backup().resolve("index.html")).hasContent(OLD);
        }
        if (point == CrashPoint.AFTER_CURRENT) {
            assertThat(saved.phase()).isEqualTo(GenerationTask.Phase.STAGING_TO_CURRENT);
            assertThat(saved.paths().current().resolve("index.html")).hasContent(NEW);
            assertThat(saved.paths().staging()).doesNotExist();
        }
        if (point == CrashPoint.AFTER_HISTORY) {
            assertThat(saved.phase()).isEqualTo(GenerationTask.Phase.DELIVERED);
            assertThat(committed).hasSize(1);
            assertThat(saved.resultCommitted()).isFalse();
        }

        expireLease();
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);
        assertThat(store.byId(task.id()).status()).isEqualTo(mustRestore ? GenerationTask.Status.FAILED : GenerationTask.Status.SUCCEEDED);
        assertThat(store.byId(task.id()).resultCommitted()).isTrue();
        assertThat(runs.get()).isEqualTo(1);
        assertThat(committed).hasSize(1);
        assertThat(committed.get(task.id().toString()).path("content").asText()).isEqualTo(expectedHistory);
        assertThat(attempts.get()).isEqualTo(point == CrashPoint.AFTER_HISTORY ? 2 : 1);
        if (newApp) {
            assertThat(task.paths().current()).doesNotExist();
        } else {
            assertThat(task.paths().current().resolve("index.html")).hasContent(mustRestore ? OLD : NEW);
        }
        assertThat(task.paths().staging()).doesNotExist();
        assertThat(task.paths().backup()).doesNotExist();
        assertThat(events.read(task.id(), "0-0").getLast().getValue().get("event"))
                .isEqualTo(mustRestore ? "business-error" : "done");
    }

    @Test
    void deferredToolStartSurvivesRestartAndReplayUsesOriginalCursorAndBuildReservation() throws Exception {
        var task = seedTask();
        var snapshot = new ProcessSnapshot(Instant.now());
        store.ownDelivery(app, session -> session.start(task.id()));
        var lease = events.acquire(app, task.id());
        assertThat(lease).isNotNull();
        String stream = prefix + "stream:" + task.id();
        for (int i = 1; i <= 500; i++) {
            appendAuditStatus(lease, snapshot, mapper.createObjectNode().put("phase", "process_reply")
                    .put("itemId", "reply-" + i).put("text", "实时过程"));
        }
        String control = Character.toString(1);
        var oneTooLarge = ProcessDetailBudgetTest.status(audit("tc-oversized", "completed",
                control.repeat(65536), control.repeat(24000)));
        assertThat(ProcessRecord.bytes(oneTooLarge.path("detail"))).isGreaterThan(ProcessRecord.MAX_DETAIL_BYTES);
        var prior = redis.<String, String>opsForStream().reverseRange(stream, Range.unbounded(),
                org.springframework.data.redis.connection.Limit.limit().count(1)).getFirst().getId().getValue();
        appendAuditStatus(lease, snapshot, oneTooLarge);
        var limited = mapper.readTree(events.read(task.id(), prior).getFirst().getValue().get("data"));
        assertThat(limited.path("detailDeferred").booleanValue()).isTrue();
        assertThat(limited.has("detail")).isFalse();
        assertThat(redis.hasKey(stream + ":detail-budget")).isFalse();
        String args = "\\".repeat(65536);
        String output = "\"".repeat(24000);
        var started = ProcessDetailBudgetTest.status(audit("tc-sampling", "running", args, null));
        var finished = ProcessDetailBudgetTest.status(audit("tc-sampling", "completed", args, output));
        int startBytes = ProcessRecord.bytes(started.path("detail"));
        int finishBytes = ProcessRecord.bytes(finished.path("detail"));
        int used = 0;
        int sequence = 0;
        while (used + startBytes + finishBytes <= TaskEventStreamService.TOOL_DETAIL_BUDGET) {
            String itemId = "tc-" + ++sequence;
            appendAuditStatus(lease, snapshot, started.deepCopy().put("itemId", itemId));
            appendAuditStatus(lease, snapshot, finished.deepCopy().put("itemId", itemId));
            used += startBytes + finishBytes;
        }
        while (used + startBytes <= TaskEventStreamService.TOOL_DETAIL_BUDGET) {
            appendAuditStatus(lease, snapshot, started.deepCopy().put("itemId", "tc-extra-" + ++sequence));
            used += startBytes;
        }
        assertThat(redis.opsForHash().get(stream + ":detail-budget", "tools")).isEqualTo(Integer.toString(used));
        var records = redis.<String, String>opsForStream().reverseRange(stream, Range.unbounded(),
                org.springframework.data.redis.connection.Limit.limit().count(1));
        String cursor = records.getFirst().getId().getValue();
        assertThat(redis.getExpire(stream)).isEqualTo(-1);
        assertThat(redis.getExpire(stream + ":recovery")).isEqualTo(-1);
        assertThat(redis.getExpire(stream + ":detail-budget")).isEqualTo(-1);

        var running = started.deepCopy().put("itemId", "tc-stopped");
        var stale = new TaskEventStreamService.Lease(app, task.id(), "stale-token");
        long lengthBefore = redis.opsForStream().size(stream);
        var staleSnapshot = new ProcessSnapshot(Instant.now());
        assertThat(events.appendStatus(stale, running, staleSnapshot.accept(running))).isFalse();
        assertThat(redis.opsForStream().size(stream)).isEqualTo(lengthBefore);
        assertThat(redis.opsForHash().get(stream + ":detail-budget", "total")).isEqualTo(Integer.toString(used));
        appendAuditStatus(lease, snapshot, running);
        String log = "\"".repeat(204800);
        var buildDone = ProcessDetailBudgetTest.status(build(1, "completed", log));
        appendAuditStatus(lease, snapshot, ProcessDetailBudgetTest.status(build(1, "running", null)));
        appendAuditStatus(lease, snapshot, buildDone);
        appendAuditStatus(lease, snapshot, ProcessDetailBudgetTest.status(build(2, "running", null)));
        for (int i = 1; i <= 35; i++) {
            appendAuditStatus(lease, snapshot, finished.deepCopy().put("itemId", "tc-overflow-" + i));
        }
        assertThat(ProcessRecord.bytes(snapshot.finish("cancelled"))).isLessThanOrEqualTo(ProcessRecord.MAX_BYTES);
        var recoveryFields = redis.<String, String>opsForHash().entries(stream + ":recovery");
        assertThat(recoveryFields).containsKeys("step:tc-stopped", "step:tc-1", "step:bld-1")
                .doesNotContainKey("step:reply-1");
        long recoveryBytes = recoveryFields.entrySet().stream()
                .mapToLong(entry -> ProcessRecord.utf8(entry.getKey()) + ProcessRecord.utf8(entry.getValue())).sum();
        assertThat(recoveryBytes).isLessThanOrEqualTo(ProcessRecord.MAX_BYTES);
        store.ownDelivery(app, session -> assertThat(session.requestCancel(task.id())).isTrue());
        events.release(app, task.id());
        var recovery = coordinator(mock(GenerationRateLimitService.class));
        recovery.runOrRecover(task.id(), app);
        assertThat(runs.get()).isZero();
        var persisted = committed.get(task.id().toString()).path("processRecord");
        var savedItems = new java.util.HashMap<String, JsonNode>();
        persisted.path("items").forEach(item -> savedItems.put(item.path("id").asText(), item));
        assertThat(savedItems).hasSize(500).containsKey("reply-500").doesNotContainKey("reply-1");
        assertThat(persisted.path("truncated").booleanValue()).isTrue();
        assertThat(savedItems.get("tc-1").at("/detail/truncated").booleanValue()).isTrue();
        assertThat(savedItems.get("tc-overflow-35").at("/detail/output").asText()).isEqualTo(output);
        assertThat(savedItems.get("tc-stopped").path("status").asText()).isEqualTo("cancelled");
        assertThat(savedItems.get("tc-stopped").at("/detail/arguments").asText()).isEqualTo(args);
        assertThat(savedItems.get("tc-stopped").at("/detail/output").isNull()).isTrue();
        assertThat(savedItems.get("bld-1").at("/detail/log").asText()).isEqualTo(log);
        assertThat(savedItems.get("bld-2").path("status").asText()).isEqualTo("cancelled");
        assertThat(savedItems.get("bld-2").path("hasDetail").booleanValue()).isFalse();
        assertThat(savedItems.get("bld-2").path("detail").isNull()).isTrue();
        var replay = events.read(task.id(), cursor);
        var deferred = mapper.readTree(replay.getFirst().getValue().get("data"));
        assertThat(deferred.path("itemId").asText()).isEqualTo("tc-stopped");
        assertThat(deferred.path("phase").asText()).isEqualTo("tool_running");
        assertThat(deferred.path("hasDetail").booleanValue()).isTrue();
        assertThat(deferred.path("detailDeferred").booleanValue()).isTrue();
        assertThat(deferred.has("detail")).isFalse();
        assertThat(mapper.readTree(replay.get(2).getValue().get("data")).path("detail"))
                .isEqualTo(buildDone.path("detail"));
        assertThat(events.contains(task.id(), cursor)).isTrue();
        for (String key : List.of(stream, stream + ":terminal", stream + ":detail-budget", stream + ":recovery")) {
            assertThat(redis.getExpire(key)).isBetween(1790L, 1800L);
        }

        var subscriptions = subscriptions(recovery);
        try {
            var owner = new AtomicReference<>(User.builder().id(user).credentialVersion(0L).build());
            var sse = cancellationMvc(recovery, owner, subscriptions)
                    .perform(get("/app/chat/tasks/{taskId}/events", task.id()).header("Last-Event-ID", cursor)).andReturn();
            String body = responseStream(sse);
            assertThat(body).contains("id:" + replay.getFirst().getId().getValue(), "\"detailDeferred\":true",
                    ProcessRecord.compact(buildDone.path("detail")), "event:cancelled").doesNotContain("id:" + cursor + "\n");
        } finally {
            subscriptions.shutdown();
        }
        assertTerminalMatchesCommit(task.id(), "cancelled");
    }

    private void appendAuditStatus(TaskEventStreamService.Lease lease, ProcessSnapshot snapshot, ObjectNode payload) {
        assertThat(events.renew(lease)).isTrue();
        assertThat(events.appendStatus(lease, payload, snapshot.accept(payload))).isTrue();
    }

    @Test
    void commitsNearEightMebibytesAndBroadcastsOnlyTheLightProcess() throws Exception {
        var task = seedTask();
        var record = overBudgetProcess("success");
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            Files.writeString(staging(request).resolve("index.html"), NEW);
            var latest = audit("tc-latest", "completed", "{}", "实时输出");
            send(exchange, "tool_start", ProcessDetailBudgetTest.status(audit("tc-latest", "running", "{}", null)));
            send(exchange, "tool_result", ProcessDetailBudgetTest.status(latest));
            send(exchange, "completed", Map.of("content", BODY, "processRecord", record));
        });
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        var persisted = committed.get(task.id().toString()).path("processRecord");
        assertThat(ProcessRecord.bytes(persisted)).isBetween(ProcessRecord.MAX_BYTES - 190000, ProcessRecord.MAX_BYTES);
        assertThat(persisted.path("truncated").booleanValue()).isTrue();
        assertThat(persisted.path("items")).hasSize(record.path("items").size());
        assertThat(persisted.at("/items/0/detail/log").asText()).isEqualTo("构建日志");
        assertThat(persisted.at("/items/1/detail/truncated").booleanValue()).isTrue();
        assertThat(persisted.path("items").get(persisted.path("items").size() - 1).at("/detail/output").asText())
                .isEqualTo("\"".repeat(24000));
        var realtime = mapper.readTree(events.read(task.id(), "0-0").get(1).getValue().get("data"));
        assertThat(realtime.at("/detail/output").asText()).isEqualTo("实时输出");
        assertTerminalMatchesCommit(task.id(), "done");
    }

    private static ObjectNode overBudgetProcess(String outcome) {
        var record = ProcessDetailBudgetTest.record(outcome);
        String args = "\\".repeat(65536);
        String output = "\"".repeat(24000);
        var items = record.withArray("items").add(build(1, "completed", "构建日志"));
        int bytes = ProcessRecord.bytes(record);
        while (bytes <= ProcessRecord.MAX_BYTES) {
            var item = audit("tc-" + items.size(), "completed", args, output);
            items.add(item);
            bytes += ProcessRecord.bytes(item) + 1;
        }
        assertThat(ProcessRecord.bytes(record)).isGreaterThan(ProcessRecord.MAX_BYTES);
        return record;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rebudgetsSavedCandidateBeforeRecoverySubmitsIt(boolean cancellation) throws Exception {
        var task = seedTask();
        String outcome = cancellation ? "cancelled" : "failed";
        var record = overBudgetProcess(outcome);
        String original = mapper.writeValueAsString(new PythonAgentClient.CommitResult(
                task.id().toString(), outcome, BODY, null, record));
        store.ownDelivery(app, session -> {
            if (cancellation) {
                assertThat(session.requestCancel(task.id())).isTrue();
                session.prepareCancel(task.id(), original, Map.of());
            } else {
                session.prepareCommit(task.id(), original, "TEST", "待恢复", null, List.of(), false, List.of());
            }
        });
        var engine = coordinator(mock(GenerationRateLimitService.class));
        engine.runOrRecover(task.id(), app);
        var submitted = committed.get(task.id().toString()).path("processRecord");
        assertThat(ProcessRecord.bytes(submitted)).isLessThanOrEqualTo(ProcessRecord.MAX_BYTES);
        assertThat(submitted.path("truncated").booleanValue()).isTrue();
        assertThat(submitted.at("/items/0/detail/log").asText()).isEqualTo("构建日志");
        assertThat(submitted.path("items")).hasSize(record.path("items").size());
        assertThat(runs.get()).isZero();
        assertTerminalMatchesCommit(task.id(), cancellation ? "cancelled" : "business-error");
    }

    @ParameterizedTest
    @ValueSource(ints = {499, 500})
    void memorySettlementPreservesAllAuditStepsAtTheCapacityBoundary(int auditCount) throws Exception {
        addMemoryUser();
        var task = seedTask(List.of(), "audit-memory", Mode.ENABLED);
        var record = ProcessDetailBudgetTest.record("success");
        for (int i = 1; i <= auditCount; i++) {
            record.withArray("items").add(audit("tc-" + i, "completed", "{}", "输出"));
        }
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            Files.writeString(staging(request).resolve("index.html"), NEW);
            for (int i = 0; i < 3; i++) {
                send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "evict",
                        "hasDetail", false));
            }
            send(exchange, "completed", Map.of("content", BODY, "processRecord", record));
        });
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);
        var items = committed.get(task.id().toString()).at("/processRecord/items");
        assertThat(items).hasSize(500);
        for (int i = 0; i < auditCount; i++) {
            assertThat(items.get(i)).isEqualTo(record.withArray("items").get(i));
        }
        if (auditCount == 499) {
            assertThat(items.get(499).path("id").asText()).isEqualTo("agent-memory-3");
            assertThat(items.get(499).path("hasDetail").booleanValue()).isFalse();
            assertThat(items.get(499).has("detail")).isFalse();
        }
        assertTerminalMatchesCommit(task.id(), "done");
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 500})
    void recoversPersistedDeliveryAndCancellationCandidatesWithLegacySteps(int count) throws Exception {
        for (boolean cancellation : List.of(false, true)) {
            var task = seedTask(List.of(), "audit-recovery-" + cancellation);
            String outcome = cancellation ? "cancelled" : "failed";
            var record = ProcessDetailBudgetTest.record(outcome);
            for (int i = 1; i <= count; i++) {
                record.withArray("items").addObject().put("kind", "reply").put("id", "reply-" + i).put("text", "原有记录");
            }
            var candidate = new PythonAgentClient.CommitResult(task.id().toString(), outcome, BODY, null, record);
            String encoded = mapper.writeValueAsString(candidate);
            store.ownDelivery(app, session -> {
                if (cancellation) {
                    assertThat(session.requestCancel(task.id())).isTrue();
                    session.prepareCancel(task.id(), encoded, Map.of());
                } else {
                    session.prepareCommit(task.id(), encoded, "TEST", "待恢复", null, List.of(), false, List.of());
                }
            });
            coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);
            assertThat(committed.get(task.id().toString())).isEqualTo(mapper.readTree(encoded));
            assertTerminalMatchesCommit(task.id(), cancellation ? "cancelled" : "business-error");
        }
        assertThat(runs.get()).isZero();
    }

    @Test
    void failedCandidatePersistsReasonAlongsideModelOutput() throws Exception {
        GenerationTask task = seedTask();
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "failed", Map.of(
                    "content", BODY, "code", "BUILD_FAILED", "message", "Vue 构建失败（第 3 次）",
                    "processRecord", process("failed"), "buildResult", Map.of("success", false)));
        });
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(committed.get(task.id().toString()).path("content").asText())
                .isEqualTo("Vue 构建失败（第 3 次）\n\n" + BODY);
        assertTerminalMatchesCommit(task.id(), "business-error");
        assertThat(committed.get(task.id().toString()).path("processRecord")).isEqualTo(process("failed"));
    }

    @Test
    void existingUserMessageIsSettledEvenWhenTheSavedFailureCodeIsInvalidInput() throws Exception {
        GenerationTask task = seedTask();
        registered.put(task.id().toString(), task.message());
        String candidate = mapper.writeValueAsString(new PythonAgentClient.CommitResult(task.id().toString(),
                "failed", "旧失败", null, process("failed")));
        store.ownDelivery(app, session -> session.prepareCommit(task.id(), candidate, "INVALID_INPUT", "旧失败",
                null, List.of(), false, List.of()));
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(store.byId(task.id()).resultCommitted()).isTrue();
        assertThat(committed.get(task.id().toString()).path("content").asText()).isEqualTo("旧失败");
        assertThat(attempts.get()).isEqualTo(1);
        assertThat(registrationRequests.get()).isZero();
        assertTerminalMatchesCommit(task.id(), "business-error");
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejection-frame", "lost-frame-restart", "cancel-before-frame-restart"})
    void rejectedUserMessageIsNeverRegisteredAndSettlementRemainsReplayable(String scenario) throws Exception {
        GenerationTask task = seedTask();
        boolean receivedFrame = "rejection-frame".equals(scenario);
        boolean cancelled = "cancel-before-frame-restart".equals(scenario);
        skipGenerationRegistration.set(true);
        registrationError.set("INVALID_INPUT");
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            if (receivedFrame) {
                send(exchange, "failed", Map.of("code", "INVALID_INPUT", "message", "请修改输入后重试"));
            }
        });
        if (cancelled) {
            afterGeneration.set(() -> store.ownDelivery(app,
                    session -> assertThat(session.requestCancel(task.id())).isTrue()));
        }
        var before = coordinator(mock(GenerationRateLimitService.class));
        if (receivedFrame) {
            before.runOrRecover(task.id(), app);
        } else {
            crash.set(CrashPoint.BEFORE_HISTORY);
            assertThatThrownBy(() -> before.runOrRecover(task.id(), app)).isSameAs(CRASH);
            before.shutdown();
            assertThat(store.byId(task.id()).resultCommitted()).isFalse();
            assertThat(events.terminalId(task.id())).isNull();
            expireLease();
        }
        var after = coordinator(mock(GenerationRateLimitService.class));
        after.runOrRecover(task.id(), app);
        String terminalId = events.terminalId(task.id());
        assertThat(terminalId).isNotNull();
        after.runOrRecover(task.id(), app);
        assertThat(events.terminalId(task.id())).isEqualTo(terminalId);

        var saved = store.byId(task.id());
        assertThat(saved.status()).isEqualTo(cancelled ? GenerationTask.Status.CANCELLED : GenerationTask.Status.FAILED);
        assertThat(saved.failureCode()).isEqualTo(cancelled ? null : receivedFrame ? "INVALID_INPUT" : "GENERATION_FAILED");
        assertThat(saved.resultCommitted()).isTrue();
        assertThat(runs.get()).isEqualTo(1);
        assertThat(attempts.get()).isEqualTo(1);
        assertThat(registrationRequests.get()).isEqualTo(1);
        assertThat(registered).isEmpty();
        assertThat(committed).isEmpty();
        var terminal = events.read(task.id(), "0-0").getLast().getValue();
        assertThat(terminal.get("event")).isEqualTo(cancelled ? "cancelled" : "business-error");
        assertThat(mapper.readTree(terminal.get("data")).path("processRecord"))
                .isEqualTo(mapper.readTree(saved.commitPayload()).path("processRecord"));
        assertThat(terminal.get("data")).doesNotContain(task.message());
    }

    @Test
    void unrelatedRegistrationRejectionLeavesTheTaskRecoverable() {
        GenerationTask task = seedTask();
        skipGenerationRegistration.set(true);
        registrationError.set("OTHER");
        runScript.set((exchange, request) -> startEvents(exchange));
        var coordinator = coordinator(mock(GenerationRateLimitService.class));

        assertThatThrownBy(() -> coordinator.runOrRecover(task.id(), app))
                .isInstanceOfSatisfying(PythonAgentClient.AgentException.class,
                        error -> assertThat(error.status()).isEqualTo(422));
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.COMMITTING);
        assertThat(store.byId(task.id()).resultCommitted()).isFalse();
        assertThat(events.terminalId(task.id())).isNull();
        assertThat(registered).isEmpty();
        assertThat(committed).isEmpty();
    }

    @Test
    void invalidArtifactChangesTheOutcomeButKeepsTheAuthoritativeProcessAndBuildResult() throws Exception {
        GenerationTask task = seedTask();
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "completed", Map.of("content", BODY, "processRecord", process("success"),
                    "buildResult", Map.of("success", true)));
        });

        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).failureCode()).isEqualTo("INVALID_ARTIFACT");
        assertRejectedProcess(task.id());
    }

    @Test
    void deliveryFailureAfterRestartUsesTheSavedProcessEvenWhenRedisHasNoFrames() throws Exception {
        GenerationTask task = seedTask();
        Files.createDirectories(task.paths().current());
        Files.writeString(task.paths().current().resolve("index.html"), OLD);
        crash.set(CrashPoint.AFTER_BACKUP);
        var before = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> before.runOrRecover(task.id(), app)).isSameAs(CRASH);
        before.shutdown();
        assertThat(mapper.readTree(store.byId(task.id()).commitPayload()).path("processRecord"))
                .isEqualTo(process("success"));
        assertThat(redis.delete(prefix + "stream:" + task.id())).isTrue();

        manager.failDelivery = true;
        expireLease();
        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).failureCode()).isEqualTo("WORKSPACE_DELIVERY_FAILED");
        assertThat(task.paths().current().resolve("index.html")).hasContent(OLD);
        assertThat(runs.get()).isEqualTo(1);
        assertRejectedProcess(task.id());
    }

    @Test
    void abruptPythonEofKeepsTheProcessAlreadyReceived() throws Exception {
        GenerationTask task = seedTask();
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            send(exchange, "process_reply", Map.of("itemId", "reply-1", "text", "过程正文"));
            send(exchange, "build_status", Map.of("itemId", "bld-1", "attempt", 1, "phase", "building",
                    "label", "构建", "status", "running", "summary", "开始"));
            send(exchange, "build_status", Map.of("itemId", "bld-1", "attempt", 1, "phase", "building",
                    "label", "构建", "status", "completed", "summary", "已完成"));
            send(exchange, "delta", Map.of("text", "摘要开头"));
        });

        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).failureCode()).isEqualTo("GENERATION_FAILED");
        assertTerminalMatchesCommit(task.id(), "business-error");
        var saved = committed.get(task.id().toString());
        assertThat(saved.path("content").asText()).isEqualTo("生成任务提前中断\n\n摘要开头");
        assertThat(saved.at("/processRecord/items/0/text").asText()).isEqualTo("过程正文");
        assertThat(saved.at("/processRecord/items/1/status").asText()).isEqualTo("completed");
        assertThat(saved.at("/processRecord/items/1/summary").asText()).isEqualTo("已完成");
        assertThat(saved.at("/processRecord/items")).hasSize(2);
    }

    @Test
    void interruptedRecoveryRetriesAReadFailureAndFoldsAllRetainedPages() throws Exception {
        GenerationTask task = seedTask();
        store.admission(app, session -> {
            session.start(task.id());
            return null;
        });
        String streamKey = prefix + "stream:" + task.id();
        redis.opsForValue().set(streamKey, "模拟读取错误");
        var recovery = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> recovery.runOrRecover(task.id(), app)).hasStackTraceContaining("WRONGTYPE");
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.RUNNING);
        assertThat(store.byId(task.id()).commitPayload()).isNull();
        assertThat(committed).isEmpty();

        redis.delete(streamKey);
        expireLease();
        var prior = events.acquire(app, task.id());
        assertThat(prior).isNotNull();
        events.append(prior, "status", Map.of("phase", "tool_running", "itemId", "tc-first",
                "toolName", "writeFile", "label", "写入文件", "target", "index.html"), false);
        for (int i = 1; i <= 201; i++) {
            events.append(prior, "status", Map.of("phase", "process_reply", "itemId", "reply-" + i,
                    "text", i == 1 ? "😀".repeat(2001) : "过程"), false);
        }
        events.append(prior, "status", Map.of("phase", "tool_completed", "itemId", "tc-first",
                "summary", "字".repeat(501)), false);
        events.release(app, task.id());

        recovery.runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).failureCode()).isEqualTo("GENERATION_INTERRUPTED");
        assertTerminalMatchesCommit(task.id(), "business-error");
        var saved = committed.get(task.id().toString()).path("processRecord");
        assertThat(saved.path("outcome").asText()).isEqualTo("failed");
        assertThat(saved.path("durationMs").longValue()).isPositive();
        var items = saved.path("items");
        assertThat(items).hasSize(202);
        assertThat(items.get(0).path("id").asText()).isEqualTo("tc-first");
        assertThat(items.get(0).path("status").asText()).isEqualTo("completed");
        assertThat(items.get(0).path("target").asText()).isEqualTo("index.html");
        assertThat(items.get(0).path("summary").asText()).isEqualTo("字".repeat(500));
        assertThat(items.get(1).path("text").asText()).isEqualTo("😀".repeat(2000));
        assertThat(items.get(201).path("id").asText()).isEqualTo("reply-201");
        assertThat(runs.get()).isZero();
    }

    @Test
    void expiredRunningOwnerCannotDeliverEvenAfterTheSameTaskIsRecovered() throws Exception {
        GenerationTask task = seedTask();
        var ran = new CountDownLatch(1);
        var releasePython = new CountDownLatch(1);
        runScript.set((exchange, request) -> {
            startEvents(exchange);
            Files.writeString(staging(request).resolve("index.html"), NEW);
            ran.countDown();
            waitFor(releasePython);
            send(exchange, "delta", Map.of("text", "stale"));
            send(exchange, "completed", Map.of("content", BODY));
        });
        var old = coordinator(mock(GenerationRateLimitService.class));
        var recovery = coordinator(mock(GenerationRateLimitService.class));
        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = caller.submit(() -> old.runOrRecover(task.id(), app));
            try {
                assertThat(ran.await(10, TimeUnit.SECONDS)).isTrue();
                expireLease();
                recovery.runOrRecover(task.id(), app);
            } finally {
                releasePython.countDown();
            }
            running.get(10, TimeUnit.SECONDS);
        }
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(task.paths().current()).doesNotExist();
        assertThat(runs.get()).isEqualTo(1);
        assertThat(committed).hasSize(1);
        var frames = events.read(task.id(), "0-0");
        assertThat(frames).noneMatch(event -> event.getValue().get("data").contains("stale"));
        assertThat(frames.getLast().getValue().get("data")).contains("GENERATION_INTERRUPTED");
    }

    @Test
    void committingTaskKeepsDeliveryAuthorityAfterRedisExpiryAndBlocksAnotherSubmission() throws Exception {
        GenerationTask task = seedTask();
        manager.holdDelivery = true;
        var active = coordinator(mock(GenerationRateLimitService.class));
        var other = coordinator(mock(GenerationRateLimitService.class));
        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var committing = caller.submit(() -> active.runOrRecover(task.id(), app));
            try {
                assertThat(manager.insideMove.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.COMMITTING);
                expireLease();
                other.runOrRecover(task.id(), app);
                var collision = other.submit(app, "second", "collision", user);
                assertThat(collision.conflict()).isTrue();
                assertThat(collision.taskId()).isEqualTo(task.id());
                assertThat(jdbc.queryForObject("SELECT count(*) FROM generation_task WHERE app_id=?", Integer.class, app))
                        .isEqualTo(1);
            } finally {
                manager.allowMove.countDown();
            }
            committing.get(10, TimeUnit.SECONDS);
        }
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        assertThat(task.paths().current().resolve("index.html")).hasContent(NEW);
        assertThat(events.read(task.id(), "0-0").getLast().getValue().get("event")).isEqualTo("done");
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void missingPythonUserMessageIsRegisteredOnlyForConfirmed404AndNeverRestartsGeneration() throws Exception {
        GenerationTask task = seedTask();
        Files.createDirectories(task.paths().staging());

        coordinator(mock(GenerationRateLimitService.class)).runOrRecover(task.id(), app);

        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(runs.get()).isZero();
        assertThat(registrationRequests.get()).isEqualTo(1);
        assertThat(registered).containsEntry(task.id().toString(), "原始用户消息");
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(committed).hasSize(1);
        assertThat(committed.get(task.id().toString()).path("status").asText()).isEqualTo("failed");
        assertThat(store.byId(task.id()).failureCode()).isEqualTo("WORKSPACE_FAILED");
        assertTerminalMatchesCommit(task.id(), "business-error");
        assertThat(committed.get(task.id().toString()).at("/processRecord/outcome").asText()).isEqualTo("failed");
        assertThat(task.paths().current()).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedSubmissionDoesNotBindImagesUseQuotaCreateTasksOrWriteHistory(boolean direct) {
        long image = user + 10;
        insertImage(image, null);
        var quota = mock(GenerationRateLimitService.class);
        var coordinator = direct
                ? new GenerationTaskCoordinator(store, events, manager, quota, agent, mapper, writeBarrier, cos,
                        new WorkspaceFiles(new com.zdan.paimengaicodemother.config.ChatImageProperties("", 900)))
                : coordinator(quota);
        if (direct) {
            coordinators.add(coordinator);
        }

        assertThatThrownBy(() -> coordinator.submit(app, "😀".repeat(500) + "字", "too-long", user, List.of(image)))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode());
                    assertThat(error).hasMessage("输入内容过长，不要超过 1000 字");
                });
        assertThatThrownBy(() -> coordinator.submit(app, "预检不可用", "unavailable", user, List.of(image)))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(ErrorCode.OPERATION_ERROR.getCode());
                    assertThat(error).hasMessageContaining("稍后重试");
                });

        verifyNoInteractions(quota);
        assertThat(store.activeOrRecent(app)).isNull();
        assertThat(boundApp(image)).isNull();
        assertThat(runs.get()).isZero();
        assertThat(attempts.get()).isZero();
        assertThat(registrationRequests.get()).isZero();
        assertThat(registered).isEmpty();
        assertThat(committed).isEmpty();
        assertThat(manager.directPaths(app, "html").current()).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"被拒绝", "预检不可用", "正常输入"})
    void secondAdmissionReplaysDuplicatesAndReturnsActiveTaskBeforeValidationResult(String input) throws Exception {
        String delayedPrompt = "被拒绝".equals(input) ? "字".repeat(1001) : input;
        var validating = new CountDownLatch(2);
        var releaseValidation = new CountDownLatch(1);
        var finishRun = new CountDownLatch(1);
        beforeValidation.set(message -> {
            if (message.equals(delayedPrompt)) {
                validating.countDown();
                waitFor(releaseValidation);
            }
        });
        runScript.set((exchange, request) -> {
            waitFor(finishRun);
            completeNormally(exchange, request);
        });
        var quota = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(quota);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var same = callers.submit(() -> coordinator.submit(app, delayedPrompt, "same", user));
            var other = callers.submit(() -> coordinator.submit(app, delayedPrompt, "other", user));
            UUID taskId;
            try {
                assertThat(validating.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(barrierEntries().entrySet().stream()
                        .filter(entry -> entry.getKey().toString().startsWith("active:"))
                        .map(entry -> entry.getValue().toString()))
                        .hasSize(2).allMatch(value -> value.endsWith(" generation.submit:" + app));
                var fresh = callers.submit(() -> coordinator.submit(app, "先创建", "same", user)).get(5, TimeUnit.SECONDS);
                taskId = fresh.taskId();
                assertThat(taskId).isNotNull();
                assertThat(fresh.reused()).isFalse();
                releaseValidation.countDown();
                var replay = same.get(5, TimeUnit.SECONDS);
                assertThat(replay.taskId()).isEqualTo(taskId);
                assertThat(replay.reused()).isTrue();
                var conflict = other.get(5, TimeUnit.SECONDS);
                assertThat(conflict.taskId()).isEqualTo(taskId);
                assertThat(conflict.conflict()).isTrue();
            } finally {
                releaseValidation.countDown();
                finishRun.countDown();
            }
            awaitTerminal(taskId);
        }
        verify(quota).acquire();
        assertThat(runs.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void secondAdmissionRejectsAChangedFirstPromptOrImageOwnership(boolean changePrompt) throws Exception {
        long image = user + 10;
        long otherApp = app + 1;
        addApp(otherApp);
        insertImage(image, null);
        var validating = new CountDownLatch(1);
        var releaseValidation = new CountDownLatch(1);
        beforeValidation.set(message -> {
            if ("init".equals(message)) {
                validating.countDown();
                waitFor(releaseValidation);
            }
        });
        var quota = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(quota);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var request = callers.submit(() -> assertThatThrownBy(
                    () -> coordinator.submit(app, "", "init:" + app, user, List.of(image)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getCode()).isEqualTo(
                                    (changePrompt ? ErrorCode.OPERATION_ERROR : ErrorCode.NO_AUTH_ERROR).getCode())));
            try {
                assertThat(validating.await(5, TimeUnit.SECONDS)).isTrue();
                if (changePrompt) {
                    jdbc.update("UPDATE app SET \"initPrompt\" = ? WHERE id = ?", "新首轮文本", app);
                } else {
                    jdbc.update("UPDATE user_image_attachment SET app_id = ? WHERE id = ?", otherApp, image);
                }
                releaseValidation.countDown();
                request.get(5, TimeUnit.SECONDS);
            } finally {
                releaseValidation.countDown();
            }
        }
        verifyNoInteractions(quota);
        assertThat(store.activeOrRecent(app)).isNull();
        assertThat(runs.get()).isZero();
    }

    @Test
    void initializationHistoryConflictAndDeletionDoNotConsumeQuota() {
        var rate = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(rate);
        registered.put("migrated", "legacy");
        var conflict = coordinator.submit(app, "init", "init:" + app, user);
        assertThat(conflict.code()).isEqualTo("HISTORY_EXISTS");
        assertThat(conflict.taskId()).isNull();
        assertThat(conflict.conflict()).isTrue();

        assertThat(coordinator.deleteApp(app)).isTrue();
        assertThatThrownBy(() -> coordinator.submit(app, "regular", "different", user))
                .isInstanceOf(BusinessException.class).hasMessageContaining("删除");
        await().atMost(WAIT).until(() -> store.pendingHistoryDeletions().stream().noneMatch(id -> id == app));
        verifyNoInteractions(rate);
        assertThat(runs.get()).isZero();
    }

    @Test
    void initializationHistoryTimeoutLeavesQuotaAndTaskTableUntouched() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        getHistoryHook.set(() -> {
            entered.countDown();
            waitFor(release);
        });
        var rate = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(rate);
        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var request = caller.submit(() -> assertThatThrownBy(
                    () -> coordinator.submit(app, "init", "init:" + app, user))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("稍后重试"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                request.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        verifyNoInteractions(rate);
        assertThat(coordinator.active(app, user)).isNull();
        assertThat(runs.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 409, 503})
    void unrelatedCommitErrorsKeepTheTaskCommittingAndDoNotRegisterMissingHistory(int httpStatus) throws Exception {
        GenerationTask task = seedTask();
        Files.createDirectories(task.paths().staging());
        forcedCommitStatus.set(httpStatus);

        var active = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> active.runOrRecover(task.id(), app)).isInstanceOf(PythonAgentClient.AgentException.class);
        assertThat(store.byId(task.id()).status()).isEqualTo(GenerationTask.Status.COMMITTING);
        assertThat(store.byId(task.id()).resultCommitted()).isFalse();
        assertThat(registrationRequests.get()).isZero();
        assertThat(runs.get()).isZero();
        assertThat(active.submit(app, "new", "another", user).taskId()).isEqualTo(task.id());
        assertThat(events.read(task.id(), "0-0")).noneMatch(frame -> frame.getValue().get("event").equals("business-error"));
    }

    @Test
    void submissionRacingWithAnInProgressHistoryDeletionSeesTheDeletedApp() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        deleteHistoryHook.set(() -> {
            entered.countDown();
            waitFor(release);
        });
        var rate = mock(GenerationRateLimitService.class);
        var coordinator = coordinator(rate);
        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            assertThat(coordinator.deleteApp(app)).isTrue();
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var submission = caller.submit(() -> assertThatThrownBy(
                        () -> coordinator.submit(app, "regular", "different", user))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("删除"));
                release.countDown();
                submission.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        verifyNoInteractions(rate);
        assertThat(runs.get()).isZero();
    }

    @Test
    void userRegistrationKeepsItsRouteAndRejectsWritesWhilePaused() throws Exception {
        var users = mock(UserService.class);
        when(users.userRegister(anyString(), anyString(), anyString())).thenReturn(user);
        var proxy = new AspectJProxyFactory(new UserController(users));
        proxy.addAspect(new WriteAdmissionAspect(writeBarrier));
        var mvc = MockMvcBuilders.standaloneSetup((UserController) proxy.getProxy())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String body = mapper.writeValueAsString(Map.of("userAccount", "fixture-user",
                "userPassword", "fixture-password", "checkPassword", "fixture-password"));
        MvcResult accepted = mvc.perform(post("/user/register").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andReturn();
        assertThat(mapper.readTree(accepted.getResponse().getContentAsByteArray()).path("code").asInt()).isZero();

        pauseWrites();
        MvcResult rejected = mvc.perform(post("/user/register").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andReturn();
        assertThat(mapper.readTree(rejected.getResponse().getContentAsByteArray()).path("code").asInt()).isNotZero();
        verify(users).userRegister("fixture-user", "fixture-password", "fixture-password");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicationHandsOffToScreenshotWhilePausedAndRecordsWriteFailure(boolean failScreenshot) throws Exception {
        var publishing = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var screenshotting = new CountDownLatch(1);
        var saveCover = new CountDownLatch(1);
        var screenshots = mock(ScreenshotService.class);
        when(screenshots.generateAndUploadScreenshot(anyString())).thenAnswer(call -> {
            screenshotting.countDown();
            waitFor(saveCover);
            if (failScreenshot) {
                throw new IllegalStateException("模拟封面生成失败");
            }
            return "https://example.invalid/cover";
        });
        var files = new WorkspaceFiles(new com.zdan.paimengaicodemother.config.ChatImageProperties("", 900));
        var publication = new WorkspacePublicationService(store, workspace, files, writeBarrier) {
            @Override
            void prepareFiles(Path destination, List<WorkspaceFiles.Entry> artifacts) throws IOException {
                publishing.countDown();
                waitFor(publish);
                super.prepareFiles(destination, artifacts);
            }
        };
        var appService = new AppServiceImpl(null, screenshots, agent, null, publication,
                new DeployProperties("http://127.0.0.1", "http://localhost:5173"),
                writeBarrier, new DataSourceTransactionManager(db)) {
            @Override
            public App getById(Serializable id) {
                var row = new App();
                row.setId((Long) id);
                row.setUserId(user);
                row.setCodeGenType("html");
                return row;
            }

            @Override
            public boolean updateById(App row) {
                if (row.getCover() != null) {
                    return jdbc.update("UPDATE app SET cover = ? WHERE id = ?", row.getCover(), row.getId()) == 1;
                }
                return jdbc.update("UPDATE app SET \"deployKey\" = ? WHERE id = ?",
                        row.getDeployKey(), row.getId()) == 1;
            }
        };
        Path project = Files.createDirectories(workspace.getCodeOutputRootDir().resolve("html_" + app));
        Files.writeString(project.resolve("index.html"), NEW);
        WorkspaceGitFixture.commit(project, "有效发布版本");
        WorkspaceGitFixture.receipt(jdbc, app, user, "html", project, null);
        var owner = new User();
        owner.setId(user);
        var otherInstance = new WriteBarrier(redis, prefix + "barrier");

        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var response = caller.submit(() -> appService.deployApp(app, owner, "localhost"));
            try {
                assertThat(publishing.await(10, TimeUnit.SECONDS)).isTrue();
                String epoch = pauseWrites();
                assertThatThrownBy(() -> otherInstance.begin("new.write")).isInstanceOf(WriteBarrier.Paused.class);
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");

                publish.countDown();
                assertThat(screenshotting.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(response.get(10, TimeUnit.SECONDS)).isNotBlank();
                assertThat(jdbc.queryForObject("SELECT cover FROM app WHERE id = ?", String.class, app)).isNull();
                assertThat(barrierEntries().values()).anyMatch(value -> value.toString().contains("app.screenshot:" + app));
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");

                saveCover.countDown();
                if (failScreenshot) {
                    await().atMost(WAIT).untilAsserted(() -> assertThat(barrierEntries().keySet())
                            .anyMatch(key -> key.toString().startsWith("failed:")));
                    assertThat(jdbc.queryForObject("SELECT cover FROM app WHERE id = ?", String.class, app)).isNull();
                    assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");
                } else {
                    await().atMost(WAIT).untilAsserted(() -> assertThat(barrierEntries()).hasSize(2));
                    assertThat(jdbc.queryForObject("SELECT cover FROM app WHERE id = ?", String.class, app))
                            .isEqualTo("https://example.invalid/cover");
                    assertThat(barrierCommand("seal", epoch)).matches("[0-9]+[.][0-9]{6}");
                    assertThat(otherInstance.recover("old-scan")).isNull();
                }
            } finally {
                publish.countDown();
                saveCover.countDown();
            }
        }
    }

    @Test
    void appDeletionSurvivesPauseAndRetainsPendingHistoryUntilRecoveryCommits() throws Exception {
        var admissionHeld = new CountDownLatch(1);
        var releaseAdmission = new CountDownLatch(1);
        var firstDeletion = new CountDownLatch(1);
        var releaseDeletion = new CountDownLatch(1);
        var coordinator = coordinator(mock(GenerationRateLimitService.class));
        forcedDeleteStatus.set(503);
        deleteHistoryHook.set(() -> {
            firstDeletion.countDown();
            waitFor(releaseDeletion);
        });
        try (var caller = Executors.newVirtualThreadPerTaskExecutor()) {
            var lock = caller.submit(() -> store.admission(app, session -> {
                admissionHeld.countDown();
                waitFor(releaseAdmission);
                return null;
            }));
            try {
                assertThat(admissionHeld.await(10, TimeUnit.SECONDS)).isTrue();
                var deletion = caller.submit(() -> coordinator.deleteApp(app));
                await().atMost(WAIT).untilAsserted(() -> assertThat(barrierEntries().values())
                        .anyMatch(value -> value.toString().contains("app.delete:" + app)));
                String epoch = pauseWrites();
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");
                releaseAdmission.countDown();
                lock.get(10, TimeUnit.SECONDS);
                assertThat(firstDeletion.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(deletion.get(10, TimeUnit.SECONDS)).isTrue();
                assertThat(store.pendingHistoryDeletions()).contains(app);
                assertThat(barrierCommand("seal", epoch)).isEqualTo("busy");

                releaseDeletion.countDown();
                await().atMost(WAIT).untilAsserted(() -> assertThat(barrierEntries()).hasSize(2));
                assertThat(store.pendingHistoryDeletions()).contains(app);

                forcedDeleteStatus.set(0);
                coordinator(mock(GenerationRateLimitService.class)).startRecovery();
                await().atMost(WAIT).untilAsserted(() -> {
                    assertThat(store.pendingHistoryDeletions()).doesNotContain(app);
                    assertThat(barrierEntries()).hasSize(2);
                });
                assertThat(barrierCommand("seal", epoch)).matches("[0-9]+[.][0-9]{6}");
            } finally {
                releaseAdmission.countDown();
                releaseDeletion.countDown();
            }
        }
    }

    private String pauseWrites() {
        String epoch = UUID.randomUUID().toString();
        assertThat(barrierCommand("pause", epoch)).isEqualTo(epoch);
        return epoch;
    }

    private Map<Object, Object> barrierEntries() {
        return redis.opsForHash().entries(prefix + "barrier:writes");
    }

    private void expireLease() {
        assertThat(redis.expire(prefix + "lease:" + app, Duration.ofMillis(50))).isTrue();
        assertThat(redis.expire(prefix + "lease:" + app + ":fence", Duration.ofMillis(50))).isTrue();
        await().pollInterval(Duration.ofMillis(15)).atMost(WAIT)
                .until(() -> !Boolean.TRUE.equals(redis.hasKey(prefix + "lease:" + app)));
    }

    private GenerationTask seedTask() {
        return seedTask(List.of());
    }

    private GenerationTask seedTask(List<Long> images) {
        return seedTask(images, "request");
    }

    private GenerationTask seedTask(List<Long> images, String requestId) {
        return seedTask(images, requestId, Mode.LEGACY);
    }

    private GenerationTask seedTask(List<Long> images, String requestId, Mode mode) {
        UUID id = UUID.randomUUID();
        var task = new GenerationTask(id, app, user, requestId, "html", "原始用户消息", GenerationTask.Status.RUNNING,
                null, null, null, null, manager.paths(app, "html", id), null, false, false);
        store.admission(app, session -> {
            session.create(task, images, () -> { }, mode);
            return null;
        });
        return task;
    }

    private String insertImage(long id, Long appId) {
        String key = "chat-attachments/" + UUID.randomUUID() + ".png";
        jdbc.update("""
                INSERT INTO user_image_attachment (id, user_id, app_id, object_key, mime_type, size_bytes, width, height)
                VALUES (?, ?, ?, ?, 'image/png', 75, 2, 2)
                """, id, user, appId, key);
        return key;
    }

    private Long boundApp(long imageId) {
        return jdbc.queryForObject("SELECT app_id FROM user_image_attachment WHERE id = ?", Long.class, imageId);
    }

    private boolean published(long imageId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT published_at IS NOT NULL FROM user_image_attachment WHERE id = ?
                """, Boolean.class, imageId));
    }

    private GenerationTaskCoordinator coordinator(GenerationRateLimitService rate) {
        return coordinator(rate, store);
    }

    private GenerationTaskCoordinator coordinator(GenerationRateLimitService rate, GenerationTaskStore taskStore) {
        var coordinator = new GenerationTaskCoordinator(taskStore, events, manager, rate, agent, mapper, writeBarrier, cos);
        coordinators.add(coordinator);
        return coordinator;
    }

    private String barrierCommand(String... arguments) {
        return redis.execute(barrierScript, List.of(prefix + "barrier:writes"), (Object[]) arguments);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void manualMemoryAndAgentShareVersionsAndNextTaskReadsClearedRegion(boolean manualFirst) throws Exception {
        addMemoryUser();
        memoryMode.set(Mode.ENABLED);
        var profile = new UserProfileMemoryService(db);
        profile.save(user, "userPortrait", "保留画像", "0");
        var firstSnapshot = new AtomicReference<JsonNode>();
        var started = new CountDownLatch(1);
        var mayCommit = new CountDownLatch(1);
        runScript.set((exchange, body) -> {
            firstSnapshot.set(body.at("/memory/userPreference"));
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "correct"));
            started.countDown();
            waitFor(mayCommit);
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "memoryChanges",
                    List.of(Map.of("region", "userPreference", "version", 0, "text", "Agent 的偏好"))));
        });

        var engine = coordinator(mock(GenerationRateLimitService.class));
        var first = engine.submit(app, "更新偏好", "memory-write-order", user).taskId();
        UserProfileMemoryService.SavedMemory manual;
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(firstSnapshot.get().path("text").asText()).isEqualTo("初始偏好");
            assertThat(firstSnapshot.get().path("version").asLong()).isZero();
            if (manualFirst) {
                manual = profile.save(user, "userPreference", "我的偏好", "0");
                mayCommit.countDown();
                awaitTerminal(first);
            } else {
                mayCommit.countDown();
                awaitTerminal(first);
                assertThat(preference()).isEqualTo("Agent 的偏好");
                manual = profile.save(user, "userPreference", "我的偏好", "0");
            }
        } finally {
            mayCommit.countDown();
        }
        assertThat(manual.overwritten()).isEqualTo(!manualFirst);
        assertThat(memoryOutcomes(first).path("userPreference").asText())
                .isEqualTo(manualFirst ? "conflict" : "saved");
        assertThat(preference()).isEqualTo("我的偏好");
        var seen = new AtomicReference<JsonNode>();
        runScript.set((exchange, body) -> {
            seen.set(body.path("memory"));
            startEvents(exchange);
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true));
        });

        awaitTerminal(engine.submit(app, "查看偏好", "memory-manual-next", user).taskId());
        assertThat(seen.get().at("/userPreference/text").asText()).isEqualTo("我的偏好");
        assertThat(seen.get().at("/userPreference/version").asText()).isEqualTo(manual.version());

        var cleared = profile.save(user, "userPreference", "", manual.version());
        awaitTerminal(engine.submit(app, "查看清空后的偏好", "memory-cleared-next", user).taskId());
        assertThat(seen.get().at("/userPreference/text").asText()).isEmpty();
        assertThat(seen.get().at("/userPreference/version").asText()).isEqualTo(cleared.version());
        assertThat(seen.get().at("/userPortrait/text").asText()).isEqualTo("保留画像");
        assertThat(seen.get().at("/userPortrait/version").asInt()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memoryChatSkipsDeliveryOnEmptyAndVueWorkspaces(boolean vue) throws Exception {
        addMemoryUser();
        memoryMode.set(Mode.ENABLED);
        Path current = workspace.getCodeOutputRootDir().resolve((vue ? "vue_project_" : "html_") + app);
        if (vue) {
            jdbc.update("UPDATE app SET \"codeGenType\" = 'vue_project' WHERE id = ?", app);
            Files.createDirectories(current.resolve("dist"));
            Files.createDirectories(current.resolve("node_modules"));
            Files.writeString(current.resolve("dist/index.html"), OLD);
            Files.writeString(current.resolve("node_modules/dependency"), "已有依赖");
        }
        var posted = new AtomicReference<JsonNode>();
        runScript.set((exchange, body) -> {
            posted.set(body);
            startEvents(exchange);
            send(exchange, "delta", Map.of("text", BODY));
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "forget"));
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "compress"));
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "processRecord", process("success"),
                    "memoryChanges", List.of(Map.of("region", "userPreference", "version", 0, "text", ""))));
        });

        var engine = coordinator(mock(GenerationRateLimitService.class));
        UUID task = engine.submit(app, "忘记偏好", "memory-chat", user).taskId();
        awaitTerminal(task);

        assertThat(posted.get().path("memory")).isEqualTo(mapper.readTree("""
                {"mode":"enabled","app":{"text":"","version":0},"userPreference":{"text":"初始偏好","version":0},
                "userPortrait":{"text":"","version":0}}
                """));
        assertThat(store.byId(task).status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
        assertThat(store.byId(task).chatOnly()).isTrue();
        assertThat(verificationRequests.get()).isZero();
        if (vue) {
            assertThat(current.resolve("dist/index.html")).hasContent(OLD);
            assertThat(current.resolve("node_modules/dependency")).hasContent("已有依赖");
        } else {
            assertThat(current).doesNotExist();
        }
        assertThat(preference()).isEmpty();
        assertThat(preferenceVersion()).isEqualTo(1);
        assertThat(memoryOutcomes(task).path("userPreference").asText()).isEqualTo("saved");
        var history = committed.get(task.toString());
        assertThat(history.path("content").asText()).contains("个人偏好（忘记、压缩）已保存");
        assertThat(history.at("/processRecord/items/1/summary").asText()).contains("忘记", "已保存");
        assertThat(history.at("/processRecord/items/2/summary").asText()).contains("压缩", "已保存");
        assertTerminalMatchesCommit(task, "done");
    }

    @Test
    void concurrentAppsSettleUserRegionsIndependentlyAndKeepSiteDelivery() throws Exception {
        addMemoryUser();
        addApp(app + 1);
        memoryMode.set(Mode.ENABLED);
        var snapshots = new ConcurrentHashMap<String, JsonNode>();
        var bothRunning = new CountDownLatch(2);
        var firstMayCommit = new CountDownLatch(1);
        var secondMayCommit = new CountDownLatch(1);
        runScript.set((exchange, body) -> {
            String appId = body.path("appId").asText();
            boolean first = appId.equals(Long.toString(app));
            snapshots.put(appId, body.path("memory"));
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "correct"));
            bothRunning.countDown();
            if (first) {
                waitFor(firstMayCommit);
                send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "memoryChanges",
                        List.of(Map.of("region", "userPreference", "version", 0, "text", "应用一偏好"))));
            } else {
                waitFor(secondMayCommit);
                Files.writeString(staging(body).resolve("index.html"), NEW);
                send(exchange, "memory-staged", Map.of("region", "userPortrait", "operation", "add"));
                send(exchange, "completed", Map.of("content", BODY, "memoryChanges", List.of(
                        Map.of("region", "userPreference", "version", 0, "text", "应用二偏好"),
                        Map.of("region", "userPortrait", "version", 0, "text", "跨应用画像"))));
            }
        });
        var engine = coordinator(mock(GenerationRateLimitService.class));
        var first = engine.submit(app, "更新偏好", "memory-first-app", user).taskId();
        var second = engine.submit(app + 1, "改站和更新记忆", "memory-second-app", user).taskId();
        try {
            assertThat(bothRunning.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(snapshots.get(Long.toString(app)).path("userPreference"))
                    .isEqualTo(snapshots.get(Long.toString(app + 1)).path("userPreference"));
            firstMayCommit.countDown();
            awaitTerminal(first);
            secondMayCommit.countDown();
            awaitTerminal(second);
        } finally {
            firstMayCommit.countDown();
            secondMayCommit.countDown();
        }
        assertThat(preference()).isEqualTo("应用一偏好");
        assertThat(preferenceVersion()).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT "agUserPortrait" FROM public."user" WHERE id = ? AND "agUserPortraitVersion" = 1
                """, String.class, user)).isEqualTo("跨应用画像");
        assertThat(memoryOutcomes(first)).isEqualTo(mapper.readTree("{\"userPreference\":\"saved\"}"));
        assertThat(memoryOutcomes(second)).isEqualTo(mapper.readTree(
                "{\"userPreference\":\"conflict\",\"userPortrait\":\"saved\"}"));
        assertThat(store.byId(second).paths().current().resolve("index.html")).hasContent(NEW);
        assertThat(committed.get(second.toString()).path("content").asText())
                .contains("个人偏好（更正）有版本冲突", "用户画像（新增）已保存")
                .doesNotContain("应用二偏好", "跨应用画像");
        assertTerminalMatchesCommit(second, "done");
    }

    @ParameterizedTest
    @ValueSource(strings = {"python", "build", "delivery"})
    void generationAndDeliveryFailuresDiscardMemory(String failure) throws Exception {
        addMemoryUser();
        memoryMode.set(Mode.ENABLED);
        if (failure.equals("build")) {
            jdbc.update("UPDATE app SET \"codeGenType\" = 'vue_project' WHERE id = ?", app);
        }
        if (failure.equals("delivery")) {
            manager.failDelivery = true;
            Path current = workspace.getCodeOutputRootDir().resolve("html_" + app);
            Files.createDirectories(current);
            Files.writeString(current.resolve("index.html"), OLD);
        }
        runScript.set((exchange, body) -> {
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "add"));
            var change = List.of(Map.of("region", "userPreference", "version", 0, "text", "不可提交的候选"));
            if (failure.equals("python")) {
                send(exchange, "failed", Map.of("content", BODY, "memoryChanges", change,
                        "processRecord", process("failed")));
            } else {
                Path stage = staging(body);
                if (failure.equals("build")) {
                    stage = Files.createDirectory(stage.resolve("dist"));
                }
                Files.writeString(stage.resolve("index.html"), NEW);
                send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "memoryChanges", change,
                        "processRecord", process("success")));
            }
        });
        var engine = coordinator(mock(GenerationRateLimitService.class));
        UUID task = engine.submit(app, "改站并记住", "memory-failure", user).taskId();
        awaitTerminal(task);
        assertThat(store.byId(task).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertThat(store.byId(task).failureCode()).isEqualTo(switch (failure) {
            case "python" -> "GENERATION_FAILED";
            case "build" -> "INVALID_ARTIFACT";
            default -> "WORKSPACE_DELIVERY_FAILED";
        });
        assertThat(preference()).isEqualTo("初始偏好");
        assertThat(preferenceVersion()).isZero();
        if (failure.equals("delivery")) {
            assertThat(store.byId(task).paths().current().resolve("index.html")).hasContent(OLD);
        }
        assertThat(memoryOutcomes(task).path("userPreference").asText()).isEqualTo("discarded");
        assertThat(store.byId(task).commitPayload()).contains("已丢弃").doesNotContain("不可提交的候选");
        assertTerminalMatchesCommit(task, "business-error");
    }

    @Test
    void cancellingAfterPublishedMemoryStageReplaysDiscardedResult() throws Exception {
        addMemoryUser();
        memoryMode.set(Mode.ENABLED);
        var release = new CountDownLatch(1);
        runScript.set((exchange, body) -> {
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "evict"));
            waitFor(release);
        });
        var engine = coordinator(mock(GenerationRateLimitService.class));
        UUID task = engine.submit(app, "更新偏好", "memory-cancel", user).taskId();
        try {
            await().atMost(WAIT).until(() -> events.available(task));
            var stage = events.read(task, "0-0").getFirst().getValue();
            assertThat(stage.get("event")).isEqualTo("status");
            assertThat(mapper.readTree(stage.get("data")).path("toolName").asText()).isEqualTo("agentMemory");
            assertThat(stage.get("data")).contains("淘汰", "已暂存").doesNotContain("初始偏好");
            assertThat(store.byId(task).memoryStages()).hasSize(1);
            engine.cancel(task, User.builder().id(user).userRole(UserConstant.DEFAULT_ROLE).build());
        } finally {
            release.countDown();
        }
        awaitTerminal(task);
        assertThat(preferenceVersion()).isZero();
        assertThat(memoryOutcomes(task).path("userPreference").asText()).isEqualTo("discarded");
        assertThat(committed.get(task.toString()).path("content").asText())
                .contains("已停止生成", "个人偏好（淘汰）已丢弃");
        assertTerminalMatchesCommit(task, "cancelled");
    }

    @ParameterizedTest
    @EnumSource(value = CrashPoint.class, names = {"BEFORE_HISTORY", "AFTER_HISTORY"})
    void enabledTaskReplaysItsFinalizedMemoryAfterSwitchingToReadOnly(CrashPoint point) throws Exception {
        addMemoryUser();
        var task = seedTask(List.of(), "memory-recovery", Mode.ENABLED);
        memoryMode.set(Mode.READ_ONLY);
        var posted = new AtomicReference<JsonNode>();
        runScript.set((exchange, body) -> {
            posted.set(body);
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "merge"));
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "memoryChanges",
                    List.of(Map.of("region", "userPreference", "version", 0, "text", "更新偏好"))));
        });
        var original = coordinator(mock(GenerationRateLimitService.class));
        crash.set(point);
        assertThatThrownBy(() -> original.runOrRecover(task.id(), app)).isSameAs(CRASH);
        original.shutdown();

        var saved = store.byId(task.id());
        assertThat(posted.get().at("/memory/mode").asText()).isEqualTo("enabled");
        assertThat(saved.status()).isEqualTo(GenerationTask.Status.COMMITTING);
        assertThat(saved.memorySettled()).isTrue();
        assertThat(preference()).isEqualTo("更新偏好");
        assertThat(preferenceVersion()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT memory_changes FROM generation_task WHERE task_id = ?",
                String.class, task.id())).isNull();

        expireLease();
        var recovered = coordinator(mock(GenerationRateLimitService.class));
        recovered.runOrRecover(task.id(), app);
        assertThat(store.byId(task.id()).commitPayload()).isEqualTo(saved.commitPayload());
        assertThat(runs.get()).isEqualTo(1);
        assertThat(preferenceVersion()).isEqualTo(1);
        assertTerminalMatchesCommit(task.id(), "done");

        UUID readOnly = recovered.submit(app, "看看偏好", "memory-read-only", user).taskId();
        awaitTerminal(readOnly);
        assertThat(posted.get().at("/memory/mode").asText()).isEqualTo("read-only");
        assertThat(posted.get().at("/memory/userPreference/text").asText()).isEqualTo("更新偏好");
        assertThat(posted.get().at("/memory/userPreference/version").isIntegralNumber()).isTrue();
        assertThat(store.byId(readOnly).memoryStages()).isEmpty();
        assertThat(memoryOutcomes(readOnly).isEmpty()).isTrue();
        assertThat(preferenceVersion()).isEqualTo(1);
        assertTerminalMatchesCommit(readOnly, "done");
    }

    @Test
    void deletedOwnerCannotLoadOrCommitMemory() throws Exception {
        addMemoryUser();
        memoryMode.set(Mode.ENABLED);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        runScript.set((exchange, body) -> {
            startEvents(exchange);
            send(exchange, "memory-staged", Map.of("region", "userPreference", "operation", "correct"));
            started.countDown();
            waitFor(finish);
            send(exchange, "completed", Map.of("content", BODY, "chatOnly", true, "memoryChanges",
                    List.of(Map.of("region", "userPreference", "version", 0, "text", "不可复活的偏好"))));
        });

        var engine = coordinator(mock(GenerationRateLimitService.class));
        assertThatThrownBy(() -> engine.submit(app, "查看", "other-owner", user + 100))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无权");
        UUID task = engine.submit(app, "更新偏好", "memory-delete", user).taskId();
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            await().atMost(WAIT).untilAsserted(() -> assertThat(store.byId(task).memoryStages()).hasSize(1));
            jdbc.update("UPDATE public.\"user\" SET \"isDelete\" = 1 WHERE id = ?", user);
        } finally {
            finish.countDown();
        }
        awaitTerminal(task);
        assertThat(memoryOutcomes(task).path("userPreference").asText()).isEqualTo("discarded");
        assertThat(preference()).isEmpty();
        assertThat(preferenceVersion()).isEqualTo(1);

        UUID afterDelete = engine.submit(app, "查看偏好", "memory-deleted-owner", user).taskId();
        awaitTerminal(afterDelete);
        assertThat(store.byId(afterDelete).failureCode()).isEqualTo("MEMORY_ACCESS_DENIED");
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void memorySettlementRollsBackUpdatesWhenWritingFinalResultFails() {
        addMemoryUser();
        var task = seedTask(List.of(), "memory-rollback", Mode.ENABLED);
        var change = new Change(Region.USER_PREFERENCE, BigInteger.ZERO, "事务里的偏好");
        store.ownDelivery(app, session -> {
            session.appendMemoryStage(task.id(), new Stage(Region.USER_PREFERENCE, Operation.CORRECT));
            session.prepareCommit(task.id(), "{\"content\":\"待结算\"}", null, null, null,
                    List.of(), true, List.of(change));
            assertThatThrownBy(() -> session.settleMemory(session.byId(task.id()), true, outcomes -> {
                assertThat(outcomes).containsEntry(Region.USER_PREFERENCE, AgentMemoryRepository.Outcome.SAVED);
                throw new IllegalStateException("模拟最终结果保存失败");
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining("模拟最终结果");
        });
        assertThat(preference()).isEqualTo("初始偏好");
        assertThat(preferenceVersion()).isZero();
        assertThat(store.byId(task.id()).memorySettled()).isFalse();
        assertThat(jdbc.queryForObject("SELECT memory_changes FROM generation_task WHERE task_id = ?",
                String.class, task.id())).contains("事务里的偏好");
    }

    private void addMemoryUser() {
        jdbc.update("""
                INSERT INTO public."user" (id, "userAccount", "userPassword", "agUserPreference")
                VALUES (?, ?, 'fixture-digest', '初始偏好')
                """, user, "memory-fixture-" + user);
    }

    private String preference() {
        return jdbc.queryForObject("""
                SELECT "agUserPreference" FROM public."user" WHERE id = ?
                """, String.class, user);
    }

    private long preferenceVersion() {
        return jdbc.queryForObject("""
                SELECT "agUserPreferenceVersion" FROM public."user" WHERE id = ?
                """, Long.class, user);
    }

    private JsonNode memoryOutcomes(UUID taskId) throws IOException {
        return mapper.readTree(jdbc.queryForObject(
                "SELECT memory_outcomes FROM generation_task WHERE task_id = ?", String.class, taskId));
    }

    private void awaitTerminal(UUID taskId) {
        await().atMost(WAIT).until(() -> events.terminalId(taskId) != null);
    }

    private void addApp(long id) {
        jdbc.update("INSERT INTO app (id, \"userId\", \"codeGenType\", \"initPrompt\") VALUES (?, ?, 'html', 'init')",
                id, user);
    }

    private MockMvc cancellationMvc(GenerationTaskCoordinator engine, AtomicReference<User> actor,
                                    TaskEventSubscriptions subscriptions) {
        var users = mock(UserService.class);
        when(users.getLoginUser(any())).thenAnswer(call -> actor.get());
        var apps = mock(AppService.class);
        when(apps.getById(app)).thenReturn(App.builder().id(app).userId(user).build());
        var controller = new AppController(apps, users, mock(ProjectDownloadService.class), workspace, engine,
                subscriptions);
        var proxy = new AspectJProxyFactory(controller);
        proxy.addAspect(new WriteAdmissionAspect(writeBarrier));
        return MockMvcBuilders.standaloneSetup(proxy.getProxy(), new ChatHistoryController(
                        new ChatHistoryServiceImpl(apps, agent), users))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    private TaskEventSubscriptions subscriptions(GenerationTaskCoordinator coordinator) {
        var users = mock(UserService.class);
        when(users.isCredentialVersionCurrent(anyLong(), anyLong())).thenReturn(true);
        return new TaskEventSubscriptions(coordinator, store, events, mapper, users);
    }

    private JsonNode cancel(MockMvc mvc, UUID taskId) throws Exception {
        return mapper.readTree(mvc.perform(post("/app/chat/tasks/{taskId}/cancel", taskId))
                .andReturn().getResponse().getContentAsByteArray());
    }

    private boolean cleaned(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT cleaned_at IS NOT NULL FROM generation_task WHERE task_id = ?", Boolean.class, id));
    }

    private void assertCancelledHistory(MockMvc mvc, long... imageIds) throws Exception {
        var records = mapper.readTree(mvc.perform(get("/chatHistory/app/{id}", app).param("pageSize", "10"))
                .andReturn().getResponse().getContentAsByteArray()).at("/data/records");
        assertThat(records).hasSize(2);
        assertThat(records.at("/0/messageType").asText()).isEqualTo("user");
        var attachments = records.at("/0/attachments");
        assertThat(attachments).hasSize(imageIds.length);
        for (int index = 0; index < imageIds.length; index++) {
            assertThat(attachments.get(index).path("id").textValue()).isEqualTo(Long.toString(imageIds[index]));
            assertThat(attachments.get(index).path("url").textValue()).isEqualTo(ChatImageVO.contentUrl(imageIds[index]));
        }
        assertThat(records.at("/1/messageType").asText()).isEqualTo("ai");
        assertThat(records.at("/1/message").asText()).isEqualTo("已停止生成");
        assertThat(records.at("/1/processRecord/outcome").asText()).isEqualTo("cancelled");
        assertThat(records.get(1).hasNonNull("attachments")).isFalse();
    }

    private JsonNode submit(MockMvc mvc, long appId, String requestId) throws Exception {
        return mapper.readTree(mvc.perform(post("/app/chat/tasks").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("appId", Long.toString(appId), "message", "指令",
                                "clientRequestId", requestId))))
                .andReturn().getResponse().getContentAsByteArray());
    }

    private static String responseStream(MvcResult result) throws Exception {
        result.getAsyncResult(10_000);
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode process(String outcome) {
        var process = mapper.createObjectNode().put("version", 1).put("startedAt", STARTED).put("finishedAt", FINISHED)
                .put("durationMs", 2000).put("outcome", outcome);
        process.putArray("items").addObject().put("id", "reply-authoritative").put("kind", "reply")
                .put("text", "Python 保存的过程");
        return process;
    }

    private void assertTerminalMatchesCommit(UUID taskId, String event) throws IOException {
        String terminalId = events.terminalId(taskId);
        assertThat(terminalId).isNotNull();
        var records = redis.<String, String>opsForStream().range(prefix + "stream:" + taskId,
                Range.closed(terminalId, terminalId));
        assertThat(records).hasSize(1);
        var values = records.getFirst().getValue();
        assertThat(values.get("event")).isEqualTo(event);
        var terminal = mapper.readTree(values.get("data"));
        var history = committed.get(taskId.toString());
        var saved = mapper.readTree(store.byId(taskId).commitPayload());
        if (store.byId(taskId).memoryMode() != Mode.LEGACY) {
            assertThat(terminal.path("content")).isEqualTo(history.path("content")).isEqualTo(saved.path("content"));
        } else {
            assertThat(terminal.has("content")).isFalse();
        }
        assertThat(history.has("memoryChanges") || history.has("chatOnly")).isFalse();
        assertThat(terminal.path("buildResult")).isEqualTo(history.path("buildResult")).isEqualTo(saved.path("buildResult"));
        assertThat(history.path("processRecord")).isEqualTo(saved.path("processRecord"));
        var expectedBrowser = saved.path("processRecord").deepCopy();
        for (var item : expectedBrowser.path("items")) {
            ((ObjectNode) item).remove("detail");
        }
        assertThat(terminal.path("processRecord")).isEqualTo(expectedBrowser);
    }

    private void assertRejectedProcess(UUID taskId) throws IOException {
        assertThat(store.byId(taskId).status()).isEqualTo(GenerationTask.Status.FAILED);
        assertTerminalMatchesCommit(taskId, "business-error");
        var history = committed.get(taskId.toString());
        var saved = history.path("processRecord");
        assertThat(saved.path("outcome").asText()).isEqualTo("failed");
        assertThat(saved.path("startedAt").asText()).isEqualTo(STARTED);
        assertThat(saved.path("finishedAt").asText()).isNotEqualTo(FINISHED);
        assertThat(saved.path("durationMs").longValue()).isGreaterThan(2000);
        assertThat(saved.path("items")).isEqualTo(process("success").path("items"));
        assertThat(history.at("/buildResult/success").asBoolean()).isTrue();
    }

    private void generate(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (exchange.getRequestURI().getPath().endsWith("/cancel")) {
                cancellationRequests.incrementAndGet();
                byte[] response = mapper.writeValueAsBytes(Map.of("status", cancelScript.get().get()));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                return;
            }
            var request = mapper.readTree(exchange.getRequestBody());
            runs.incrementAndGet();
            if (!skipGenerationRegistration.get()) {
                registerUser(request);
            }
            runScript.get().run(exchange, request);
        }
    }

    private void completeNormally(HttpExchange exchange, JsonNode request) throws IOException {
        startEvents(exchange);
        Files.writeString(staging(request).resolve("index.html"), NEW);
        send(exchange, "delta", Map.of("text", BODY));
        send(exchange, "completed", Map.of("content", BODY, "buildResult", Map.of("success", true),
                "processRecord", process("success")));
    }

    private Path staging(JsonNode request) {
        return workspace.getCodeStagingRootDir().resolve(request.path("codeGenType").asText() + "_"
                + request.path("appId").asText()).resolve(request.path("taskId").asText());
    }

    private static void startEvents(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
    }

    private void send(HttpExchange exchange, String type, Object payload) throws IOException {
        var output = exchange.getResponseBody();
        output.write(("event: " + type + "\ndata: " + mapper.writeValueAsString(payload) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private void history(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (exchange.getRequestMethod().equals("GET")) {
                var body = mapper.createObjectNode();
                var records = body.putArray("records");
                for (var result : committed.values()) {
                    if ("cancelled".equals(result.path("status").asText())) {
                        String taskId = result.path("taskId").asText();
                        records.addObject().put("message", registered.get(taskId)).put("messageType", "user")
                                .set("attachments", registeredAttachments.get(taskId));
                    }
                    records.addObject().put("message", result.path("content").asText()).put("messageType", "ai")
                            .set("processRecord", result.path("processRecord"));
                }
                if (records.isEmpty() && !registered.isEmpty()) {
                    records.addObject();
                }
                byte[] data = mapper.writeValueAsBytes(body.put("totalRow", records.size()));
                exchange.sendResponseHeaders(200, data.length);
                getHistoryHook.get().run();
                exchange.getResponseBody().write(data);
                return;
            }
            if (exchange.getRequestMethod().equals("DELETE")) {
                deleteHistoryHook.get().run();
                int forced = forcedDeleteStatus.get();
                exchange.sendResponseHeaders(forced == 0 ? 204 : forced, -1);
                return;
            }
            var result = mapper.readTree(exchange.getRequestBody());
            String taskId = result.path("taskId").asText();
            int status = 200;
            if (exchange.getRequestURI().getPath().endsWith("/commit-result")) {
                attempts.incrementAndGet();
                int forced = forcedCommitStatus.get();
                if (forced != 0) {
                    byte[] message = "{\"detail\":\"HTTP 接口不可用\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(forced, message.length);
                    exchange.getResponseBody().write(message);
                    return;
                }
                if (!registered.containsKey(taskId)) {
                    status = 404;
                } else {
                    JsonNode existing = committed.putIfAbsent(taskId, result);
                    if (existing != null && !existing.equals(result)) {
                        status = 409;
                    }
                }
            } else {
                registrationRequests.incrementAndGet();
                String rejection = registrationError.get();
                if (rejection != null) {
                    byte[] data = mapper.writeValueAsBytes(Map.of("detail", Map.of("code", rejection)));
                    exchange.sendResponseHeaders(422, data.length);
                    exchange.getResponseBody().write(data);
                    return;
                }
                registerUser(result);
            }
            if (status == 404) {
                byte[] data = "{\"detail\":\"生成任务对应的用户消息不存在\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, data.length);
                exchange.getResponseBody().write(data);
            } else {
                exchange.sendResponseHeaders(status, -1);
            }
        }
    }

    private void registerUser(JsonNode request) {
        String taskId = request.path("taskId").asText();
        registered.putIfAbsent(taskId, request.path("message").asText());
        if (request.hasNonNull("attachments")) {
            registeredAttachments.putIfAbsent(taskId, request.get("attachments"));
        }
    }

    private void crashAt(CrashPoint point) {
        if (crash.compareAndSet(point, null)) {
            throw CRASH;
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待测试故障注入超时");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    @FunctionalInterface
    private interface RunScript {
        void run(HttpExchange exchange, JsonNode request) throws IOException;
    }

    private enum CrashPoint {
        AFTER_BACKUP, AFTER_CURRENT, BEFORE_HISTORY, AFTER_HISTORY, BEFORE_RESTORE, AFTER_RESTORE, NEW_APP_DELIVERY_FAILED,
        AFTER_CANCEL_TERMINAL, AFTER_CANCEL_EVENT
    }

    private static final class Crash extends Error {
    }

    private final class FaultyWorkspace extends WorkspaceStagingManager {
        private final CountDownLatch insideMove = new CountDownLatch(1);
        private final CountDownLatch allowMove = new CountDownLatch(1);
        private boolean holdDelivery;
        private boolean failDelivery;

        FaultyWorkspace(WorkspaceProperties workspace) {
            super(workspace);
        }

        @Override
        boolean verifyCandidate(GenerationTask task) throws IOException {
            verificationRequests.incrementAndGet();
            return super.verifyCandidate(task);
        }

        @Override
        void atomicMove(Path source, Path target) throws IOException {
            if (target.getFileName().toString().endsWith(".bak")) {
                super.atomicMove(source, target);
                crashAt(CrashPoint.AFTER_BACKUP);
                return;
            }
            if (source.getFileName().toString().endsWith(".bak")) {
                crashAt(CrashPoint.BEFORE_RESTORE);
                super.atomicMove(source, target);
                crashAt(CrashPoint.AFTER_RESTORE);
                return;
            }
            if (holdDelivery) {
                insideMove.countDown();
                waitFor(allowMove);
            }
            if (failDelivery) {
                throw new IOException("模拟文件占用");
            }
            super.atomicMove(source, target);
            crashAt(CrashPoint.AFTER_CURRENT);
        }

        @Override
        void restore(GenerationTask task) throws IOException {
            crashAt(CrashPoint.NEW_APP_DELIVERY_FAILED);
            super.restore(task);
        }
    }
}
