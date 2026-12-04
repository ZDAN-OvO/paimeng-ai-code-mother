package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zdan.paimengaicodemother.agent.AgentMemory;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.GenerationEvent;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.GenerationRequest;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.SourceBuildRequest;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.source.SourceArtifacts;
import com.zdan.paimengaicodemother.source.backup.SourceBackupQueue;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.BuildStopProof;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.Loss;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers;
import com.zdan.paimengaicodemother.task.GenerationRateLimitService;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import com.zdan.paimengaicodemother.task.TaskEventStreamService;
import com.zdan.paimengaicodemother.task.WorkspaceStagingManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.annotation.PersistenceExceptionTranslationPostProcessor;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "PAIMENG_GENERATION_TEST_JDBC_URL", matches = ".+")
class VersionedGenerationFlowTest {
    private static final long OWNER = 72;
    private final long app = Math.abs(UUID.randomUUID().getLeastSignificantBits() / 2);
    private final ObjectMapper json = new ObjectMapper();
    private final PythonAgentClient agent = mock(PythonAgentClient.class);
    private final WorkspaceStagingManager staging = mock(WorkspaceStagingManager.class);
    private static final String PUBLIC_IMAGES = "https://platform.example.invalid/";
    private final VersionedArtifactReceiver receiver = mock(VersionedArtifactReceiver.class);
    private final CosManager cos = mock(CosManager.class);
    private final String prefix = "versioned-test:" + UUID.randomUUID() + ":";
    private CompletableFuture<Void> work;
    @TempDir Path root;
    private SourceGenerationJournal journal;
    private AnnotationConfigApplicationContext generationContext;
    private JdbcTemplate jdbc;
    private VersionedSources sources;
    private SourceWorkspaceStore states;
    private SourceArtifacts artifacts;
    private WriteBarrier barrier;
    private LettuceConnectionFactory redisFactory;
    private StringRedisTemplate redisTemplate;
    private HikariDataSource database;
    private GenerationTaskCoordinator coordinator;

    @BeforeEach
    void prepare() {
        var connection = new HikariConfig();
        connection.setJdbcUrl(System.getenv("PAIMENG_GENERATION_TEST_JDBC_URL"));
        connection.setUsername(System.getenv("PG_TEST_USERNAME"));
        connection.setPassword(System.getenv("PG_TEST_PASSWORD"));
        connection.setMaximumPoolSize(6);
        database = new HikariDataSource(connection);
        var properties = new WorkspaceProperties(root.toString(), "code_output", "code_staging", "deploy", "shots");
        jdbc = new JdbcTemplate(database);
        generationContext = new AnnotationConfigApplicationContext();
        generationContext.registerBean(PersistenceExceptionTranslationPostProcessor.class, () -> {
            var processor = new PersistenceExceptionTranslationPostProcessor();
            processor.setProxyTargetClass(true);
            return processor;
        });
        generationContext.registerBean(SourceGenerationJournal.class,
                () -> new SourceGenerationJournal(database, json));
        generationContext.refresh();
        journal = generationContext.getBean(SourceGenerationJournal.class);
        assertThat(AopUtils.isCglibProxy(journal)).isTrue();
        states = new SourceWorkspaceStore(database, properties);
        artifacts = new SourceArtifacts(database, json, properties, states, Duration.ofMinutes(5));
        var guard = new SourceContentGuard(new ChatImageProperties("", 900));
        var commit = new SourceCommitMessage(json, guard, "", "", "", Duration.ofSeconds(1));
        sources = new VersionedSources(states, journal, guard, new SourceBackupQueue(database, states),
                provider(null), commit, json);
        var builds = new VersionedBuilds(journal, new SourceBuildFiles(properties, ""), sources, provider(receiver),
                agent, json);
        var redis = java.net.URI.create(System.getenv("PAIMENG_GENERATION_TEST_REDIS_URL"));
        var redisConfig = new RedisStandaloneConfiguration(redis.getHost(), redis.getPort());
        redisConfig.setDatabase(2);
        redisFactory = new LettuceConnectionFactory(redisConfig);
        redisFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(redisFactory);
        barrier = new WriteBarrier(redisTemplate, prefix + "barrier");
        assertThat(redisTemplate.execute(RedisScript.of(new ClassPathResource("cutover/write-barrier.lua"), String.class),
                List.of(prefix + "barrier:writes"), "init", UUID.randomUUID().toString())).isEqualTo("ok");
        var events = new TaskEventStreamService(redisTemplate, json, prefix, Duration.ofSeconds(8));
        coordinator = new GenerationTaskCoordinator(new GenerationTaskStore(database), events, staging,
                mock(GenerationRateLimitService.class), agent, json, barrier, cos, states, sources, builds, provider(null));
        when(cos.publicUrl(anyString())).thenAnswer(call -> PUBLIC_IMAGES + call.getArgument(0));
        when(agent.memoryMode()).thenReturn(AgentMemory.Mode.LEGACY);
        when(agent.cancelGeneration(any())).thenReturn(PythonAgentClient.CancelStatus.STOPPED);
        when(agent.cancelSourceBuild(any())).thenReturn(PythonAgentClient.CancelStatus.STOPPED);
        jdbc.update("""
                INSERT INTO app(id,"userId","codeGenType",source_versioned) VALUES (?,?,'multi_file',TRUE)
                """, app, OWNER);
        jdbc.update("INSERT INTO app_source_workspace(app_id,owner_id,repository_id) VALUES (?,?,?)",
                app, OWNER, UUID.randomUUID());
    }

    @AfterEach
    void stop() throws InterruptedException {
        if (coordinator != null) {
            var clock = (ScheduledExecutorService) ReflectionTestUtils.getField(coordinator, "clock");
            var workers = (ExecutorService) ReflectionTestUtils.getField(coordinator, "workers");
            clock.shutdown();
            clock.awaitTermination(10, TimeUnit.SECONDS);
            workers.shutdown();
            workers.awaitTermination(10, TimeUnit.SECONDS);
            ReflectionTestUtils.invokeMethod(coordinator, "shutdown");
        }
        if (redisFactory != null) {
            redisFactory.destroy();
        }
        if (generationContext != null) {
            generationContext.close();
        }
        if (database != null) {
            database.close();
        }
    }

