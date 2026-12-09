package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zdan.paimengaicodemother.agent.AgentMemory.Change;
import com.zdan.paimengaicodemother.agent.AgentMemory.Document;
import com.zdan.paimengaicodemother.agent.AgentMemory.Mode;
import com.zdan.paimengaicodemother.agent.AgentMemory.Region;
import com.zdan.paimengaicodemother.agent.AgentMemory.Snapshot;
import com.zdan.paimengaicodemother.agent.AgentMemory.Stage;
import com.zdan.paimengaicodemother.agent.PythonAgentClient;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.ActiveRun;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.AgentException;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.CancelStatus;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.CommitResult;
import com.zdan.paimengaicodemother.agent.PythonAgentClient.GenerationRequest;
import com.zdan.paimengaicodemother.ai.enums.CodeGenTypeEnum;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.exception.ThrowUtils;
import com.zdan.paimengaicodemother.manager.CosManager;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.service.ChatImageService;
import com.zdan.paimengaicodemother.task.AgentMemoryRepository.Outcome;
import com.zdan.paimengaicodemother.task.GenerationTask.Status;
import com.zdan.paimengaicodemother.task.TaskEventStreamService.Lease;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;

import static com.zdan.paimengaicodemother.task.ProcessSnapshot.copyFields;
import static com.zdan.paimengaicodemother.task.ProcessSnapshot.limitText;

@Slf4j
@Service
public class GenerationTaskCoordinator {
    private static final String CANCELLED_MESSAGE = "已停止生成";
    private static final Duration CANCEL_WATCH_INTERVAL = Duration.ofMillis(250);

    private final GenerationTaskStore store;
    private final TaskEventStreamService events;
    private final WorkspaceStagingManager workspace;
    private final GenerationRateLimitService rateLimit;
    private final PythonAgentClient agent;
    private final ObjectMapper mapper;
    private final WriteBarrier writeBarrier;
    private final CosManager cos;
    private final WorkspaceFiles workspaceFiles;
    private final boolean directWorkspaces;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService clock = Executors.newScheduledThreadPool(2);
    private final Map<UUID, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private RedisMessageListenerContainer cancellationListener;
    private final Set<UUID> working = ConcurrentHashMap.newKeySet();
    private final Set<Long> deletingHistory = ConcurrentHashMap.newKeySet();

    @org.springframework.beans.factory.annotation.Autowired
    public GenerationTaskCoordinator(GenerationTaskStore store, TaskEventStreamService events, WorkspaceStagingManager workspace,
                                     GenerationRateLimitService rateLimit, PythonAgentClient agent, ObjectMapper mapper,
                                     WriteBarrier writeBarrier, CosManager cos, WorkspaceFiles workspaceFiles) {
        this(store, events, workspace, rateLimit, agent, mapper, writeBarrier, cos, workspaceFiles, true);
    }

    GenerationTaskCoordinator(GenerationTaskStore store, TaskEventStreamService events, WorkspaceStagingManager workspace,
                                     GenerationRateLimitService rateLimit, PythonAgentClient agent, ObjectMapper mapper,
                                     WriteBarrier writeBarrier, CosManager cos) {
        this(store, events, workspace, rateLimit, agent, mapper, writeBarrier, cos, null, false);
    }

    private GenerationTaskCoordinator(GenerationTaskStore store, TaskEventStreamService events, WorkspaceStagingManager workspace,
                                     GenerationRateLimitService rateLimit, PythonAgentClient agent, ObjectMapper mapper,
                                     WriteBarrier writeBarrier, CosManager cos, WorkspaceFiles workspaceFiles,
                                     boolean directWorkspaces) {
        this.store = store;
        this.events = events;
        this.workspace = workspace;
        this.rateLimit = rateLimit;
        this.agent = agent;
        this.mapper = mapper;
        this.writeBarrier = writeBarrier;
        this.cos = cos;
        this.workspaceFiles = workspaceFiles;
        this.directWorkspaces = directWorkspaces;
    }

    public Submission submit(Long appId, String message, String requestId, long userId) {
        return submit(appId, message, requestId, userId, List.of());
    }

    public Submission submit(Long appId, String message, String requestId, long userId, List<Long> imageIds) {
        return writeBarrier.write("generation.submit:" + appId,
                () -> submitAdmitted(appId, message, requestId, userId, imageIds));
    }

    private Submission submitAdmitted(Long appId, String message, String requestId, long userId, List<Long> imageIds) {
        ThrowUtils.throwIf(appId == null || appId <= 0 || requestId == null || requestId.isBlank()
                || requestId.length() > 200 || requestId.indexOf(0) >= 0,
                ErrorCode.PARAMS_ERROR, "应用、指令或请求标识无效");

        boolean first = requestId.equals("init:" + appId);
        var preflight = store.admission(appId, session -> {
            App app = requireOwner(session.app(appId), userId);
            Submission existing = existingSubmission(session, appId, requestId);
            if (existing == null && first) {
                existing = initialConflict(session, appId);
            }
            if (existing != null) {
                return new Preflight(existing, null);
            }
            var input = submissionInput(app, message, imageIds, first);
            session.checkBindableImages(input.imageIds(), userId, appId);
            return new Preflight(null, input.prompt());
        });
        if (preflight.existing() != null) {
            return preflight.existing();
        }

        BusinessException validationFailure = validateSubmissionInput(preflight.prompt());
        Submission submission = store.admission(appId, session -> {
            App app = requireOwner(session.app(appId), userId);
            Submission existing = existingSubmission(session, appId, requestId);
            if (existing != null) {
                return existing;
            }
            if (validationFailure != null) {
                throw validationFailure;
            }
            if (first) {
                Submission conflict = initialConflict(session, appId);
                if (conflict != null) {
                    return conflict;
                }
            }
            var input = submissionInput(app, message, imageIds, first);
            ThrowUtils.throwIf(!preflight.prompt().equals(input.prompt()), ErrorCode.OPERATION_ERROR,
                    "生成指令已变化，请稍后重试");
            String type = app.getCodeGenType();
            UUID id = UUID.randomUUID();
            var task = directWorkspaces
                    ? GenerationTask.direct(id, appId, userId, requestId, type, input.prompt(),
                            workspace.directPaths(appId, type))
                    : new GenerationTask(id, appId, userId, requestId, type, input.prompt(), Status.RUNNING, null,
                            null, null, null, workspace.paths(appId, type, id), null, false, false);
            // 创建事务重新检查图片归属并绑定，冲突时回滚，限流在绑定成功之后执行。
            session.create(task, input.imageIds(), rateLimit::acquire, agent.memoryMode());
            return submission(task, false, false, "");
        });
        if (submission.taskId() != null && !submission.reused() && !submission.conflict()) {
            enqueue(submission.taskId(), appId);
        }
        return submission;
    }