    @Test
    void failedGenerationRecoversAnAcknowledgedFileChangeAndCommitsBeforeTerminal() throws Exception {
        run((request, events) -> {
            assertThat(request.workspaceGeneration()).isEqualTo(1L);
            assertThat(request.sourceContext().path("draftCommitId").isNull()).isTrue();
            ObjectNode write = operation().put("path", "index.html").put("content", "<p>first first</p>");
            var initial = call(request, "write", write);
            assertThat(call(request, "write", write)).isEqualTo(initial);
            assertThatThrownBy(() -> call(request, "write", write.deepCopy().put("content", "different")))
                    .isInstanceOf(SourceOperationException.class).hasMessage("OPERATION_ID_REUSED");
            assertThatThrownBy(() -> call(request, "write", operation().put("path", ".env")
                    .put("content", "value"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> call(request, "write", operation().put("path", "secret.txt")
                    .put("content", "password=\"synthetic-test-value\"")))
                    .isInstanceOf(SourceOperationException.class).hasMessage("SOURCE_REJECTED_CREDENTIAL");
            var modified = call(request, "modify", operation().put("path", "index.html")
                    .put("expectedRevision", initial.path("revision").asText())
                    .put("oldText", "first").put("newText", "second"));
            assertThatThrownBy(() -> call(request, "delete", operation().put("path", "index.html")))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> call(request, "write", operation().put("path", "index.html")
                    .put("expectedRevision", initial.path("revision").asText()).put("content", "stale")))
                    .isInstanceOf(SourceOperationException.class).hasMessage("SOURCE_REVISION_CHANGED");
            simulateSavedFileBeforeJournalAcknowledgement(request, modified.path("revision").asText());
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("message", "synthetic failure")));
        });
        var submitted = submit("failure");
        awaitTerminal(submitted.taskId(), "FAILED");
        var active = states.requireLive(app);
        sources.locked(active, workspace -> {
            assertThat(new String(workspace.read("index.html"), StandardCharsets.UTF_8)).isEqualTo("<p>recovered</p>");
            assertThat(workspace.listDraft()).containsExactly("index.html");
            assertThat(workspace.isClean()).isTrue();
            assertThat(workspace.history(2)).hasSize(1);
            return null;
        });
        String head = sources.locked(active, workspace -> workspace.head());
        assertThat(jdbc.queryForMap("""
                SELECT phase, commit_id FROM app_source_backup_queue
                WHERE app_id=? AND repository_id=? AND revision=1
                """, app, active.repositoryId())).containsEntry("phase", "QUEUED").containsEntry("commit_id", head);
        verifyNoInteractions(staging);
    }

    @Test
    void nextRoundReadsFiveAcknowledgedFilesAndBuildsWithoutWritingAfterFailure() throws Exception {
        fixedStaticBuilds();
        UUID baseline = successfulBaseline();
        String oldKey = "oldsite" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("UPDATE app SET \"deployKey\"=?, \"deployedTime\"=clock_timestamp() WHERE id=?", oldKey, app);
        var deployment = jdbc.queryForMap("SELECT \"deployKey\", \"deployedTime\" FROM app WHERE id=?", app);
        var firstRequest = new AtomicReference<GenerationRequest>();
        var expected = Map.of("index.html", "<p>saved draft</p>", "style.css", "p { color: blue; }",
                "app.js", "document.title = 'saved';", "notes.txt", "draft", "about.html", "<p>about</p>");
        run((request, events) -> {
            firstRequest.set(request);
            for (var file : expected.entrySet()) {
                var saved = call(request, "write", operation().put("path", file.getKey()).put("content", file.getValue()));
                assertThat(saved.path("revision").asText()).isEqualTo(hash(file.getValue()));
            }
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("code", "MODEL_ERROR")));
        });
        UUID first = submit("model-incomplete").taskId();
        awaitTerminal(first, "FAILED");
        assertThat(currentArtifact()).isEqualTo(baseline);
        String failedHead = sources.locked(states.requireLive(app), workspace -> workspace.head());
        assertThat(failedHead).isNotEqualTo(baselineCommit(baseline));

        run((request, events) -> {
            assertThat(request.executionToken()).isNotEqualTo(firstRequest.get().executionToken());
            assertThat(request.sourceContext().path("draftCommitId").asText()).isEqualTo(failedHead);
            for (var file : expected.entrySet()) {
                var persisted = call(request, "read", json.createObjectNode().put("path", file.getKey()));
                assertThat(persisted.path("content").asText()).isEqualTo(file.getValue());
                assertThat(persisted.path("revision").asText()).isEqualTo(hash(file.getValue()));
            }
            assertThatThrownBy(() -> call(firstRequest.get(), "write", operation().put("path", "index.html")
                    .put("content", "late"))).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> coordinator.signImages(app, UUID.fromString(request.taskId()),
                    firstRequest.get().executionToken(), List.of())).isInstanceOf(BusinessException.class);
            var frozen = call(request, "freeze", operation());
            assertThat(frozen.path("changed").asBoolean()).isFalse();
            assertThat(frozen.path("commitId").asText()).isEqualTo(failedHead);
            completeBuild(request, events);
        });
        UUID next = submit("continue-without-write").taskId();
        awaitTerminal(next, "SUCCEEDED");
        assertThat(submit("continue-without-write").reused()).isTrue();
        UUID preview = currentArtifact();
        assertThat(preview).isNotEqualTo(baseline);
        assertThat(baselineCommit(preview)).isEqualTo(failedHead);
        assertThat(jdbc.queryForObject("SELECT ready FROM app_source_artifact WHERE artifact_id=?", Boolean.class,
                baseline)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_source_operation WHERE task_id=? AND kind='write'",
                Long.class, next)).isZero();
        assertThat(jdbc.queryForMap("SELECT \"deployKey\", \"deployedTime\" FROM app WHERE id=?", app)).isEqualTo(deployment);
        verifyNoInteractions(staging);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedTaskReconcilesIntentAgainstDiskAndNextTaskReadsOnlyPersistedFiles(boolean fileWasWritten)
            throws Exception {
        var operationId = new AtomicReference<UUID>();
        var crashedRequest = new AtomicReference<GenerationRequest>();
        var expectedExit = new AssertionError("synthetic process exit");
        var workerExit = new CompletableFuture<Throwable>();
        run((request, events) -> {
            crashedRequest.set(request);
            call(request, "write", operation().put("path", "index.html").put("content", "<p>kept</p>"));
            operationId.set(pendingWrite(request, "later.txt", null, "target", fileWasWritten ? "target" : null));
            // 在任务线程上收集预期的崩溃，避免 Awaitility 将它误当作意外的后台异常。
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> workerExit.complete(failure));
            throw expectedExit;
        });
        UUID interrupted = submit("interrupted").taskId();
        assertThatThrownBy(() -> work.get(30, TimeUnit.SECONDS)).hasRootCauseMessage("synthetic process exit");
        assertThat(workerExit.get(30, TimeUnit.SECONDS)).isSameAs(expectedExit);
        releaseDeadExecution(interrupted);
        work = CompletableFuture.completedFuture(null);
        ReflectionTestUtils.invokeMethod(coordinator, "runOrRecover", interrupted, app);
        awaitTerminal(interrupted, "FAILED");
        var recorded = journal.find(interrupted, "write", operationId.get());
        assertThat(recorded.payload()).isNull();
        assertThat(recorded.result().path("changed").asBoolean()).isEqualTo(fileWasWritten);
        assertThat(recorded.result().path("errorCode").asText()).isEqualTo(fileWasWritten ? "" : "SOURCE_OPERATION_NOT_APPLIED");
        assertThat(jdbc.queryForObject("SELECT failure_code FROM generation_task WHERE task_id=?", String.class,
                interrupted)).isEqualTo("GENERATION_INTERRUPTED");
        run((request, events) -> {
            assertThat(call(request, "read", json.createObjectNode().put("path", "index.html")).path("content").asText())
                    .isEqualTo("<p>kept</p>");
            ObjectNode later = json.createObjectNode().put("path", "later.txt");
            if (fileWasWritten) {
                assertThat(call(request, "read", later).path("content").asText()).isEqualTo("target");
            } else {
                assertThatThrownBy(() -> call(request, "read", later)).hasMessage("SOURCE_FILE_NOT_FOUND");
            }
            assertThatThrownBy(() -> call(crashedRequest.get(), "read", later)).isInstanceOf(BusinessException.class);
            events.accept(new GenerationEvent("completed", json.createObjectNode().put("chatOnly", true)));
        });
        awaitTerminal(submit("after-interruption").taskId(), "SUCCEEDED");
        verifyNoInteractions(staging, receiver);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void interruptedRestoreKeepsActualFilesWhenFileAndDirectorySwap(boolean parentIsDirectory, boolean replaced)
            throws Exception {
        String parentPath = parentIsDirectory ? "assets/logo.svg" : "assets";
        String targetPath = parentIsDirectory ? "assets" : "assets/logo.svg";
        var target = new AtomicReference<String>();
        var operationId = new AtomicReference<UUID>();
        var expectedExit = new AssertionError("restore worker stopped");
        var workerExit = new CompletableFuture<Throwable>();
        run((request, events) -> {
            call(request, "write", operation().put("path", targetPath).put("content", "target"));
            target.set(call(request, "freeze", operation()).path("commitId").asText());
            sources.locked(states.requireLive(app), workspace -> {
                workspace.delete(targetPath);
                workspace.pruneEmptyDraftParents(targetPath);
                workspace.write(parentPath, "parent".getBytes(StandardCharsets.UTF_8));
                return null;
            });
            var parent = call(request, "freeze", operation()).path("commitId").asText();
            var restore = operation().put("commitId", target.get()).put("workspaceGeneration", request.workspaceGeneration());
            operationId.set(UUID.fromString(restore.path("operationId").asText()));
            sources.locked(states.requireLive(app), workspace -> {
                journal.begin(UUID.fromString(request.taskId()), "restore", operationId.get(),
                        VersionedSources.fingerprint(restore),
                        json.createObjectNode().put("parent", parent).put("target", target.get()), null);
                if (replaced) {
                    workspace.delete(parentPath);
                    workspace.pruneEmptyDraftParents(parentPath);
                    workspace.write(targetPath, "target".getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> workerExit.complete(failure));
            throw expectedExit;
        });
        UUID interrupted = submit("interrupted-restore").taskId();
        assertThatThrownBy(() -> work.get(30, TimeUnit.SECONDS)).hasRootCauseMessage("restore worker stopped");
        assertThat(workerExit.get(30, TimeUnit.SECONDS)).isSameAs(expectedExit);
        releaseDeadExecution(interrupted);
        work = CompletableFuture.completedFuture(null);
        ReflectionTestUtils.invokeMethod(coordinator, "runOrRecover", interrupted, app);
        awaitTerminal(interrupted, "FAILED");
        var result = journal.find(interrupted, "restore", operationId.get()).result();
        assertThat(result.path("errorCode").asText()).isEqualTo("SOURCE_RESTORE_INTERRUPTED");
        assertThat(result.path("changed").asBoolean()).isEqualTo(replaced);

        String savedPath = replaced ? targetPath : parentPath;
        var savedFiles = sources.locked(states.requireLive(app), workspace -> workspace.listDraft());
        assertThat(savedFiles).containsExactly(savedPath);
        run((request, events) -> {
            var saved = call(request, "read", json.createObjectNode().put("path", savedPath));
            assertThat(saved.path("content").asText()).isEqualTo(replaced ? "target" : "parent");
            events.accept(new GenerationEvent("completed", json.createObjectNode().put("chatOnly", true)));
        });
        awaitTerminal(submit("after-interrupted-restore").taskId(), "SUCCEEDED");
        verifyNoInteractions(staging, receiver);
    }

    @Test
    void mismatchedRecoveryHashBlocksNextTaskUntilExplicitRepair() throws Exception {
        var pending = new AtomicReference<UUID>();
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "before"));
            pending.set(pendingWrite(request, "index.html", hash("before"), "target", "unexpected"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("code", "MODEL_ERROR")));
        });
        UUID blocked = submit("conflicting-draft").taskId();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(sources.blockedCategory(blocked)).isEqualTo("RECOVERY_CONFLICT"));
        assertThat(submit("cannot-overwrite").conflict()).isTrue();
        assertThat(coordinator.sourceRepairStatus(app, blocked).path("revision").asText()).isEqualTo(hash("unexpected"));
        assertThat(journal.find(blocked, "write", pending.get()).result()).isNull();
        releaseDeadExecution(blocked);
        coordinator.repairSource(app, blocked, operation().put("path", "index.html")
                .put("expectedRevision", hash("unexpected")).put("content", "before"));
        awaitTerminal(blocked, "FAILED");
        assertThat(journal.find(blocked, "write", pending.get()).result().path("errorCode").asText())
                .isEqualTo("SOURCE_OPERATION_REPAIRED");
        verifyNoInteractions(staging, receiver);
    }

    @Test
    void activeExecutionRetryRemainsIdempotentWithSameOperationId() throws Exception {
        run((request, events) -> {
            UUID pending = pendingWrite(request, "index.html", null, "target", null);
            var write = json.createObjectNode().put("operationId", pending.toString()).put("path", "index.html")
                    .put("content", "target");
            var initial = call(request, "write", write);
            assertThat(initial.path("changed").asBoolean()).isTrue();
            assertThat(call(request, "write", write)).isEqualTo(initial);
            assertThat(call(request, "read", json.createObjectNode().put("path", "index.html")).path("revision").asText())
                    .isEqualTo(hash("target"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("code", "MODEL_ERROR")));
        });
        awaitTerminal(submit("live-retry").taskId(), "FAILED");
    }

    @Test
    void publicTaskBuildsAFixedCommitAndOnlyMakesTheCandidateReadyDuringSettlement() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger ready = new AtomicInteger();
        when(receiver.receive(any(), any())).thenAnswer(invocation -> {
            VersionedArtifactReceiver.BuildArtifact artifact = invocation.getArgument(0);
            assertThat(Files.readString(artifact.releaseRoot().resolve("index.html"))).isEqualTo("<p>fixed</p>");
            assertThat(artifact.history()).isFalse();
            accepted.incrementAndGet();
            return artifacts.receive(artifact, invocation.getArgument(1));
        });
        doAnswer(invocation -> {
            assertThat(accepted.get()).isEqualTo(1);
            artifacts.markReady(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            ready.incrementAndGet();
            return null;
        }).when(receiver).markReady(any(), any(), any());
        doAnswer(invocation -> {
            SourceBuildRequest request = invocation.getArgument(0);
            Path directory = root.resolve("source_builds").resolve(request.directoryId().toString());
            assertThat(Files.readString(directory.resolve("input/index.html"))).isEqualTo("<p>fixed</p>");
            assertThat(Files.getPosixFilePermissions(directory.resolve("work")))
                    .isEqualTo(PosixFilePermissions.fromString("rwxrwx---"));
            assertThat(Files.getPosixFilePermissions(directory.resolve("output")))
                    .isEqualTo(PosixFilePermissions.fromString("rwxrwx---"));
            Files.writeString(directory.resolve("output/index.html"), "<p>fixed</p>");
            var callback = json.createObjectNode().put("workspaceGeneration", request.workspaceGeneration())
                    .put("buildId", request.buildId().toString()).put("commitId", request.commitId())
                    .put("inputHash", request.inputHash()).put("status", "succeeded");
            callback.putObject("environment").put("staticValidatorVersion", "1");
            assertThatThrownBy(() -> coordinator.sourceOperation(app, request.taskId(), "old-execution", "build-result",
                    callback)).isInstanceOf(BusinessException.class);
            var generationChanged = callback.deepCopy().put("workspaceGeneration", request.workspaceGeneration() + 1);
            assertThatThrownBy(() -> coordinator.sourceOperation(app, request.taskId(), request.executionToken(),
                    "build-result", generationChanged)).isInstanceOf(BusinessException.class);
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", callback);
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", callback);
            return null;
        }).when(agent).launchSourceBuild(any());
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>fixed</p>"));
            JsonNode frozen = call(request, "freeze", operation());
            JsonNode launched = call(request, "build", operation().put("commitId", frozen.path("commitId").asText()));
            JsonNode done = call(request, "build-status", json.createObjectNode().put("buildId",
                    launched.path("buildId").asText()));
            assertThat(done.path("status").asText()).isEqualTo("succeeded");
            assertThat(done.has("artifactId")).isFalse();
            assertThat(ready.get()).isZero();
            var completed = json.createObjectNode();
            completed.putObject("buildResult").put("success", true).put("buildId", done.path("buildId").asText());
            events.accept(new GenerationEvent("completed", completed));
        });
        var submitted = submit("build");
        awaitTerminal(submitted.taskId(), "SUCCEEDED");
        assertThat(ready).hasValue(1);
        String preview = jdbc.queryForObject("""
                SELECT commit_payload->'buildResult'->>'previewUrl'
                FROM generation_task WHERE task_id=?
                """, String.class, submitted.taskId());
        assertThat(preview).matches("/api/static/v/[0-9a-f-]{36}/");
        UUID capability = UUID.fromString(preview.split("/")[4]);
        try (var snapshot = artifacts.snapshot(capability, "index.html",
                (file, editable, output) -> Files.copy(file, output))) {
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            snapshot.send(response);
            assertThat(response.getContentAsString()).isEqualTo("<p>fixed</p>");
        }
    }

    @Test
    void vuePreparationArchivesTheLockfileAndExportsTheFinalCommitToASeparateBuild() throws Exception {
        jdbc.update("UPDATE app SET \"codeGenType\"='vue_project' WHERE id=?", app);
        String manifest = "{\"name\":\"demo\",\"version\":\"1.0.0\"}";
        String lockfile = "{\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"demo\",\"version\":\"1.0.0\"}}}";
        String image = "node:22@sha256:" + "a".repeat(64);
        var formalRequest = new java.util.concurrent.atomic.AtomicReference<SourceBuildRequest>();
        var prepareRequest = new java.util.concurrent.atomic.AtomicReference<SourceBuildRequest>();
        when(receiver.receive(any(), any())).thenReturn(new VersionedArtifactReceiver.Receipt(UUID.randomUUID(), "/vue"));
        doAnswer(invocation -> {
            SourceBuildRequest request = invocation.getArgument(0);
            Path directory = root.resolve("source_builds").resolve(request.directoryId().toString());
            if (request.phase().equals("prepare")) {
                prepareRequest.set(request);
                assertThat(Files.exists(directory.resolve("input/package-lock.json"))).isFalse();
                Files.writeString(directory.resolve("output/package-lock.json"), lockfile);
            } else {
                formalRequest.set(request);
                assertThat(request.environment().path("nodeImage").asText()).isEqualTo(image);
                assertThat(request.lockfileSha256()).isEqualTo(VersionedSources.digest(
                        lockfile.getBytes(StandardCharsets.UTF_8)));
                assertThat(Files.readString(directory.resolve("input/package-lock.json"))).isEqualTo(lockfile);
                Files.writeString(directory.resolve("output/index.html"), "<p>Vue</p>");
            }
            var callback = json.createObjectNode().put("workspaceGeneration", request.workspaceGeneration())
                    .put("buildId", request.buildId().toString()).put("commitId", request.commitId())
                    .put("inputHash", request.inputHash()).put("status", "succeeded");
            callback.putObject("environment").put("nodeImage", image);
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", callback);
            return null;
        }).when(agent).launchSourceBuild(any());
        run((request, events) -> {
            call(request, "write", operation().put("path", "package.json").put("content", manifest));
            call(request, "write", operation().put("path", "index.html").put("content", "<p>Vue</p>"));
            var frozen = call(request, "freeze", operation());
            var pending = call(request, "build", operation().put("commitId", frozen.path("commitId").asText()));
            String build = pending.path("buildId").asText();
            call(request, "build-status", json.createObjectNode().put("buildId", build));
            var success = call(request, "build-status", json.createObjectNode().put("buildId", build));
            assertThat(success.path("status").asText()).isEqualTo("succeeded");
            assertThat(success.path("buildId").asText()).isEqualTo(build);
            assertThat(formalRequest.get().commitId()).isNotEqualTo(prepareRequest.get().commitId());
            assertThat(formalRequest.get().directoryId()).isNotEqualTo(prepareRequest.get().directoryId());
            var complete = json.createObjectNode();
            complete.putObject("buildResult").put("success", true).put("buildId", build);
            events.accept(new GenerationEvent("completed", complete));
        });
        awaitTerminal(submit("vue").taskId(), "SUCCEEDED");
        sources.locked(states.requireLive(app), workspace -> {
            assertThat(workspace.head()).isEqualTo(formalRequest.get().commitId());
            assertThat(workspace.history(5)).hasSize(2);
            assertThat(new String(workspace.read("package-lock.json"), StandardCharsets.UTF_8)).isEqualTo(lockfile);
            return null;
        });
    }

    @Test
    void pureHistoryQueryDoesNotCreateACommitOrBuildEvenWhenMemoryIsDisabled() throws Exception {
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>history</p>"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("message", "synthetic")));
        });
        var seed = submit("history-seed");
        awaitTerminal(seed.taskId(), "FAILED");
        run((request, events) -> {
            var history = call(request, "log", json.createObjectNode());
            assertThat(history.path("commits").size()).isEqualTo(1);
            assertThat(history.path("commits").path(0).path("taskId").asText()).isEqualTo(seed.taskId().toString());
            assertThat(call(request, "show", json.createObjectNode().put("path", "index.html")
                    .put("commitId", history.path("commits").path(0).path("commitId").asText()))
                    .path("content").asText()).isEqualTo("<p>history</p>");
            events.accept(new GenerationEvent("completed", json.createObjectNode().put("chatOnly", true)));
        });
        var query = submit("history-query");
        awaitTerminal(query.taskId(), "SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM generation_source_operation WHERE task_id=?
                """, Integer.class, query.taskId())).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM generation_source_build WHERE task_id=?
                """, Integer.class, query.taskId())).isZero();
    }

    @Test
    void historicalPreviewUsesTheOriginalCommitAndAnExpiredCapabilityIsNeverResumed() throws Exception {
        when(receiver.receive(any(), any())).thenAnswer(call -> artifacts.receive(call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            artifacts.markReady(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(receiver).markReady(any(), any(), any());
        doAnswer(call -> {
            SourceBuildRequest request = call.getArgument(0);
            Path directory = root.resolve("source_builds").resolve(request.directoryId().toString());
            assertThat(Files.readString(directory.resolve("input/index.html"))).isEqualTo("<p>old</p>");
            Files.writeString(directory.resolve("output/index.html"), "<p>old</p>");
            var callback = json.createObjectNode().put("workspaceGeneration", request.workspaceGeneration())
                    .put("buildId", request.buildId().toString()).put("commitId", request.commitId())
                    .put("inputHash", request.inputHash()).put("status", "succeeded");
            callback.putObject("environment").put("staticValidatorVersion", "1");
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", callback);
            return null;
        }).when(agent).launchSourceBuild(any());
        var target = new java.util.concurrent.atomic.AtomicReference<String>();
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>old</p>"));
            target.set(call(request, "freeze", operation()).path("commitId").asText());
            call(request, "write", operation().put("path", "index.html").put("content", "<p>draft</p>"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("message", "synthetic")));
        });
        awaitTerminal(submit("history-draft").taskId(), "FAILED");
        String head = sources.locked(states.requireLive(app), workspace -> workspace.head());
        run((request, events) -> {
            var launched = call(request, "build", operation().put("commitId", target.get()).put("history", true));
            var completed = call(request, "build-status", json.createObjectNode().put("buildId",
                    launched.path("buildId").asText()));
            assertThat(completed.path("status").asText()).isEqualTo("succeeded");
            assertThat(completed.path("previewUrl").asText()).startsWith("/api/static/v/");
            events.accept(new GenerationEvent("history_preview", completed));
            events.accept(new GenerationEvent("completed", json.createObjectNode().put("chatOnly", true)));
        });
        awaitTerminal(submit("history-preview").taskId(), "SUCCEEDED");
        String unchanged = sources.locked(states.requireLive(app), workspace -> workspace.head());
        assertThat(unchanged).isEqualTo(head);
        var visible = coordinator.active(app, OWNER).historyPreview();
        assertThat(visible.path("commitId").asText()).isEqualTo(target.get());
        assertThat(visible.path("expiresAt").isTextual()).isTrue();
        jdbc.update("UPDATE app_source_artifact SET expires_at=clock_timestamp()-interval '1 second' "
                + "WHERE app_id=?", app);
        assertThat(coordinator.active(app, OWNER).historyPreview()).isNull();
    }

    @Test
    void rejectedOutputPersistsFailureAndLeavesExchangeUntilPythonStops() throws Exception {
        var cleanupRequested = new CompletableFuture<UUID>();
        var pythonStopped = new AtomicBoolean();
        when(agent.cancelSourceBuild(any())).thenAnswer(call -> {
            cleanupRequested.complete(call.getArgument(0));
            return pythonStopped.get() ? PythonAgentClient.CancelStatus.STOPPED : PythonAgentClient.CancelStatus.PENDING;
        });
        doAnswer(call -> {
            SourceBuildRequest request = call.getArgument(0);
            var result = json.createObjectNode().put("workspaceGeneration", request.workspaceGeneration())
                    .put("buildId", request.buildId().toString()).put("commitId", request.commitId())
                    .put("inputHash", request.inputHash()).put("status", "succeeded");
            result.putObject("environment").put("staticValidatorVersion", "1");
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", result);
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", result);
            return null;
        }).when(agent).launchSourceBuild(any());
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>keep</p>"));
            var launched = call(request, "build", operation());
            var failed = call(request, "build-status", json.createObjectNode().put("buildId",
                    launched.path("buildId").asText()));
            assertThat(failed.path("status").asText()).isEqualTo("failed");
            assertThat(failed.path("errorCode").asText()).isEqualTo("INVALID_ARTIFACT_INDEX");
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("message", "synthetic")));
        });
        UUID taskId = submit("invalid-build").taskId();
        UUID buildId = cleanupRequested.get(30, TimeUnit.SECONDS);
        Path exchange = root.resolve("source_builds").resolve(buildId.toString());
        assertThat(exchange.resolve("work")).isDirectory();
        assertThat(jdbc.queryForMap("SELECT status,cleaned_at FROM generation_task WHERE task_id=?", taskId))
                .containsEntry("status", "FAILED").containsEntry("cleaned_at", null);
        verifyNoInteractions(receiver);
        var working = (Set<?>) ReflectionTestUtils.getField(coordinator, "working");
        await().atMost(Duration.ofSeconds(15)).until(() -> !working.contains(taskId));
        pythonStopped.set(true);
        ReflectionTestUtils.invokeMethod(coordinator, "runOrRecover", taskId, app);
        assertThat(exchange).doesNotExist();
        assertThat(jdbc.queryForMap("SELECT cleaned_at FROM generation_task WHERE task_id=?", taskId))
                .doesNotContainEntry("cleaned_at", null);
    }

    @Test
    void volumeLossCancelsOnlyBuildsWithExactFencedTerminationProofInRecoveryTransaction() throws Exception {
        SourceWorkspaceState fenced;
        try (var ticket = barrier.begin("synthetic-fence")) {
            var active = states.initialize(states.requireLive(app), ticket);
            fenced = sources.locked(active, workspace -> states.markReclaimed(active, ticket));
        }
        UUID recoveryId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO app_source_recovery(recovery_id,app_id,repository_id,reclaimed_generation,
                    lost_after_revision,lost_through_revision,phase)
                VALUES (?,?,?,?,0,0,'NO_BACKUP')
                """, recoveryId, app, fenced.repositoryId(), fenced.generation());
        long oldGeneration = fenced.generation() - 1;
        UUID oldTask = seedLossTask(fenced, oldGeneration, "RUNNING");
        UUID currentTask = seedLossTask(fenced, fenced.generation(), "SUCCEEDED");
        UUID stopped = seedLossBuild(oldTask, "running");
        UUID noProof = seedLossBuild(oldTask, "running");
        UUID wrongGeneration = seedLossBuild(oldTask, "received");
        UUID completed = seedLossBuild(oldTask, "succeeded");
        UUID current = seedLossBuild(currentTask, "running");
        UUID proofId = UUID.randomUUID();
        var proof = new BuildStopProof(proofId, stopped, oldGeneration, "old-daemon", "a".repeat(64));
        var loss = new Loss(null, 0, 0, List.of(proof,
                new BuildStopProof(UUID.randomUUID(), wrongGeneration, fenced.generation(), "old-daemon", "a".repeat(64)),
                new BuildStopProof(UUID.randomUUID(), completed, oldGeneration, "old-daemon", "a".repeat(64)),
                new BuildStopProof(UUID.randomUUID(), current, fenced.generation(), "old-daemon", "a".repeat(64))));
        var recovery = new SourceGenerationRecovery(journal, provider(artifacts));
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        assertThatThrownBy(() -> recovery.settleLoss(fenced, loss)).isInstanceOf(IllegalStateException.class);

        transaction.executeWithoutResult(status -> {
            recordLossProofs(recoveryId, loss.buildStops());
            recovery.settleLoss(fenced, loss);
            assertThat(lossBuildStatus(stopped)).isEqualTo("cancelled");
            status.setRollbackOnly();
        });
        assertThat(lossBuildStatus(stopped)).isEqualTo("running");
        assertThat(jdbc.queryForObject("SELECT source_settled FROM generation_task WHERE task_id=?",
                Boolean.class, oldTask)).isFalse();

        transaction.executeWithoutResult(status -> {
            recordLossProofs(recoveryId, loss.buildStops());
            recovery.settleLoss(fenced, loss);
        });
        var second = new BuildStopProof(UUID.randomUUID(), stopped, oldGeneration, "old-daemon", "b".repeat(64));
        var late = new BuildStopProof(UUID.randomUUID(), noProof, oldGeneration, "old-daemon", "c".repeat(64));
        var supplement = List.of(second, late);
        jdbc.update("UPDATE app_source_workspace SET workspace_status='ACTIVE',workspace_generation=? WHERE app_id=?",
                fenced.generation() + 1, app);
        jdbc.update("UPDATE app_source_recovery SET phase='RESTORED' WHERE recovery_id=?", recoveryId);
        transaction.executeWithoutResult(status -> recovery.settleLostBuilds(fenced, supplement));
        assertThat(lossBuildStatus(noProof)).isEqualTo("running");
        transaction.executeWithoutResult(status -> {
            recordLossProofs(recoveryId, supplement);
            recovery.settleLostBuilds(fenced, supplement);
        });
        assertThat(lossBuildStatus(stopped)).isEqualTo("cancelled");
        assertThat(jdbc.queryForMap("""
                SELECT result->>'pythonStopped' AS stopped, result #>> '{stopProof,proofId}' AS proof,
                       result #>> '{stopProof,evidenceSha256}' AS evidence
                FROM generation_source_build WHERE build_id=?
                """, stopped)).containsEntry("stopped", "true").containsEntry("proof", proofId.toString())
                .containsEntry("evidence", "a".repeat(64));
        assertThat(lossBuildStatus(noProof)).isEqualTo("cancelled");
        assertThat(lossBuildStatus(wrongGeneration)).isEqualTo("received");
        assertThat(lossBuildStatus(completed)).isEqualTo("succeeded");
        assertThat(lossBuildStatus(current)).isEqualTo("running");
        assertThat(jdbc.queryForObject("SELECT source_settled FROM generation_task WHERE task_id=?",
                Boolean.class, oldTask)).isTrue();
    }

    private void recordLossProofs(UUID recoveryId, List<BuildStopProof> proofs) {
        jdbc.update("""
                UPDATE app_source_recovery SET build_stop_proofs=build_stop_proofs || CAST(? AS jsonb)
                WHERE recovery_id=?
                """, json.valueToTree(proofs).toString(), recoveryId);
    }

    private UUID seedLossTask(SourceWorkspaceState workspace, long generation, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO generation_task(task_id,app_id,user_id,client_request_id,code_gen_type,message,status,
                    source_repository_id,source_generation)
                VALUES (?,?,?,?,'multi_file','synthetic',?,?,?)
                """, id, workspace.appId(), workspace.ownerId(), id.toString(), status, workspace.repositoryId(), generation);
        return id;
    }

    private UUID seedLossBuild(UUID task, String status) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO generation_source_build(build_id,task_id,operation_id,phase,history,commit_id,revision,
                    input_hash,fingerprint,execution_token_hash,status)
                VALUES (?,?,?,'build',false,?,1,?,?,?,?)
                """, id, task, id, "a".repeat(40), "b".repeat(64), "c".repeat(64), "d".repeat(64), status);
        return id;
    }

    private String lossBuildStatus(UUID build) {
        return jdbc.queryForObject("SELECT status FROM generation_source_build WHERE build_id=?", String.class, build);
    }

    @Test
    void cancellationFencesLateSourceAndBuildCallbacksAndSettlesSavedDraft() throws Exception {
        var running = new CompletableFuture<SourceBuildRequest>();
        var cancelled = new CompletableFuture<Void>();
        doAnswer(call -> {
            running.complete(call.getArgument(0));
            return null;
        }).when(agent).launchSourceBuild(any());
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>kept</p>"));
            var frozen = call(request, "freeze", operation());
            call(request, "build", operation().put("commitId", frozen.path("commitId").asText()));
            cancelled.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> call(request, "write",
                    operation().put("path", "index.html").put("content", "<p>too late</p>")))
                    .isInstanceOf(BusinessException.class);
            var build = running.get();
            var callback = json.createObjectNode().put("buildId", build.buildId().toString())
                    .put("commitId", build.commitId()).put("inputHash", build.inputHash()).put("status", "succeeded");
            assertThatThrownBy(() -> call(request, "build-result", callback)).isInstanceOf(BusinessException.class);
            events.accept(new GenerationEvent("cancelled", json.createObjectNode()));
        });
        var submitted = submit("cancel");
        var build = running.get(10, TimeUnit.SECONDS);
        var owner = new User();
        owner.setId(OWNER);
        try {
            assertThat(coordinator.cancel(submitted.taskId(), owner).code()).isNull();
        } finally {
            cancelled.complete(null);
        }
        awaitTerminal(submitted.taskId(), "CANCELLED");
        verify(agent).cancelSourceBuild(build.buildId());
        verifyNoInteractions(receiver);
        sources.locked(states.requireLive(app), workspace -> {
            assertThat(new String(workspace.read("index.html"), StandardCharsets.UTF_8)).isEqualTo("<p>kept</p>");
            assertThat(workspace.head()).isEqualTo(build.commitId());
            return null;
        });
    }

    @Test
    void resumedBuildPublishesOnlyReferencedAuthorizedImagesAndReusesAlreadyPublicAddress() throws Exception {
        fixedStaticBuilds();
        long pending = app;
        long unused = app + 2;
        String key = fixtureImage(pending, OWNER, app);
        String unusedKey = fixtureImage(unused, OWNER, app);
        String url = PUBLIC_IMAGES + "public-assets/" + key.substring(key.lastIndexOf('/') + 1);
        run((request, events) -> {
            assertThat(coordinator.reserveImage(app, UUID.fromString(request.taskId()), pending, request.executionToken()))
                    .isEqualTo(url);
            coordinator.reserveImage(app, UUID.fromString(request.taskId()), unused, request.executionToken());
            call(request, "write", operation().put("path", "index.html").put("content", "<img src='" + url + "'>"
                    + "<img src='https://external.example.invalid/public-assets/external.png'>"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("code", "MODEL_ERROR")));
        });
        UUID previous = submit("reserve-before-failure").taskId();
        awaitTerminal(previous, "FAILED");
        verify(cos, never()).copyToPublic(anyString(), anyString());
        run((request, events) -> {
            assertThatThrownBy(() -> coordinator.signImages(app, UUID.fromString(request.taskId()), request.executionToken(),
                    List.of(pending))).isInstanceOf(BusinessException.class);
            completeBuild(request, events);
        });
        UUID next = submit("reuse-reservation").taskId();
        awaitTerminal(next, "SUCCEEDED");
        verify(cos).copyToPublic(key, url.substring(PUBLIC_IMAGES.length()));
        verify(cos, never()).copyToPublic(org.mockito.ArgumentMatchers.eq(unusedKey), anyString());
        assertThat(jdbc.queryForObject("""
                SELECT asset_publish_manifest->0->>'taskId' FROM generation_task WHERE task_id=?
                """, String.class, next)).isEqualTo(previous.toString());
        jdbc.update("UPDATE generation_task SET image_asset_reservations=NULL WHERE task_id=?", previous);
        run(this::completeBuild);
        awaitTerminal(submit("reuse-published-address").taskId(), "SUCCEEDED");
        verify(cos).copyToPublic(key, url.substring(PUBLIC_IMAGES.length()));
        verify(cos, never()).signPrivate(anyString());
        verifyNoInteractions(staging);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cross-app", "wrong-owner", "revoked", "unknown", "copy-failed"})
    void badImageInResumedOutputDoesNotReplaceTheLastGoodPreview(String scenario) throws Exception {
        fixedStaticBuilds();
        UUID baseline = successfulBaseline();
        long image = app;
        String privateKey = switch (scenario) {
            case "cross-app" -> fixtureImage(image, OWNER, app + 1);
            case "wrong-owner" -> fixtureImage(image, OWNER + 1, app);
            case "unknown" -> "chat-attachments/fixture/unknown.png";
            default -> fixtureImage(image, OWNER, app);
        };
        String key = "public-assets/" + privateKey.substring(privateKey.lastIndexOf('/') + 1);
        String url = PUBLIC_IMAGES + key;
        if (List.of("cross-app", "wrong-owner").contains(scenario)) {
            jdbc.update("UPDATE user_image_attachment SET public_object_key=?,public_url=?,published_at=clock_timestamp() WHERE id=?",
                    key, url, image);
        }
        run((request, events) -> {
            if (List.of("revoked", "copy-failed").contains(scenario)) {
                coordinator.reserveImage(app, UUID.fromString(request.taskId()), image, request.executionToken());
            }
            call(request, "write", operation().put("path", "index.html").put("content", "<img src='" + url + "'>"));
            events.accept(new GenerationEvent("failed", json.createObjectNode().put("code", "MODEL_ERROR")));
        });
        UUID first = submit("failed-reservation").taskId();
        awaitTerminal(first, "FAILED");
        if (scenario.equals("revoked")) {
            jdbc.update("UPDATE generation_task SET image_asset_reservations=NULL WHERE task_id=?", first);
        } else if (scenario.equals("copy-failed")) {
            doAnswer(call -> { throw new BusinessException(ErrorCode.OPERATION_ERROR); })
                    .when(cos).copyToPublic(privateKey, key);
        }
        assertThat(currentArtifact()).isEqualTo(baseline);
        run(this::completeBuild);
        UUID next = submit("blocked-material").taskId();
        awaitTerminal(next, "FAILED");
        assertThat(currentArtifact()).isEqualTo(baseline);
        assertThat(jdbc.queryForObject("SELECT failure_code FROM generation_task WHERE task_id=?", String.class, next))
                .isEqualTo(scenario.equals("copy-failed") ? "IMAGE_ASSET_COPY_FAILED" : "IMAGE_ASSET_NOT_AUTHORIZED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM app_source_artifact WHERE app_id=? AND ready", Long.class, app))
                .isEqualTo(1L);
        if (scenario.equals("copy-failed")) {
            verify(cos).copyToPublic(privateKey, key);
        } else {
            verify(cos, never()).copyToPublic(anyString(), anyString());
        }
        verifyNoInteractions(staging);
    }

    private String fixtureImage(long id, long owner, long appId) {
        String key = "chat-attachments/fixture/" + UUID.randomUUID() + ".png";
        jdbc.update("""
                INSERT INTO user_image_attachment(id,user_id,app_id,object_key,mime_type,size_bytes,width,height)
                VALUES (?,?,?,?,'image/png',1,1,1)
                """, id, owner, appId, key);
        return key;
    }

    private void fixedStaticBuilds() throws Exception {
        when(receiver.receive(any(), any())).thenAnswer(call -> artifacts.receive(call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            artifacts.markReady(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(receiver).markReady(any(), any(), any());
        doAnswer(call -> {
            SourceBuildRequest request = call.getArgument(0);
            Path directory = root.resolve("source_builds").resolve(request.directoryId().toString());
            Files.copy(directory.resolve("input/index.html"), directory.resolve("output/index.html"));
            var callback = json.createObjectNode().put("workspaceGeneration", request.workspaceGeneration())
                    .put("buildId", request.buildId().toString()).put("commitId", request.commitId())
                    .put("inputHash", request.inputHash()).put("status", "succeeded");
            callback.putObject("environment").put("staticValidatorVersion", "1");
            coordinator.sourceOperation(app, request.taskId(), request.executionToken(), "build-result", callback);
            return null;
        }).when(agent).launchSourceBuild(any());
    }

    private void completeBuild(GenerationRequest request, Consumer<GenerationEvent> events) {
        var launched = call(request, "build", operation());
        var done = call(request, "build-status", json.createObjectNode().put("buildId", launched.path("buildId").asText()));
        assertThat(done.path("status").asText()).isEqualTo("succeeded");
        var completed = json.createObjectNode();
        completed.putObject("buildResult").put("success", true).put("buildId", done.path("buildId").asText());
        events.accept(new GenerationEvent("completed", completed));
    }

    private UUID successfulBaseline() throws Exception {
        run((request, events) -> {
            call(request, "write", operation().put("path", "index.html").put("content", "<p>last good</p>"));
            completeBuild(request, events);
        });
        awaitTerminal(submit("previous-success").taskId(), "SUCCEEDED");
        return currentArtifact();
    }

    private UUID currentArtifact() {
        return jdbc.queryForObject("""
                SELECT artifact_id FROM app_source_artifact WHERE app_id=? AND ready AND NOT history
                ORDER BY revision DESC,created_at DESC LIMIT 1
                """, UUID.class, app);
    }

    private String baselineCommit(UUID artifact) {
        return jdbc.queryForObject("SELECT commit_id FROM app_source_artifact WHERE artifact_id=?", String.class, artifact);
    }

    private void releaseDeadExecution(UUID task) {
        var working = (Set<?>) ReflectionTestUtils.getField(coordinator, "working");
        await().atMost(Duration.ofSeconds(15)).until(() -> !working.contains(task));
        redisTemplate.delete(prefix + "lease:" + app);
    }

    private UUID pendingWrite(GenerationRequest request, String path, String before, String desired, String observed) {
        UUID task = UUID.fromString(request.taskId());
        UUID id = UUID.randomUUID();
        var mutation = json.createObjectNode().put("operationId", id.toString()).put("path", path)
                .put("content", desired).put("workspaceGeneration", request.workspaceGeneration());
        sources.locked(states.requireLive(app), workspace -> {
            journal.begin(task, "write", id, VersionedSources.fingerprint(mutation), json.createObjectNode()
                    .put("path", path).put("before", before).put("after", hash(desired)), desired.getBytes(StandardCharsets.UTF_8));
            if (observed != null) {
                workspace.write(path, observed.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        return id;
    }

    private static String hash(String content) {
        return VersionedSources.digest(content.getBytes(StandardCharsets.UTF_8));
    }

    private void simulateSavedFileBeforeJournalAcknowledgement(GenerationRequest request, String before) {
        UUID task = UUID.fromString(request.taskId());
        String content = "<p>recovered</p>";
        var mutation = operation().put("path", "index.html").put("content", content)
                .put("workspaceGeneration", request.workspaceGeneration());
        byte[] contents = content.getBytes(StandardCharsets.UTF_8);
        String after = VersionedSources.digest(contents);
        SourceWorkspaceState state = states.requireLive(app);
        sources.locked(state, workspace -> {
            journal.begin(task, "write", UUID.fromString(mutation.path("operationId").asText()),
                    VersionedSources.fingerprint(mutation), json.createObjectNode()
                            .put("path", "index.html").put("before", before).put("after", after), contents);
            workspace.write("index.html", contents);
            return null;
        });
    }

    private GenerationTaskCoordinator.Submission submit(String name) {
        try (var ticket = barrier.begin("synthetic-submission")) {
            return coordinator.submit(states.requireLive(app),
                    new GenerationTaskCoordinator.SubmitRequest(app, "合成数据", name, List.of()), ticket);
        }
    }

    private void awaitTerminal(UUID task, String status) throws Exception {
        work.get(30, TimeUnit.SECONDS);
        long limit = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < limit) {
            var row = jdbc.queryForMap("""
                    SELECT status,source_settled,cleaned_at,staging_path FROM generation_task WHERE task_id=?
                    """, task);
            if (row.get("cleaned_at") != null) {
                assertThat(row).containsEntry("status", status).containsEntry("source_settled", true)
                        .containsEntry("staging_path", null);
                return;
            }
            Thread.sleep(20);
        }
        assertThat(jdbc.queryForMap("""
                SELECT status,source_settled,cleaned_at FROM generation_task WHERE task_id=?
                """, task)).containsEntry("status", status).containsEntry("source_settled", true)
                .doesNotContainEntry("cleaned_at", null);
    }

    private ObjectNode operation() {
        return json.createObjectNode().put("operationId", UUID.randomUUID().toString());
    }

    private JsonNode call(GenerationRequest generation, String action, ObjectNode body) {
        return coordinator.sourceOperation(app, UUID.fromString(generation.taskId()), generation.executionToken(), action,
                body.put("workspaceGeneration", generation.workspaceGeneration()));
    }

    private void run(Scenario scenario) {
        work = new CompletableFuture<>();
        var completed = work;
        doAnswer(invocation -> {
            try {
                scenario.run(invocation.getArgument(0), invocation.getArgument(2));
                completed.complete(null);
            } catch (Exception | AssertionError failure) {
                completed.completeExceptionally(failure);
                throw failure;
            }
            return null;
        }).when(agent).generate(any(), any(), any());
    }

    @FunctionalInterface
    private interface Scenario {
        void run(GenerationRequest request, Consumer<GenerationEvent> output) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }
}