    private BusinessException validateSubmissionInput(String prompt) {
        try {
            agent.validateInput(prompt);
            return null;
        } catch (BusinessException error) {
            // 预检期间可能已有请求获准，等重新取得应用锁再决定是否返回这个错误。
            return error;
        }
    }

    private static Submission existingSubmission(GenerationTaskStore.Session session, long appId, String requestId) {
        GenerationTask existing = session.byRequest(appId, requestId);
        if (existing != null) {
            return submission(existing, true, false, "");
        }
        GenerationTask active = session.active(appId);
        if (active != null) {
            return submission(active, false, true, "该应用正在生成");
        }
        if (session.writerPending(appId)) {
            return new Submission(null, Long.toString(appId), null, false, true,
                    "上一轮工作区写入尚未退出", "WRITER_PENDING");
        }
        if (session.publicationPending(appId)) {
            return new Submission(null, Long.toString(appId), null, false, true,
                    "应用发布等待恢复", "PUBLICATION_PENDING");
        }
        return null;
    }

    private Submission initialConflict(GenerationTaskStore.Session session, long appId) {
        if (session.hasTask(appId)) {
            return new Submission(null, Long.toString(appId), null, false, true, "该应用已有生成任务", "TASK_EXISTS");
        }
        try {
            if (agent.hasHistory(appId)) {
                return new Submission(null, Long.toString(appId), null, false, true, "该应用已有对话", "HISTORY_EXISTS");
            }
        } catch (AgentException error) {
            log.warn("初始化历史复查失败，appId={}", appId, error);
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "暂时无法核对对话历史，请稍后重试");
        }
        return null;
    }

    private static SubmissionInput submissionInput(App app, String message, List<Long> imageIds, boolean first) {
        List<Long> ids = ChatImageService.resolveImageIds(
                first && (imageIds == null || imageIds.isEmpty()) ? app.getInitImageIds() : imageIds);
        String prompt = message;
        if (prompt == null || prompt.isBlank()) {
            if (first && app.getInitPrompt() != null && !app.getInitPrompt().isBlank()) {
                prompt = app.getInitPrompt();
            } else if (!ids.isEmpty()) {
                prompt = ChatImageService.IMAGE_ONLY_PROMPT;
            }
        }
        ThrowUtils.throwIf(prompt == null || prompt.isBlank(), ErrorCode.PARAMS_ERROR, "请填写有效指令或上传图片");
        ThrowUtils.throwIf(CodeGenTypeEnum.getEnumByValue(app.getCodeGenType()) == null, ErrorCode.PARAMS_ERROR,
                "代码生成类型无效");
        return new SubmissionInput(prompt, ids);
    }

    private record Preflight(Submission existing, String prompt) {
    }

    private record SubmissionInput(String prompt, List<Long> imageIds) {
    }

    public List<SignedImage> signImages(long appId, UUID taskId, String executionToken, List<Long> imageIds) {
        return assertCurrentExecution(appId, taskId, executionToken, (session, task) -> {
            List<Long> requested = ChatImageService.resolveImageIds(imageIds);
            var allowed = task.imageAttachments().stream().map(ChatImageVO::id).collect(Collectors.toSet());
            ThrowUtils.throwIf(!allowed.containsAll(requested), ErrorCode.NO_AUTH_ERROR, "图片不属于本轮任务");
            return requested.stream().map(id -> new SignedImage(Long.toString(id),
                    cos.signPrivate(session.boundImage(task, id).objectKey()))).toList();
        });
    }

    public String reserveImage(long appId, UUID taskId, long imageId, String executionToken) {
        return assertCurrentExecution(appId, taskId, executionToken, (session, task) -> {
            var image = session.boundImage(task, imageId);
            for (var reservation : task.imageAssetReservations()) {
                if (reservation.imageId() == imageId) {
                    return reservation.publicUrl();
                }
            }
            String key = image.publicObjectKey();
            String url = image.publicUrl();
            if (key == null) {
                key = "public-assets/" + image.objectKey().substring(image.objectKey().lastIndexOf('/') + 1);
                url = cos.publicUrl(key);
            }
            session.reserveImage(task, new ImageAssetReservation(task.id(), imageId, key, url));
            return url;
        });
    }

    public void authorizeExecution(long appId, UUID taskId, String executionToken) {
        assertCurrentExecution(appId, taskId, executionToken, (session, task) -> null);
    }

    public void startValidation(long appId, UUID taskId, String token, String buildId) {
        validateBuildId(buildId);
        assertCurrentExecution(appId, taskId, token, (session, task) -> {
            if (task.direct() && buildId.equals(task.validationBuildId()) && task.validationTreeOid() == null) {
                return null;
            }
            if (!task.direct() || !session.startValidation(taskId, token, buildId)) {
                throw new WorkspaceConflict("VALIDATION_STALE", "无法登记当前工作区验证");
            }
            return null;
        });
    }

    public void completeValidation(long appId, UUID taskId, String token, String buildId, String treeOid,
                                   String artifactDigest) {
        validateBuildId(buildId);
        ThrowUtils.throwIf(treeOid == null || !treeOid.matches("[0-9a-f]{40}|[0-9a-f]{64}")
                || artifactDigest != null && !artifactDigest.matches("[0-9a-f]{64}"),
                ErrorCode.PARAMS_ERROR, "工作区验证回执格式无效");
        assertCurrentExecution(appId, taskId, token, (session, task) -> {
            if (!task.direct() || !buildId.equals(task.validationBuildId())
                    || WorkspaceValidation.vue(task.codeGenType()) != (artifactDigest != null)) {
                throw new WorkspaceConflict("VALIDATION_STALE", "工作区验证已失效或缺少产物摘要");
            }
            if (treeOid.equals(task.validationTreeOid()) && java.util.Objects.equals(artifactDigest,
                    task.validationArtifactDigest())) {
                return null;
            }
            try {
                var git = WorkspaceGit.inspect(task.paths().current(), false);
                if (!treeOid.equals(git.treeOid())) {
                    throw new IOException("验证回执与当前源码树不一致");
                }
                if (WorkspaceValidation.vue(task.codeGenType())
                        && !WorkspaceGit.matchesVueSources(task.paths().current(), treeOid, workspaceFiles)) {
                    throw new IOException("验证回执与实际 Vue 源码不一致");
                }
                WorkspaceValidation.checkedReceipt(workspaceFiles, task.paths().current(), task.codeGenType(),
                        git, artifactDigest, true);
            } catch (IOException | UncheckedIOException error) {
                log.warn("工作区验证回执检查失败，appId={} taskId={}，{}", appId, taskId, error.getMessage());
                throw new WorkspaceConflict("VALIDATION_STALE", "工作区版本或构建产物与验证回执不一致");
            }
            if (!session.completeValidation(taskId, token, buildId, treeOid, artifactDigest)) {
                throw new WorkspaceConflict("VALIDATION_STALE", "工作区验证已失效");
            }
            return null;
        });
    }

    public void preflightAssets(long appId, UUID taskId, String token) {
        assertCurrentExecution(appId, taskId, token, (session, task) -> {
            ThrowUtils.throwIf(!task.direct(), ErrorCode.PARAMS_ERROR, "工作区模式无效");
            try {
                boolean vue = WorkspaceValidation.vue(task.codeGenType());
                Path root = vue ? task.paths().current().resolve("dist") : task.paths().current();
                var artifacts = workspaceFiles.verifiedFiles(root, !vue, vue);
                WorkspaceFiles.requireIndex(artifacts);
                WorkspaceValidation.manifest(session, task, artifacts);
            } catch (IOException error) {
                throw new WorkspaceConflict("MATERIAL_PENDING", "素材预检未通过，请检查页面产物与素材引用");
            }
            return null;
        });
    }

    private static void validateBuildId(String buildId) {
        ThrowUtils.throwIf(buildId == null || !buildId.matches("[A-Za-z0-9_-]{1,100}"),
                ErrorCode.PARAMS_ERROR, "构建标识格式无效");
    }

    private <T> T assertCurrentExecution(long appId, UUID taskId, String token,
                                         BiFunction<GenerationTaskStore.Session, GenerationTask, T> action) {
        ThrowUtils.throwIf(appId <= 0 || token == null || token.isBlank(), ErrorCode.NO_AUTH_ERROR, "执行租约无效");
        return store.lockDelivery(appId, session -> {
            GenerationTask task = session.byId(taskId);
            var app = session.app(appId);
            ThrowUtils.throwIf(task == null || task.appId() != appId || task.status() != Status.RUNNING
                            || app == null || app.getUserId() != task.userId() || task.cancelRequestedAt() != null
                            || (task.direct() && !session.currentDirectWriter(taskId, token))
                            || !events.authorize(appId, taskId, token),
                    ErrorCode.NO_AUTH_ERROR, "执行租约无效");
            return action.apply(session, task);
        });
    }

    public Summary active(Long appId, long userId) {
        ThrowUtils.throwIf(appId == null || appId <= 0, ErrorCode.PARAMS_ERROR, "应用 ID 无效");
        requireOwner(store.app(appId), userId);
        GenerationTask task = store.activeOrRecent(appId);
        if (task == null) {
            return null;
        }
        return new Summary(task.id(), appId.toString(), task.status().apiValue(), task.resultCommitted(),
                events.available(task.id()));
    }

    GenerationTask authorizedTask(UUID taskId, long userId) {
        GenerationTask task = store.byId(taskId);
        ThrowUtils.throwIf(task == null, ErrorCode.NOT_FOUND_ERROR, "任务不存在");
        requireOwner(store.app(task.appId()), userId);
        return task;
    }

    GenerationTask authorizedTaskForCancellation(UUID taskId, User user) {
        GenerationTask task = store.byId(taskId);
        ThrowUtils.throwIf(task == null, ErrorCode.NOT_FOUND_ERROR, "任务不存在");
        App app = store.app(task.appId());
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在或正在删除");
        ThrowUtils.throwIf(!app.getUserId().equals(user.getId()) && !UserConstant.ADMIN_ROLE.equals(user.getUserRole()),
                ErrorCode.NO_AUTH_ERROR, "无权停止该任务");
        return task;
    }

    public Cancellation cancel(UUID taskId, User user) {
        GenerationTask task = authorizedTaskForCancellation(taskId, user);
        long appId = task.appId();
        Cancellation result = store.withDelivery(appId, session -> requestCancel(session, taskId));
        if (result == null) {
            // 已持久化的 COMMITTING 可以直接拒绝，避免让取消请求等待整个目录交付。
            GenerationTask latest = store.byId(taskId);
            if (latest.status() == Status.COMMITTING) {
                return committingCancellation(taskId);
            }
            result = store.lockDelivery(appId, session -> requestCancel(session, taskId));
        }
        if (result.code() == null && result.status().equals(Status.RUNNING.apiValue())) {
            stopLocalRun(taskId);
            workers.execute(() -> {
                try {
                    events.publishCancellation(taskId);
                } catch (RuntimeException error) {
                    log.warn("发送取消通知失败，taskId={}", taskId, error);
                }
            });
            boolean stopped = stopPythonRun(taskId);
            enqueue(taskId, appId, stopped);
        }
        return result;
    }

    private Cancellation requestCancel(GenerationTaskStore.Session session, UUID taskId) {
        GenerationTask task = session.byId(taskId);
        return switch (task.status()) {
            case RUNNING -> {
                session.requestCancel(taskId);
                yield new Cancellation(taskId, task.status().apiValue(), null, null);
            }
            case COMMITTING -> committingCancellation(taskId);
            case CANCELLED -> new Cancellation(taskId, task.status().apiValue(), null, null);
            case SUCCEEDED, FAILED -> new Cancellation(taskId, task.status().apiValue(),
                    "TASK_ALREADY_FINISHED", "生成任务已结束");
        };
    }

    private static Cancellation committingCancellation(UUID taskId) {
        return new Cancellation(taskId, Status.COMMITTING.apiValue(), "TASK_COMMITTING", "正在交付生成结果");
    }

    private void stopLocalRun(UUID taskId) {
        ActiveRun run = activeRuns.get(taskId);
        if (run != null) {
            run.close();
        }
    }

    private boolean stopPythonRun(UUID taskId) {
        try {
            return agent.cancelGeneration(taskId.toString()) == CancelStatus.STOPPED;
        } catch (AgentException error) {
            log.warn("Python 停止状态待确认，taskId={}，{}", taskId, error.getMessage());
            return false;
        }
    }

    public boolean deleteApp(long appId) {
        return writeBarrier.write("app.delete:" + appId, () -> deleteAdmitted(appId));
    }

    private boolean deleteAdmitted(long appId) {
        boolean deleted = store.admission(appId, session -> {
            ThrowUtils.throwIf(session.active(appId) != null, ErrorCode.OPERATION_ERROR, "应用正在生成，请稍后删除");
            ThrowUtils.throwIf(session.writerPending(appId) || session.publicationPending(appId), ErrorCode.OPERATION_ERROR,
                    "应用工作区等待退出或恢复，请稍后删除");
            boolean removed = session.deleteApp(appId);
            ThrowUtils.throwIf(!removed, ErrorCode.OPERATION_ERROR, "删除应用失败");
            return removed;
        });
        // 删除事务已登记待清理的历史，恢复扫描也会处理这条记录。
        enqueueDeletion(appId);
        return deleted;
    }

    @EventListener(ApplicationReadyEvent.class)
    void startRecovery() {
        startCancellationListener();
        clock.scheduleWithFixedDelay(() -> {
            try {
                store.pending().forEach(task -> enqueue(task.id(), task.appId()));
                store.pendingHistoryDeletions().forEach(this::enqueueDeletion);
            } catch (RuntimeException error) {
                log.error("扫描待恢复任务失败", error);
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    synchronized void startCancellationListener() {
        if (cancellationListener == null) {
            cancellationListener = events.cancellationListener(this::stopLocalRun);
        }
        try {
            cancellationListener.start();
        } catch (RuntimeException error) {
            log.warn("任务取消订阅暂不可用，运行中的任务将回查数据库", error);
        }
    }

    private void enqueue(UUID id, long appId) {
        enqueue(id, appId, false);
    }

    private void enqueue(UUID id, long appId, boolean stopped) {
        if (!working.add(id)) {
            return;
        }
        workers.execute(() -> {
            try {
                runOrRecover(id, appId, stopped);
            } catch (RuntimeException error) {
                log.error("生成任务等待恢复，appId={} taskId={}", appId, id, error);
            } finally {
                working.remove(id);
            }
        });
    }

    private void enqueueDeletion(long appId) {
        if (!deletingHistory.add(appId)) {
            return;
        }
        workers.execute(() -> {
            try (var ticket = writeBarrier.recover("history.delete:" + appId)) {
                if (ticket != null) {
                    store.admission(appId, session -> {
                        if (session.historyDeletionPending(appId)) {
                            agent.deleteHistory(appId);
                            session.historyDeleted(appId);
                        }
                        return null;
                    });
                }
            } catch (RuntimeException error) {
                log.error("清理历史等待恢复，appId={}", appId, error);
            } finally {
                deletingHistory.remove(appId);
            }
        });
    }

    void runOrRecover(UUID id, long appId) {
        runOrRecover(id, appId, false);
    }

    private void runOrRecover(UUID id, long appId, boolean stopped) {
        try (var ticket = writeBarrier.recover("generation.run:" + id)) {
            if (ticket != null) {
                runRegistered(id, appId, stopped);
            }
        }
    }

    private void runRegistered(UUID id, long appId, boolean stopped) {
        var initial = store.byId(id);
        if (initial == null) {
            return;
        }
        java.util.function.Function<GenerationTaskStore.Session, RunDecision> decide = session -> {
            GenerationTask task = session.byId(id);
            if (task == null) {
                return null;
            }
            if (task.status().terminal()
                    || (task.cancelRequestedAt() != null && task.commitPayload() != null)) {
                return new RunDecision(null, task);
            }
            if (task.direct() && (task.status() == Status.COMMITTING || task.cancelRequestedAt() != null)) {
                return new RunDecision(null, task);
            }
            Lease lease = events.acquire(appId, id);
            if (lease == null) {
                return null;
            }
            if (task.status() == Status.COMMITTING) {
                return new RunDecision(null, finishCommit(session, task, lease));
            }
            if (task.cancelRequestedAt() != null) {
                return new RunDecision(null, task);
            }
            if (task.started()) {
                var process = replayProcess(task, session);
                if (!events.renew(lease)) {
                    return null;
                }
                Candidate failed = failure(id, "", process.buildResult(), process.finish("failed"),
                        "GENERATION_INTERRUPTED", "生成任务中断，请重新提交");
                persistCandidate(session, task, failed);
                return new RunDecision(null, finishOrDefer(session, id, lease));
            }
            Instant startedAt = Instant.now();
            Snapshot memory = task.memoryMode() == Mode.LEGACY ? null : session.readMemory(task);
            if (task.memoryMode() != Mode.LEGACY && memory == null) {
                var process = new ProcessSnapshot(startedAt);
                var failed = failure(id, "", null, process.finish("failed"),
                        "MEMORY_ACCESS_DENIED", "应用或账号已不可用");
                persistCandidate(session, task, failed);
                return new RunDecision(null, finishOrDefer(session, id, lease));
            }
            if (task.direct()) {
                session.startDirectWriter(id, lease.token());
            } else {
                session.start(id);
            }
            return new RunDecision(new Attempt(task, lease, startedAt, memory), null);
        };
        RunDecision decision = initial.direct() ? store.admissionAndDelivery(appId, false, decide)
                : store.withDelivery(appId, decide);
        if (decision == null) {
            return;
        }
        if (decision.settlement() != null) {
            recoverSettlement(decision.settlement(), stopped);
        } else {
            generate(decision.attempt());
        }
    }

    private void recoverSettlement(GenerationTask task, boolean stopped) {
        if (task.direct()) {
            settleDirect(task, stopped);
            return;
        }
        if (task.status() == Status.RUNNING) {
            // 取消通知与停止确认不持有交付锁，Python 的执行回查需要同一把锁。
            stopped = stopped || stopPythonRun(task.id());
            UUID taskId = task.id();
            task = store.lockDelivery(task.appId(), session -> finishCancel(session, session.byId(taskId), null));
        }
        publishTerminal(task, stopped);
    }

    private void settleDirect(GenerationTask task, boolean stopped) {
        var finished = store.withTaskWorkspace(task.id(), false, session -> {
            GenerationTask latest = session.byId(task.id());
            if (latest.status().terminal()) {
                return latest;
            }
            if (latest.status() == Status.COMMITTING) {
                return finishCommit(session, latest, null);
            }
            if (latest.cancelRequestedAt() != null) {
                return finishCancel(session, latest, null);
            }
            return null;
        });
        if (finished != null) {
            publishTerminal(finished, stopped);
        }
    }

    private void generate(Attempt attempt) {
        GenerationTask task = attempt.task();
        Lease lease = attempt.lease();
        var result = new GenerationOutput(attempt);
        var run = new ActiveRun();
        activeRuns.put(task.id(), run);
        var watcher = workers.submit(() -> watchCancellation(task.id(), run));
        try (run; var heartbeat = new Heartbeat(lease)) {
            try {
                boolean prepared = prepareWorkspace(task);
                if (prepared && !store.cancelRequested(task.id()) && events.renew(lease)) {
                    if (task.direct()) {
                        result.before = chatBaseline(task);
                    }
                    agent.generate(new GenerationRequest(Long.toString(task.appId()), Long.toString(task.userId()),
                            task.id().toString(), task.codeGenType(), task.message(), task.imageAttachments(),
                            lease.token(), attempt.memory(), task.workspaceMode()), run, result::accept);
                }
            } catch (UncheckedIOException error) {
                log.warn("准备临时目录失败，taskId={}", task.id(), error.getCause());
                result.candidate = failure(task.id(), "", null, result.process.finish("failed"),
                        "WORKSPACE_FAILED", "准备生成工作区失败");
            } catch (AgentException error) {
                log.debug("Python 生成流提前结束，taskId={}，{}", task.id(), error.getMessage());
                result.candidate = failure(task.id(), result.content.toString(), result.process.buildResult(),
                        result.process.finish("failed"), "GENERATION_FAILED", "生成任务提前中断");
            } catch (ProcessRecord.Invalid error) {
                log.warn("Python 执行过程不符合记录契约，taskId={}，{}", task.id(), error.getMessage());
                result.candidate = failure(task.id(), result.content.toString(), result.process.buildResult(),
                        result.process.finish("failed"), "INVALID_PROCESS_RECORD", "生成过程记录无效");
            } catch (LostLease error) {
                return;
            }
            if (heartbeat.lost()) {
                return;
            }
        } finally {
            activeRuns.remove(task.id(), run);
            watcher.cancel(true);
        }
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        java.util.function.Function<GenerationTaskStore.Session, GenerationTask> settle = session ->
                settleGeneration(session, session.byId(task.id()), lease, result);
        GenerationTask finished = task.direct() ? store.admissionAndDelivery(task.appId(), true, settle)
                : store.lockDelivery(task.appId(), settle);
        if (finished != null) {
            if (task.direct()) {
                settleDirect(finished, false);
            } else {
                publishTerminal(finished, result.cancelled != null);
            }
        }
    }

    private ChatBaseline chatBaseline(GenerationTask task) {
        try {
            Path root = task.paths().current();
            return new ChatBaseline(
                    WorkspaceFiles.digest(workspaceFiles.entries(root, true, WorkspaceValidation.vue(task.codeGenType()))),
                    WorkspaceGit.chatState(root));
        } catch (IOException error) {
            log.debug("无法确认纯聊天工作区状态，taskId={}", task.id(), error);
            return null;
        }
    }

    private boolean prepareWorkspace(GenerationTask task) {
        return store.withTaskWorkspace(task.id(), true, session -> {
            GenerationTask latest = session.byId(task.id());
            if (latest.status() != Status.RUNNING || latest.cancelRequestedAt() != null) {
                return false;
            }
            try {
                if (latest.direct()) {
                    workspace.prepareDirect(latest);
                } else {
                    workspace.prepare(latest);
                }
                return true;
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        });
    }

    private void watchCancellation(UUID taskId, ActiveRun run) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(CANCEL_WATCH_INTERVAL);
                try {
                    if (store.cancelRequested(taskId)) {
                        run.close();
                        return;
                    }
                } catch (RuntimeException error) {
                    log.debug("回查取消状态失败，taskId={}", taskId, error);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private GenerationTask settleGeneration(GenerationTaskStore.Session session, GenerationTask task, Lease lease,
                                            GenerationOutput output) {
        if (task.status() != Status.RUNNING) {
            return null;
        }
        if (task.cancelRequestedAt() != null) {
            return task.direct() ? prepareCancellation(session, task, output) : finishCancel(session, task, output);
        }
        if (output.cancelled != null && events.renew(lease)) {
            session.requestCancel(task.id());
            var latest = session.byId(task.id());
            return task.direct() ? prepareCancellation(session, latest, output) : finishCancel(session, latest, output);
        }
        Candidate candidate = output.candidate;
        if (candidate == null || !events.renew(lease)) {
            return null;
        }
        Boolean hadCurrent = null;
        boolean chatOnly = false;
        List<ImageAssetReservation> manifest = List.of();
        if (candidate.success()) {
            try {
                chatOnly = output.chatOnly && task.imageAssetReservations().isEmpty() && (task.direct()
                        ? output.before != null && output.before.equals(chatBaseline(task)) : workspace.unchanged(task));
                if (!chatOnly && task.direct()) {
                    var git = WorkspaceGit.inspect(task.paths().current(), false);
                    var artifacts = WorkspaceValidation.verifiedFiles(workspaceFiles, task.paths().current(),
                            task.codeGenType(), git, task, false);
                    manifest = WorkspaceValidation.manifest(session, task, artifacts);
                } else if (!chatOnly) {
                    if (CodeGenTypeEnum.VUE_PROJECT.getValue().equals(task.codeGenType())
                            && (candidate.result().buildResult() == null
                                || !candidate.result().buildResult().path("success").asBoolean())) {
                        throw new IOException("Vue 任务缺少成功的构建结果");
                    }
                    hadCurrent = workspace.verifyCandidate(task);
                    manifest = publishManifest(task);
                }
            } catch (WorkspaceConflict error) {
                candidate = reject(candidate.result(), error.reasonCode(), error.getMessage());
            } catch (IOException | UncheckedIOException error) {
                log.warn("生成产物验收失败，taskId={}", task.id(), error);
                candidate = reject(candidate.result(), "INVALID_ARTIFACT", "生成结果未通过工作区验收");
            }
        }
        if (events.renew(lease)) {
            var changes = candidate.success() ? output.memoryChanges(task.memoryStages()) : List.<Change>of();
            session.prepareCommit(task.id(), encode(candidate.result()), candidate.code(), candidate.message(),
                    hadCurrent, manifest, chatOnly, changes);
            return finishOrDefer(session, task.id(), lease);
        }
        return null;
    }

    private ProcessSnapshot replayProcess(GenerationTask task, GenerationTaskStore.Session session) {
        Instant startedAt = task.started() ? session.startedAt(task.id()) : task.cancelRequestedAt();
        var process = new ProcessSnapshot(startedAt);
        if (!events.restoreSnapshot(task.id(), process)) {
            events.replayStatuses(task.id(), process::accept);
        }
        return process;
    }

    private GenerationTask finishCancel(GenerationTaskStore.Session session, GenerationTask task, GenerationOutput output) {
        if (task.status() == Status.CANCELLED) {
            return task;
        }
        task = prepareCancellation(session, task, output);
        commitHistory(task, recoverCandidate(session, task));
        session.finishCancel(task.id());
        return session.byId(task.id());
    }

    private GenerationTask prepareCancellation(GenerationTaskStore.Session session, GenerationTask task,
                                                GenerationOutput output) {
        if (task.commitPayload() == null) {
            var outcomes = session.discardedMemory(task);
            CommitResult result = withMemoryOutcome(task, cancellationResult(session, task, output), outcomes);
            session.prepareCancel(task.id(), encode(result), outcomes);
            task = session.byId(task.id());
        }
        return task;
    }

    private CommitResult cancellationResult(GenerationTaskStore.Session session, GenerationTask task,
                                            GenerationOutput output) {
        CommitResult python = output == null ? null : output.cancelled;
        if (python != null) {
            return python;
        }
        ProcessSnapshot process = output == null ? replayProcess(task, session) : output.process;
        JsonNode build = output != null && output.candidate != null ? output.candidate.result().buildResult() : null;
        return new CommitResult(task.id().toString(), "cancelled", CANCELLED_MESSAGE,
                build == null ? process.buildResult() : build, process.finish("cancelled"));
    }

    private CommitResult withMemoryOutcome(GenerationTask task, CommitResult result, Map<Region, Outcome> outcomes) {
        if (outcomes.isEmpty()) {
            return result;
        }
        ObjectNode record = result.processRecord() instanceof ObjectNode process
                ? process.deepCopy() : new ProcessSnapshot(Instant.now()).finish(result.status());
        JsonNode originalItems = record.path("items");
        var items = record.putArray("items");
        var stages = task.memoryStages();
        for (var item : originalItems) {
            if (!"agentMemory".equals(item.path("toolName").asText())) {
                items.add(item);
            }
        }
        for (int i = 0; i < stages.size(); i++) {
            Stage stage = stages.get(i);
            Outcome outcome = outcomes.get(stage.region());
            items.add(memoryStep(stage, memoryOutcomeText(outcome)).put("id", memoryItemId(i + 1)).put("kind", "tool")
                    .put("status", outcome == Outcome.SAVED ? "completed" : "failed"));
        }

        String summary = outcomes.entrySet().stream().map(entry -> {
            String operations = stages.stream().filter(stage -> stage.region() == entry.getKey())
                    .map(stage -> stage.operation().label()).distinct().collect(Collectors.joining("、"));
            return entry.getKey().label() + "（" + operations + "）" + memoryOutcomeText(entry.getValue()) + "。";
        }).collect(Collectors.joining("\n"));
        String content = result.content().isBlank() ? summary : result.content() + "\n\n" + summary;
        return bounded(new CommitResult(result.taskId(), result.status(), content, result.buildResult(), record));
    }

    private ObjectNode memoryStep(Stage stage, String message) {
        return mapper.createObjectNode().put("toolName", "agentMemory").put("hasDetail", false)
                .put("target", stage.region().wireValue())
                .put("label", stage.region().label()).put("summary", stage.operation().label() + " · " + message);
    }

    private static String memoryItemId(int sequence) {
        return "agent-memory-" + sequence;
    }

    private static String memoryOutcomeText(Outcome outcome) {
        return switch (outcome) {
            case SAVED -> "已保存";
            case CONFLICT -> "有版本冲突，已保留较新的记忆";
            case DISCARDED -> "已丢弃";
        };
    }

    private void publishTerminal(GenerationTask task, boolean stopped) {
        store.withTerminalDispatch(task.id(), session -> {
            if (task.direct()) {
                finishDirectDispatch(session, session.byId(task.id()), stopped);
            } else {
                dispatchTerminal(session, task);
                if (task.status() != Status.CANCELLED || stopped || stopPythonRun(task.id())) {
                    clean(task);
                }
            }
        });
    }

    private void finishDirectDispatch(GenerationTaskStore.Session session, GenerationTask task, boolean stopped) {
        // 即使 Redis 暂不可用，也要尝试独立确认旧写入方已退出。
        try {
            dispatchTerminal(session, task);
        } finally {
            if (!task.writerPending() || stopped || stopPythonRun(task.id())) {
                session.finishDirectWriter(task);
            }
        }
    }

    private void dispatchTerminal(GenerationTaskStore.Session session, GenerationTask task) {
        // 交付锁释放后才发出终态，收到 done 的页面此时可以读取新预览。
        if (session.terminalDelivered(task.id())) {
            return;
        }
        events.release(task.appId(), task.id());
        CommitResult result = decode(task.commitPayload());
        var payload = mapper.createObjectNode().put("taskId", task.id().toString())
                .put("eventId", task.id().toString()).put("status", result.status());
        payload.set("processRecord", ProcessRecord.lightCopy(result.processRecord()));
        payload.set("buildResult", result.buildResult());
        if (task.memoryMode() != Mode.LEGACY) {
            payload.put("content", result.content());
        }
        if (task.status() == Status.FAILED) {
            payload.put("code", task.failureCode()).put("message", task.failureMessage());
        }
        events.appendPersistedTerminal(task, payload);
        session.terminalDeliveredNow(task.id());
    }

    private void persistCandidate(GenerationTaskStore.Session session, GenerationTask task, Candidate candidate) {
        session.prepareCommit(task.id(), encode(candidate.result()), candidate.code(), candidate.message(), null,
                List.of(), false, List.of());
    }

    private List<ImageAssetReservation> publishManifest(GenerationTask task) throws IOException {
        var reservations = task.imageAssetReservations().stream()
                .filter(reservation -> task.id().equals(reservation.taskId())).toList();
        if (reservations.isEmpty()) {
            return List.of();
        }
        var root = WorkspaceStagingManager.deploymentSource(task.paths().staging(), task.codeGenType());
        var urls = reservations.stream().map(ImageAssetReservation::publicUrl).collect(Collectors.toSet());
        var referenced = PublishedImageManifest.referencedUrls(root, urls);
        return reservations.stream().filter(reservation -> referenced.contains(reservation.publicUrl())).toList();
    }

    private GenerationTask finishCommit(GenerationTaskStore.Session session, GenerationTask task, Lease lease) {
        CommitResult result = task.resultCommitted() ? decode(task.commitPayload()) : recoverCandidate(session, task);
        boolean success = result.status().equals("success");
        if (lease != null) {
            events.append(lease, "status", Map.of("taskId", task.id().toString(), "phase", "committing",
                    "message", "正在提交生成结果"), false);
        }
        try {
            if (success && !task.direct() && !task.chatOnly() && !workspace.exchange(task, session)) {
                Candidate failed = reject(result, "WORKSPACE_DELIVERY_FAILED", "生成目录切换失败");
                session.restore(task.id(), encode(failed.result()), failed.code(), failed.message());
                task = session.byId(task.id());
                result = decode(task.commitPayload());
                success = false;
            }
            if (!task.direct() && task.phase() == GenerationTask.Phase.RESTORING) {
                workspace.restore(task);
            }
        } catch (IOException error) {
            throw new IllegalStateException("交付目录状态等待恢复，taskId=" + task.id(), error);
        }
        if (success && !task.chatOnly()) {
            publishImages(session, task);
        }
        if (task.memoryMode() != Mode.LEGACY && !task.memorySettled()) {
            GenerationTask pending = task;
            CommitResult provisional = result;
            session.settleMemory(task, success, outcomes -> encode(withMemoryOutcome(pending, provisional, outcomes)));
            task = session.byId(task.id());
            result = decode(task.commitPayload());
        }
        if (!task.resultCommitted()) {
            commitHistory(task, result);
            session.recordCommit(task.id());
        }
        session.finish(task.id(), success ? Status.SUCCEEDED : Status.FAILED);
        return session.byId(task.id());
    }

    private GenerationTask finishOrDefer(GenerationTaskStore.Session session, UUID id, Lease lease) {
        var task = session.byId(id);
        return task.direct() ? task : finishCommit(session, task, lease);
    }

    private void publishImages(GenerationTaskStore.Session session, GenerationTask task) {
        for (var asset : task.assetPublishManifest()) {
            var image = session.boundImage(task, asset.imageId());
            if (!task.id().equals(asset.taskId()) || !asset.objectKey().equals(image.publicObjectKey())
                    || !asset.publicUrl().equals(image.publicUrl())) {
                throw new IllegalStateException("交付素材与本任务的预留记录不匹配");
            }
            if (image.publishedAt() == null) {
                // 异常保留 COMMITTING。重试沿用同一目标键，已标记成功的素材会跳过。
                cos.copyToPublic(image.objectKey(), asset.objectKey());
                session.imagePublished(asset.imageId());
            }
        }
    }

    private void commitHistory(GenerationTask task, CommitResult result) {
        try {
            agent.commitResult(task.appId(), result);
        } catch (AgentException error) {
            if (!error.missingGenerationUser() || !(result.status().equals("failed") || result.status().equals("cancelled"))) {
                throw error;
            }
            if (agent.registerFailedGeneration(task.appId(), task.id().toString(), Long.toString(task.userId()),
                    task.message(), task.imageAttachments())) {
                agent.commitResult(task.appId(), result);
            }
        }
    }

    private void clean(GenerationTask task) {
        store.withTaskWorkspace(task.id(), false, session -> {
            try {
                workspace.clean(task);
                session.cleaned(task.id());
                return true;
            } catch (IOException error) {
                throw new IllegalStateException("清理任务目录失败，taskId=" + task.id(), error);
            }
        });
    }

    private static App requireOwner(App app, long userId) {
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在或正在删除");
        ThrowUtils.throwIf(!app.getUserId().equals(userId), ErrorCode.NO_AUTH_ERROR, "无权为该应用生成代码");
        return app;
    }

    private static Submission submission(GenerationTask task, boolean reused, boolean conflict, String message) {
        return new Submission(task.id(), Long.toString(task.appId()), task.status().apiValue(), reused, conflict, message, null);
    }

    private static Candidate failure(UUID id, String content, JsonNode buildResult, JsonNode processRecord,
                                     String code, String message) {
        return failure(new CommitResult(id.toString(), "failed", content, buildResult, processRecord), code, message);
    }

    private static Candidate failure(CommitResult result, String code, String message) {
        // 失败终态的原因随模型正文写入历史，刷新后仍可查看。
        String content = result.content();
        String historyContent = content.isBlank() ? message : message + "\n\n" + content;
        return new Candidate(new CommitResult(result.taskId(), "failed", historyContent, result.buildResult(),
                result.processRecord()), code, message);
    }

    private static Candidate reject(CommitResult result, String code, String message) {
        JsonNode process = result.processRecord();
        // 已持久化的过程具有交付权威，只更新交付失败带来的终态。
        if (process instanceof ObjectNode authoritative) {
            process = finishProcess(authoritative.deepCopy(), "failed",
                    Instant.parse(authoritative.path("startedAt").asText()));
        }
        return failure(new CommitResult(result.taskId(), "failed", result.content(), result.buildResult(), process),
                code, message);
    }

    private static ObjectNode finishProcess(ObjectNode process, String outcome, Instant startedAt) {
        Instant finishedAt = Instant.now();
        if (process.hasNonNull("finishedAt")) {
            Instant previous = Instant.parse(process.path("finishedAt").asText());
            if (finishedAt.isBefore(previous)) {
                finishedAt = previous;
            }
        }
        return process.put("outcome", outcome).put("finishedAt", finishedAt.toString())
                .put("durationMs", Math.max(0, Duration.between(startedAt, finishedAt).toMillis()));
    }

    private static CommitResult bounded(CommitResult result) {
        return new CommitResult(result.taskId(), result.status(), result.content(), result.buildResult(),
                ProcessRecord.bound(result.processRecord(), result.status()));
    }

    private CommitResult recoverCandidate(GenerationTaskStore.Session session, GenerationTask task) {
        CommitResult stored = decode(task.commitPayload());
        CommitResult result = bounded(stored);
        if (!result.equals(stored)) {
            session.updateRecoveredPayload(task.id(), encode(result));
        }
        return result;
    }

    private String encode(CommitResult result) {
        try {
            return mapper.writeValueAsString(bounded(result));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法保存生成结果", error);
        }
    }

    private CommitResult decode(String result) {
        try {
            return mapper.readValue(result, CommitResult.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法读取已保存的生成结果", error);
        }
    }

    @PreDestroy
    void shutdown() {
        if (cancellationListener != null) {
            try {
                cancellationListener.destroy();
            } catch (Exception error) {
                log.warn("关闭取消通知订阅失败", error);
            }
        }
        activeRuns.values().forEach(ActiveRun::close);
        clock.shutdownNow();
        workers.shutdownNow();
    }

    public record SubmitRequest(Long appId, String message, String clientRequestId, List<Long> imageIds) {
    }

    public record SignedImage(String id, String inputImageUrl) {
    }

    public record Submission(UUID taskId, String appId, String status, boolean reused, boolean conflict, String message,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String code) {
    }

    public record Summary(UUID taskId, String appId, String status, boolean resultCommitted, boolean streamAvailable) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Cancellation(UUID taskId, String status, String code, String message) {
    }

    private record RunDecision(Attempt attempt, GenerationTask settlement) {
    }

    private record Attempt(GenerationTask task, Lease lease, Instant startedAt, Snapshot memory) {
    }

    private record ChatBaseline(String sourceDigest, String gitState) {
    }

    private record Candidate(CommitResult result, String code, String message) {
        boolean success() {
            return result.status().equals("success");
        }
    }

    private final class GenerationOutput {
        private final UUID id;
        private final Lease lease;
        private final ProcessSnapshot process;
        private final Snapshot memory;
        private final boolean direct;
        private final StringBuilder content = new StringBuilder();
        private Candidate candidate;
        private CommitResult cancelled;

        private boolean chatOnly;
        private ChatBaseline before;
        private JsonNode memoryChanges;

        GenerationOutput(Attempt attempt) {
            this.id = attempt.task().id();
            this.lease = attempt.lease();
            this.process = new ProcessSnapshot(attempt.startedAt());
            this.memory = attempt.memory();
            this.direct = attempt.task().direct();
        }

        void accept(PythonAgentClient.GenerationEvent event) {
            var data = event.data();
            switch (event.type()) {
                case "delta" -> {
                    String chunk = data.path("text").asText();
                    emit("message", Map.of("taskId", id.toString(), "d", chunk));
                    content.append(chunk);
                }
                case "process_reply" -> status("process_reply", data, "itemId", "text", "hasDetail");
                case "tool_start", "tool_result" -> {
                    boolean error = data.path("isError").asBoolean();
                    String phase = event.type().equals("tool_start") ? "tool_running"
                            : error ? "tool_failed" : "tool_completed";
                    status(phase, data, "itemId", "toolName", "toolCallId", "label", "target", "summary",
                            "isError", "message", "hasDetail", "detail");
                }
                case "build_status" -> {
                    int attempt = data.path("attempt").asInt(1);
                    String phase = attempt <= 1 ? "building" : "repairing";
                    status(phase, data, "itemId", "attempt", "label", "status", "summary", "message", "buildResult",
                            "hasDetail", "detail");
                }
                case "memory-staged" -> stageMemory(data);
                case "cancelled" -> {
                    JsonNode authoritative = data.get("processRecord");
                    if (authoritative == null || authoritative.isNull()) {
                        authoritative = process.finish("cancelled");
                    } else if (authoritative instanceof ObjectNode record) {
                        authoritative = stoppedProcess(record);
                    }
                    JsonNode build = data.has("buildResult") ? data.get("buildResult") : process.buildResult();
                    cancelled = bounded(new CommitResult(id.toString(), "cancelled", CANCELLED_MESSAGE, build,
                            authoritative));
                }
                case "completed", "failed" -> {
                    JsonNode build = data.path("buildResult");
                    build = build.isObject() ? build : null;
                    String full = data.path("content").asText(content.toString());
                    boolean success = event.type().equals("completed");
                    chatOnly = success && (memory != null || direct) && data.path("chatOnly").isBoolean()
                            && data.path("chatOnly").booleanValue();
                    if (success && memory != null && memory.mode() == Mode.ENABLED) {
                        memoryChanges = data.get("memoryChanges");
                    }
                    String outcome = success ? "success" : "failed";
                    JsonNode authoritative = data.get("processRecord");
                    if (authoritative == null || authoritative.isNull()) {
                        authoritative = process.finish(outcome);
                    }
                    authoritative = ProcessRecord.bound(authoritative, outcome);
                    candidate = success
                            ? new Candidate(new CommitResult(id.toString(), outcome, full, build, authoritative), null, null)
                            : failure(id, full, build, authoritative, data.path("code").asText("GENERATION_FAILED"),
                                    data.path("message").asText("生成失败"));
                }
                default -> log.debug("忽略未知 Python 事件，taskId={} type={}", id, event.type());
            }
        }

        private ObjectNode stoppedProcess(ObjectNode authoritative) {
            var record = authoritative.deepCopy();
            for (var step : record.path("items")) {
                if (step instanceof ObjectNode item && ("running".equals(item.path("status").asText())
                        || (!item.has("hasDetail") && "failed".equals(item.path("status").asText())
                            && "执行未完成".equals(item.path("summary").asText())))) {
                    ProcessRecord.stop(item);
                }
            }
            return record;
        }

        private void stageMemory(JsonNode data) {
            if (memory == null || memory.mode() != Mode.ENABLED || !data.isObject()
                    || !(data.size() == 2 || (data.size() == 3 && data.path("hasDetail").isBoolean()
                            && !data.path("hasDetail").booleanValue()))
                    || !data.path("region").isTextual() || !data.path("operation").isTextual()) {
                return;
            }
            Stage stage;
            try {
                var operation = mapper.createObjectNode();
                copyFields(data, operation, "region", "operation");
                stage = mapper.treeToValue(operation, Stage.class);
            } catch (JsonProcessingException error) {
                return;
            }
            if (stage.region() == null || stage.operation() == null) {
                return;
            }
            store.ownDelivery(lease.appId(), session -> {
                var task = session.byId(id);
                if (task.status() != Status.RUNNING || task.cancelRequestedAt() != null) {
                    return;
                }
                if (!events.renew(lease)) {
                    throw new LostLease();
                }
                int sequence = session.appendMemoryStage(id, stage);
                emitStatus(memoryStep(stage, "已暂存，等待结算").put("taskId", id.toString())
                        .put("phase", "tool_running").put("itemId", memoryItemId(sequence)));
            });
        }

        private List<Change> memoryChanges(List<Stage> stages) {
            if (memoryChanges == null || !memoryChanges.isArray() || stages.isEmpty()) {
                return List.of();
            }
            var stagedRegions = EnumSet.noneOf(Region.class);
            stages.forEach(stage -> stagedRegions.add(stage.region()));
            var received = EnumSet.noneOf(Region.class);
            var changes = new EnumMap<Region, Change>(Region.class);
            for (JsonNode value : memoryChanges) {
                var regionId = value.path("region");
                if (!regionId.isTextual()) {
                    continue;
                }
                Region region;
                try {
                    region = mapper.treeToValue(regionId, Region.class);
                } catch (JsonProcessingException error) {
                    continue;
                }
                if (region == null || !stagedRegions.contains(region)) {
                    continue;
                }
                if (!received.add(region)) {
                    changes.remove(region);
                    continue;
                }
                JsonNode version = value.path("version");
                String text = value.path("text").textValue();
                var original = memory.document(region);
                if (version.isIntegralNumber() && original.version().equals(version.bigIntegerValue())
                        && Document.validText(text) && !original.text().equals(text)) {
                    changes.put(region, new Change(region, original.version(), text));
                }
            }
            return List.copyOf(changes.values());
        }

        private void status(String phase, JsonNode data, String... fields) {
            var payload = mapper.createObjectNode().put("taskId", id.toString()).put("phase", phase);
            copyFields(data, payload, fields);
            limitText(payload, "text", ProcessRecord.MAX_REPLY);
            limitText(payload, "summary", ProcessRecord.MAX_SUMMARY);
            if (payload.path("target").isTextual() && !payload.has("hasDetail")) {
                payload.put("target", ProcessRecord.limitUtf8(payload.path("target").textValue(),
                        ProcessRecord.MAX_TARGET_BYTES));
            }
            emitStatus(payload);
        }

        private void emitStatus(ObjectNode payload) {
            var snapshot = process.accept(payload);
            if (snapshot == null && payload.hasNonNull("detail")) {
                throw new ProcessRecord.Invalid("审计事件缺少有效步骤标识");
            }
            if (!events.appendStatus(lease, payload, snapshot)) {
                throw new LostLease();
            }
        }

        private void emit(String type, Object payload) {
            if (!events.append(lease, type, payload, false)) {
                throw new LostLease();
            }
        }
    }

    private static final class LostLease extends RuntimeException {
    }

    private final class Heartbeat implements AutoCloseable {
        private final Lease lease;
        private final Thread worker = Thread.currentThread();
        private final ScheduledFuture<?> future;
        private boolean closed;
        private boolean lost;

        Heartbeat(Lease lease) {
            this.lease = lease;
            long interval = events.renewalInterval().toMillis();
            future = clock.scheduleWithFixedDelay(this::renew, interval, interval, TimeUnit.MILLISECONDS);
        }

        synchronized boolean lost() {
            return lost;
        }

        private synchronized void renew() {
            if (closed || lost) {
                return;
            }
            try {
                if (events.renew(lease)) {
                    return;
                }
            } catch (RuntimeException error) {
                log.warn("任务租约续期失败，taskId={}", lease.taskId(), error);
            }
            lost = true;
            worker.interrupt();
        }

        @Override
        public synchronized void close() {
            closed = true;
            future.cancel(false);
        }
    }
}
