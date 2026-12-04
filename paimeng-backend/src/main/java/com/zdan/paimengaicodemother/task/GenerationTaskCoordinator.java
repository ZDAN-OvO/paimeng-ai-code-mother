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
import com.zdan.paimengaicodemother.source.generation.VersionedBuilds;
import com.zdan.paimengaicodemother.source.generation.VersionedBuilds.MaterialRejected;
import com.zdan.paimengaicodemother.source.generation.VersionedSources;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers;
import com.zdan.paimengaicodemother.task.AgentMemoryRepository.Outcome;
import com.zdan.paimengaicodemother.task.GenerationTask.Status;
import com.zdan.paimengaicodemother.task.TaskEventStreamService.Lease;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class GenerationTaskCoordinator implements VersionedAppHandlers.Generation {
    private static final String CANCELLED_MESSAGE = "已停止生成";
    private static final String PUBLIC_IMAGE_PREFIX = "public-assets/";
    private static final Duration CANCEL_WATCH_INTERVAL = Duration.ofMillis(250);
    private static final int MAX_PROCESS_ITEMS = 200;
    private static final int MAX_REPLY_CODE_POINTS = 2000;
    private static final int MAX_SUMMARY_CODE_POINTS = 500;
    private static final Set<String> PROTECTED_SOURCE_FILES = Set.of("package.json", "package-lock.json", "yarn.lock",
            "pnpm-lock.yaml", "vite.config.js", "vite.config.ts", "vue.config.js", "tsconfig.json",
            "tsconfig.app.json", "tsconfig.node.json", "index.html", "main.js", "main.ts", "app.vue",
            ".gitignore", "readme.md");

    private final GenerationTaskStore store;
    private final TaskEventStreamService events;
    private final WorkspaceStagingManager workspace;
    private final GenerationRateLimitService rateLimit;
    private final PythonAgentClient agent;
    private final ObjectMapper mapper;
    private final WriteBarrier writeBarrier;
    private final CosManager cos;
    private final SourceWorkspaceStore sourceStates;
    private final VersionedSources sources;
    private final VersionedBuilds sourceBuilds;
    private final ObjectProvider<VersionedAppHandlers.Restore> sourceRestore;
    @Value("${paimeng.source.recovery.operator-mode:false}")
    private boolean sourceRecoveryOperatorMode;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService clock = Executors.newScheduledThreadPool(2);
    private final Map<UUID, ActiveRun> activeRuns = new ConcurrentHashMap<>();
    private RedisMessageListenerContainer cancellationListener;
    private final Set<UUID> working = ConcurrentHashMap.newKeySet();
    private final Set<Long> deletingHistory = ConcurrentHashMap.newKeySet();

    public GenerationTaskCoordinator(GenerationTaskStore store, TaskEventStreamService events, WorkspaceStagingManager workspace,
                                     GenerationRateLimitService rateLimit, PythonAgentClient agent, ObjectMapper mapper,
                                     WriteBarrier writeBarrier, CosManager cos) {
        this(store, events, workspace, rateLimit, agent, mapper, writeBarrier, cos, null, null, null, null);
    }

    @Autowired
    public GenerationTaskCoordinator(GenerationTaskStore store, TaskEventStreamService events, WorkspaceStagingManager workspace,
                                     GenerationRateLimitService rateLimit, PythonAgentClient agent, ObjectMapper mapper,
                                     WriteBarrier writeBarrier, CosManager cos, SourceWorkspaceStore sourceStates,
                                     VersionedSources sources, VersionedBuilds sourceBuilds,
                                     ObjectProvider<VersionedAppHandlers.Restore> sourceRestore) {
        this.store = store;
        this.events = events;
        this.workspace = workspace;
        this.rateLimit = rateLimit;
        this.agent = agent;
        this.mapper = mapper;
        this.writeBarrier = writeBarrier;
        this.cos = cos;
        this.sourceStates = sourceStates;
        this.sources = sources;
        this.sourceBuilds = sourceBuilds;
        this.sourceRestore = sourceRestore;
    }

    public Submission submit(Long appId, String message, String requestId, long userId) {
        return submit(appId, message, requestId, userId, List.of());
    }

    public Submission submit(Long appId, String message, String requestId, long userId, List<Long> imageIds) {
        ThrowUtils.throwIf(sourceStates != null, ErrorCode.OPERATION_ERROR, "应用源码未完成登记，暂不能提交生成");
        return writeBarrier.write("generation.submit:" + appId,
                () -> submitAdmitted(appId, message, requestId, userId, imageIds, null, null));
    }

    @Override
    public Submission submit(SourceWorkspaceState state, SubmitRequest request, WriteBarrier.Ticket ticket) {
        return submitAdmitted(request.appId(), request.message(), request.clientRequestId(), state.ownerId(),
                request.imageIds(), state, ticket);
    }

    private Submission submitAdmitted(Long appId, String message, String requestId, long userId, List<Long> imageIds,
                                       SourceWorkspaceState requested, WriteBarrier.Ticket ticket) {
        ThrowUtils.throwIf(appId == null || appId <= 0 || requestId == null || requestId.isBlank()
                || requestId.length() > 200 || requestId.indexOf(0) >= 0,
                ErrorCode.PARAMS_ERROR, "应用、指令或请求标识无效");

        Submission submission = store.admission(appId, session -> {
            App app = requireOwner(session.app(appId), userId);
            if (requested != null) {
                ThrowUtils.throwIf(requested.appId() != appId, ErrorCode.NO_AUTH_ERROR, "源码工作区身份无效");
                sourceStates.requireCurrent(requested);
            }
            GenerationTask existing = session.byRequest(appId, requestId);
            if (existing != null) {
                return submission(existing, true, false, "");
            }
            GenerationTask active = session.active(appId);
            if (active != null) {
                String blocked = active.source() == null ? null : sources.blockedCategory(active.id());
                return submission(active, false, true, blocked == null ? "该应用正在生成"
                        : "上轮草稿等待核对，请联系管理员恢复后再试");
            }
            boolean first = requestId.equals("init:" + appId);
            if (first) {
                if (session.hasTask(appId)) {
                    return new Submission(null, appId.toString(), null, false, true, "该应用已有生成任务", "TASK_EXISTS");
                }
                try {
                    if (agent.hasHistory(appId)) {
                        return new Submission(null, appId.toString(), null, false, true, "该应用已有对话", "HISTORY_EXISTS");
                    }
                } catch (AgentException error) {
                    log.warn("初始化历史复查失败，appId={}", appId, error);
                    throw new BusinessException(ErrorCode.OPERATION_ERROR, "暂时无法核对对话历史，请稍后重试");
                }
            }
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
            ThrowUtils.throwIf(prompt == null || prompt.isBlank() || prompt.indexOf(0) >= 0,
                    ErrorCode.PARAMS_ERROR, "请填写有效指令或上传图片");
            String type = app.getCodeGenType();
            ThrowUtils.throwIf(CodeGenTypeEnum.getEnumByValue(type) == null, ErrorCode.PARAMS_ERROR, "代码生成类型无效");
            UUID id = UUID.randomUUID();
            SourceWorkspaceState source = null;
            if (requested != null) {
                source = requested;
                if (source.status() == SourceWorkspaceState.Status.NEW) {
                    source = sourceStates.initialize(source, ticket);
                } else if (source.status() == SourceWorkspaceState.Status.RECLAIMED) {
                    var restore = sourceRestore.getIfAvailable();
                    ThrowUtils.throwIf(restore == null, ErrorCode.OPERATION_ERROR, "源码恢复服务暂不可用");
                    restore.restore(source, ticket);
                    source = sourceStates.requireLive(appId);
                }
            }
            var task = new GenerationTask(id, appId, userId, requestId, type, prompt,
                    source == null ? workspace.paths(appId, type, id) : null, source);
            if (source != null) {
                return sources.locked(source, locked -> {
                    session.create(task, ids, rateLimit::acquire, agent.memoryMode());
                    return submission(task, false, false, "");
                });
            }
            session.create(task, ids, rateLimit::acquire, agent.memoryMode());
            return submission(task, false, false, "");
        });
        if (submission.taskId() != null && !submission.reused() && !submission.conflict()) {
            enqueue(submission.taskId(), appId);
        }
        return submission;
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
                key = PUBLIC_IMAGE_PREFIX + image.objectKey().substring(image.objectKey().lastIndexOf('/') + 1);
                url = cos.publicUrl(key);
            }
            session.reserveImage(task, new ImageAssetReservation(task.id(), imageId, key, url));
            return url;
        });
    }

    public void authorizeExecution(long appId, UUID taskId, String executionToken) {
        assertCurrentExecution(appId, taskId, executionToken, (session, task) -> null);
    }

    public JsonNode sourceOperation(long appId, UUID taskId, String token, String action, JsonNode body) {
        var generation = body.path("workspaceGeneration");
        ThrowUtils.throwIf(!body.isObject() || !generation.isIntegralNumber() || !generation.canConvertToLong()
                        || generation.longValue() <= 0,
                ErrorCode.PARAMS_ERROR, "缺少源码工作区代次");
        boolean writes = switch (action) {
            case "read", "list", "log", "show", "diff", "operation" -> false;
            default -> true;
        };
        if (!writes) {
            return assertCurrentExecution(appId, taskId, token,
                    (session, task) -> executeSourceOperation(session, task, generation.longValue(), token,
                            action, body, null).result());
        }
        // 先核对原任务的权限，再为已持久登记的在途任务领取收尾票据。
        SourceResponse response = assertCurrentExecution(appId, taskId, token, (session, task) -> {
            try (var ticket = writeBarrier.recover("generation.source:" + taskId + ":" + action)) {
                ThrowUtils.throwIf(ticket == null, ErrorCode.OPERATION_ERROR, "源码写入正在停写维护");
                return executeSourceOperation(session, task, generation.longValue(), token, action, body, ticket);
            }
        });
        if (response.launch() != null) {
            launchSourceBuild(response.launch());
        }
        return response.result();
    }

    private SourceResponse executeSourceOperation(GenerationTaskStore.Session session, GenerationTask task,
                                                  long generation, String token, String action, JsonNode body,
                                                  WriteBarrier.Ticket ticket) {
        var state = task.source();
        ThrowUtils.throwIf(state == null || state.generation() != generation, ErrorCode.NO_AUTH_ERROR, "源码执行代次失效");
        validateSourceFile(task, action, body);
        return sources.locked(state, locked -> {
            GenerationTask current = session.byId(task.id());
            ThrowUtils.throwIf(current == null || current.status() != Status.RUNNING || current.cancelRequestedAt() != null
                            || current.sourceSettled() || !state.equals(current.source())
                            || !events.authorize(task.appId(), task.id(), token),
                    ErrorCode.NO_AUTH_ERROR, "源码执行租约已失效");
            return switch (action) {
                case "build" -> new SourceResponse(sourceBuilds.start(state, task.id(), locked, task.codeGenType(),
                        token, body, ticket));
                case "build-status" -> new SourceResponse(sourceBuilds.status(state, task.id(), locked,
                        task.codeGenType(), token, body, ticket));
                case "build-result" -> new SourceResponse(sourceBuilds.accept(state, task.id(), locked,
                        task.codeGenType(), token, body, (root, history) -> publishVersionedImages(session, current,
                                root, history), ticket), null);
                case "operation" -> new SourceResponse("build".equals(body.path("operation").asText())
                        ? sourceBuilds.operation(task.id(), body) : sources.execute(state, task.id(), locked,
                                action, body, ticket), null);
                case "restore" -> {
                    var restored = sources.execute(state, task.id(), locked, action, body, ticket);
                    var build = mapper.createObjectNode().put("operationId", body.path("operationId").asText())
                            .put("commitId", restored.path("commitId").asText());
                    yield new SourceResponse(sourceBuilds.start(state, task.id(), locked, task.codeGenType(),
                            token, build, ticket));
                }
                default -> new SourceResponse(sources.execute(state, task.id(), locked, action, body, ticket), null);
            };
        });
    }

    private static void validateSourceFile(GenerationTask task, String action, JsonNode body) {
        if (!List.of("read", "write", "modify", "delete", "restore-file", "show").contains(action)) {
            return;
        }
        String path = body.path("path").asText();
        boolean html = CodeGenTypeEnum.HTML.getValue().equals(task.codeGenType());
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(java.util.Locale.ROOT);
        ThrowUtils.throwIf(html && !"index.html".equals(path)
                        || action.equals("delete") && PROTECTED_SOURCE_FILES.contains(name),
                ErrorCode.PARAMS_ERROR, "生成模式不允许操作此文件");
    }

    public JsonNode sourceRepairStatus(long appId, UUID taskId) {
        return store.lockDelivery(appId, session -> {
            var task = requireRepairTask(appId, taskId, session);
            return sources.locked(task.source(), locked -> sources.repairStatus(task.id()));
        });
    }

    public JsonNode repairSource(long appId, UUID taskId, JsonNode body) {
        JsonNode repaired = store.lockDelivery(appId, session -> {
            var task = requireRepairTask(appId, taskId, session);
            try (var ticket = writeBarrier.recover("generation.source-repair:" + taskId)) {
                ThrowUtils.throwIf(ticket == null, ErrorCode.OPERATION_ERROR, "源码修复正在停写维护");
                return sources.locked(task.source(), locked -> sources.repair(taskId, locked, body, ticket, () -> {
                    if (task.status() == Status.RUNNING && task.cancelRequestedAt() == null) {
                        Candidate failed = failure(taskId, "", null,
                                new ProcessSnapshot(Instant.now()).finish("failed"),
                                "SOURCE_SECURITY_REPAIR", "源码已进入授权修复流程");
                        persistCandidate(session, task, failed);
                    }
                }));
            }
        });
        stopLocalRun(taskId);
        enqueue(taskId, appId);
        return repaired;
    }

    private static GenerationTask requireRepairTask(long appId, UUID taskId, GenerationTaskStore.Session session) {
        var task = session.byId(taskId);
        ThrowUtils.throwIf(task == null || task.appId() != appId || task.source() == null || task.status().terminal()
                        || task.sourceSettled(), ErrorCode.NO_AUTH_ERROR, "应用没有待修复的源码任务");
        return task;
    }

    private void launchSourceBuild(PythonAgentClient.SourceBuildRequest launch) {
        // 此时交付锁已释放，Python 转入独立的构建登记。
        try (var ticket = writeBarrier.recover("generation.source-build-launch:" + launch.buildId())) {
            ThrowUtils.throwIf(ticket == null, ErrorCode.OPERATION_ERROR, "源码构建正在停写维护");
            authorizeExecution(Long.parseLong(launch.appId()), launch.taskId(), launch.executionToken());
            agent.launchSourceBuild(launch);
        }
    }

    private <T> T assertCurrentExecution(long appId, UUID taskId, String token,
                                         BiFunction<GenerationTaskStore.Session, GenerationTask, T> action) {
        ThrowUtils.throwIf(appId <= 0 || token == null || token.isBlank(), ErrorCode.NO_AUTH_ERROR, "执行租约无效");
        return store.lockDelivery(appId, session -> {
            GenerationTask task = session.byId(taskId);
            var app = session.app(appId);
            ThrowUtils.throwIf(task == null || task.appId() != appId || task.status() != Status.RUNNING
                            || app == null || app.getUserId() != task.userId() || task.cancelRequestedAt() != null
                            || !events.authorize(appId, taskId, token),
                    ErrorCode.NO_AUTH_ERROR, "执行租约无效");
            if (task.source() != null) {
                ThrowUtils.throwIf(task.sourceSettled(), ErrorCode.NO_AUTH_ERROR, "源码执行已结算");
                sourceStates.requireActive(task.source());
            }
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
        String sourceBlock = task.source() == null ? null : sources.blockedCategory(task.id());
        JsonNode history = task.source() == null ? null : sourceBuilds.latestHistoryPreview(task.id());
        return new Summary(task.id(), appId.toString(), task.status().apiValue(), task.resultCommitted(),
                events.available(task.id()), sourceBlock, history);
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
        if (task.status() == Status.RUNNING && task.source() != null && !task.sourceSettled()) {
            return sources.locked(task.source(), locked -> requestCancelCurrent(session, session.byId(taskId)));
        }
        return requestCancelCurrent(session, task);
    }

    private Cancellation requestCancelCurrent(GenerationTaskStore.Session session, GenerationTask task) {
        UUID taskId = task.id();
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
        if (sourceRecoveryOperatorMode) {
            return;
        }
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
                runRegistered(id, appId, stopped, ticket);
            }
        }
    }

    private void runRegistered(UUID id, long appId, boolean stopped, WriteBarrier.Ticket ticket) {
        RunDecision decision = store.withDelivery(appId, session -> {
            GenerationTask task = session.byId(id);
            if (task == null) {
                return null;
            }
            if (task.status().terminal()
                    || (task.cancelRequestedAt() != null && task.commitPayload() != null)) {
                return new RunDecision(null, task);
            }
            Lease lease = task.source() == null || task.sourceSettled() ? events.acquire(appId, id)
                    : sources.locked(task.source(), locked -> events.acquire(appId, id));
            if (lease == null) {
                return null;
            }
            if (task.status() == Status.COMMITTING) {
                return new RunDecision(null, finishCommit(session, task, lease, ticket));
            }
            if (task.cancelRequestedAt() != null) {
                return new RunDecision(null, task);
            }
            if (task.started()) {
                var process = replayProcess(task, session);
                if (!events.renew(lease)) {
                    return null;
                }
                Candidate failed = failure(id, "", process.buildResult, process.finish("failed"),
                        "GENERATION_INTERRUPTED", "生成任务中断，请重新提交");
                persistCandidate(session, task, failed);
                return new RunDecision(null, finishCommit(session, session.byId(id), lease, ticket));
            }
            Instant startedAt = Instant.now();
            Snapshot memory = task.memoryMode() == Mode.LEGACY ? null : session.readMemory(task);
            if (task.memoryMode() != Mode.LEGACY && memory == null) {
                var process = new ProcessSnapshot(startedAt);
                var failed = failure(id, "", null, process.finish("failed"),
                        "MEMORY_ACCESS_DENIED", "应用或账号已不可用");
                persistCandidate(session, task, failed);
                return new RunDecision(null, finishCommit(session, session.byId(id), lease, ticket));
            }
            session.start(id);
            return new RunDecision(new Attempt(task, lease, startedAt, memory), null);
        });
        if (decision == null) {
            return;
        }
        if (decision.settlement() != null) {
            recoverSettlement(decision.settlement(), stopped, ticket);
        } else {
            generate(decision.attempt(), ticket);
        }
    }

    private void recoverSettlement(GenerationTask task, boolean stopped, WriteBarrier.Ticket ticket) {
        if (task.status() == Status.RUNNING) {
            // 取消通知与停止确认不持有交付锁，Python 的执行回查需要同一把锁。
            stopped = stopped || stopPythonRun(task.id());
            UUID taskId = task.id();
            task = store.lockDelivery(task.appId(), session -> finishCancel(session, session.byId(taskId), null, ticket));
        }
        publishTerminal(task, stopped);
    }

    private void generate(Attempt attempt, WriteBarrier.Ticket ticket) {
        GenerationTask task = attempt.task();
        Lease lease = attempt.lease();
        var result = new GenerationOutput(attempt);
        var run = new ActiveRun();
        activeRuns.put(task.id(), run);
        var watcher = workers.submit(() -> watchCancellation(task.id(), run));
        try (run; var heartbeat = new Heartbeat(lease)) {
            try {
                boolean prepared = task.source() != null || prepareWorkspace(task);
                if (prepared && !store.cancelRequested(task.id()) && events.renew(lease)) {
                    JsonNode context = task.source() == null ? null : versionedContext(task);
                    agent.generate(new GenerationRequest(Long.toString(task.appId()), Long.toString(task.userId()),
                            task.id().toString(), task.codeGenType(), task.message(), task.imageAttachments(),
                            lease.token(), attempt.memory(), task.source() == null ? null : task.source().generation(),
                            context), run, result::accept);
                }
            } catch (UncheckedIOException error) {
                log.warn("准备临时目录失败，taskId={}", task.id(), error.getCause());
                result.candidate = failure(task.id(), "", null, result.process.finish("failed"),
                        "WORKSPACE_FAILED", "准备生成工作区失败");
            } catch (AgentException error) {
                log.debug("Python 生成流提前结束，taskId={}，{}", task.id(), error.getMessage());
                result.candidate = failure(task.id(), result.content.toString(), result.process.buildResult,
                        result.process.finish("failed"), "GENERATION_FAILED", "生成任务提前中断");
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
        GenerationTask finished = store.lockDelivery(task.appId(), session ->
                settleGeneration(session, session.byId(task.id()), lease, result, ticket));
        if (finished != null) {
            publishTerminal(finished, result.cancelled != null);
        }
    }

    private JsonNode versionedContext(GenerationTask task) {
        var context = sources.locked(task.source(), locked -> sources.context(task.source(), locked, sourceBuilds));
        return sources.addDeliveryContext(task.source(), context);
    }

    private boolean prepareWorkspace(GenerationTask task) {
        return store.withTaskWorkspace(task.id(), true, session -> {
            GenerationTask latest = session.byId(task.id());
            if (latest.status() != Status.RUNNING || latest.cancelRequestedAt() != null) {
                return false;
            }
            try {
                workspace.prepare(latest);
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
                                            GenerationOutput output, WriteBarrier.Ticket ticket) {
        if (task.status() != Status.RUNNING) {
            return null;
        }
        if (task.cancelRequestedAt() != null) {
            return finishCancel(session, task, output, ticket);
        }
        if (output.cancelled != null && events.renew(lease)) {
            requestCancel(session, task.id());
            return finishCancel(session, session.byId(task.id()), output, ticket);
        }
        Candidate candidate = output.candidate;
        if (candidate == null || !events.renew(lease)) {
            return null;
        }
        if (task.source() != null) {
            var changes = candidate.success() ? output.memoryChanges(task.memoryStages()) : List.<Change>of();
            boolean chatOnly = candidate.success() && output.chatOnly && !sources.taskChanged(task.id());
            session.prepareCommit(task.id(), encode(candidate.result()), candidate.code(), candidate.message(),
                    null, List.of(), chatOnly, changes);
            return finishCommit(session, session.byId(task.id()), lease, ticket);
        }
        Boolean hadCurrent = null;
        boolean chatOnly = false;
        List<ImageAssetReservation> manifest = List.of();
        if (candidate.success()) {
            try {
                chatOnly = output.chatOnly && task.imageAssetReservations().isEmpty() && workspace.unchanged(task);
                if (!chatOnly) {
                    if (CodeGenTypeEnum.VUE_PROJECT.getValue().equals(task.codeGenType())
                            && (candidate.result().buildResult() == null
                                || !candidate.result().buildResult().path("success").asBoolean())) {
                        throw new IOException("Vue 任务缺少成功的构建结果");
                    }
                    hadCurrent = workspace.verifyCandidate(task);
                    manifest = publishManifest(task);
                }
            } catch (IOException error) {
                log.warn("生成产物验收失败，taskId={}", task.id(), error);
                candidate = reject(candidate.result(), "INVALID_ARTIFACT", "生成结果未通过工作区验收");
            }
        }
        if (events.renew(lease)) {
            var changes = candidate.success() ? output.memoryChanges(task.memoryStages()) : List.<Change>of();
            session.prepareCommit(task.id(), encode(candidate.result()), candidate.code(), candidate.message(),
                    hadCurrent, manifest, chatOnly, changes);
            return finishCommit(session, session.byId(task.id()), lease, ticket);
        }
        return null;
    }

    private ProcessSnapshot replayProcess(GenerationTask task, GenerationTaskStore.Session session) {
        Instant startedAt = task.started() ? session.startedAt(task.id()) : task.cancelRequestedAt();
        var process = new ProcessSnapshot(startedAt);
        events.replayStatuses(task.id(), process::accept);
        return process;
    }

    private GenerationTask finishCancel(GenerationTaskStore.Session session, GenerationTask task, GenerationOutput output,
                                        WriteBarrier.Ticket ticket) {
        if (task.status() == Status.CANCELLED) {
            return task;
        }
        if (task.commitPayload() == null) {
            var outcomes = session.discardedMemory(task);
            CommitResult result = withMemoryOutcome(task, cancellationResult(session, task, output), outcomes);
            session.prepareCancel(task.id(), encode(result), outcomes);
            task = session.byId(task.id());
        }
        if (task.source() != null && !task.sourceSettled()) {
            var cancelled = task;
            sources.locked(task.source(), locked -> {
                sources.settle(cancelled.source(), cancelled.id(), locked, false, "cancelled", ticket);
                sourceBuilds.stopUnsettled(cancelled.id());
                session.sourceSettled(cancelled.id());
                return null;
            });
        } else if (task.source() != null) {
            sourceBuilds.stopUnsettled(task.id());
        }
        commitHistory(task, decode(task.commitPayload()));
        session.finishCancel(task.id());
        return session.byId(task.id());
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
                build == null ? process.buildResult : build, process.finish("cancelled"));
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
        int existingLimit = MAX_PROCESS_ITEMS - Math.min(MAX_PROCESS_ITEMS, stages.size());
        for (var item : originalItems) {
            if (items.size() == existingLimit) {
                break;
            }
            if (!"agentMemory".equals(item.path("toolName").asText())) {
                items.add(item);
            }
        }
        for (int i = Math.max(0, stages.size() - MAX_PROCESS_ITEMS); i < stages.size(); i++) {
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
        return new CommitResult(result.taskId(), result.status(), content, result.buildResult(), record);
    }

    private ObjectNode memoryStep(Stage stage, String message) {
        return mapper.createObjectNode().put("toolName", "agentMemory").put("target", stage.region().wireValue())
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
        // 交付锁释放后才发出终态，收到 done 的页面此时可以读取新预览。
        events.release(task.appId(), task.id());
        CommitResult result = decode(task.commitPayload());
        var payload = mapper.createObjectNode().put("taskId", task.id().toString()).put("status", result.status());
        payload.set("processRecord", result.processRecord());
        payload.set("buildResult", result.buildResult());
        if (task.memoryMode() != Mode.LEGACY) {
            payload.put("content", result.content());
        }
        if (task.status() == Status.FAILED) {
            payload.put("code", task.failureCode()).put("message", task.failureMessage());
        }
        events.appendPersistedTerminal(task, payload);
        if (task.status() != Status.CANCELLED || stopped || stopPythonRun(task.id())) {
            clean(task);
        }
    }

    private void persistCandidate(GenerationTaskStore.Session session, GenerationTask task, Candidate candidate) {
        session.prepareCommit(task.id(), encode(candidate.result()), candidate.code(), candidate.message(), null,
                List.of(), false, List.of());
    }

    private List<ImageAssetReservation> publishManifest(GenerationTask task) throws IOException {
        return manifest(task, WorkspaceStagingManager.deploymentSource(task.paths().staging(), task.codeGenType()));
    }

    private List<ImageAssetReservation> manifest(GenerationTask task, Path root) throws IOException {
        var reservations = task.imageAssetReservations().stream()
                .filter(reservation -> task.id().equals(reservation.taskId())).toList();
        if (reservations.isEmpty()) {
            return List.of();
        }
        var urls = reservations.stream().map(ImageAssetReservation::publicUrl).collect(Collectors.toSet());
        var referenced = PublishedImageManifest.referencedUrls(root, urls);
        return reservations.stream().filter(reservation -> referenced.contains(reservation.publicUrl())).toList();
    }

    private GenerationTask finishCommit(GenerationTaskStore.Session session, GenerationTask task, Lease lease,
                                        WriteBarrier.Ticket ticket) {
        CommitResult result = decode(task.commitPayload());
        boolean success = result.status().equals("success");
        events.append(lease, "status", Map.of("taskId", task.id().toString(), "phase", "committing",
                "message", "正在提交生成结果"), false);
        if (task.source() != null && !task.sourceSettled()) {
            task = finishVersionedSource(session, task, result, ticket);
            result = decode(task.commitPayload());
            success = result.status().equals("success");
        } else if (task.source() != null) {
            sourceBuilds.stopUnsettled(task.id());
        } else {
            try {
                if (success && !task.chatOnly() && !workspace.exchange(task, session)) {
                    Candidate failed = reject(result, "WORKSPACE_DELIVERY_FAILED", "生成目录切换失败");
                    session.restore(task.id(), encode(failed.result()), failed.code(), failed.message());
                    task = session.byId(task.id());
                    result = decode(task.commitPayload());
                    success = false;
                }
                if (task.phase() == GenerationTask.Phase.RESTORING) {
                    workspace.restore(task);
                }
            } catch (IOException error) {
                throw new IllegalStateException("交付目录状态等待恢复，taskId=" + task.id(), error);
            }
            if (success && !task.chatOnly()) {
                publishImages(session, task, task.assetPublishManifest());
            }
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

    private GenerationTask finishVersionedSource(GenerationTaskStore.Session session, GenerationTask task,
                                                  CommitResult result, WriteBarrier.Ticket ticket) {
        return sources.locked(task.source(), locked -> {
            boolean success = result.status().equals("success");
            String head = sources.settle(task.source(), task.id(), locked, task.chatOnly(), result.status(), ticket);
            UUID buildId = success && !task.chatOnly() ? resultBuildId(result) : null;
            if (success && !task.chatOnly() && sourceBuilds.validatedCurrent(task.id(), buildId, head) == null) {
                Candidate failed = reject(result, "INVALID_ARTIFACT", "没有通过校验的当前源码构建产物");
                session.rejectVersioned(task.id(), encode(failed.result()), failed.code(), failed.message());
                buildId = null;
            }
            String materialFailure = sourceBuilds.finish(task.source(), task.id(), buildId,
                    (root, history) -> publishVersionedImages(session, task, root, history), ticket);
            if (materialFailure != null) {
                Candidate failed = reject(result, materialFailure, "构建引用的图片未授权或暂不可用，已保留原有预览");
                session.rejectVersioned(task.id(), encode(failed.result()), failed.code(), failed.message());
            } else if (buildId != null) {
                var build = ((ObjectNode) result.buildResult()).deepCopy();
                var ready = sourceBuilds.validatedCurrent(task.id(), buildId, head);
                ready.fields().forEachRemaining(entry -> build.set(entry.getKey(), entry.getValue()));
                session.updateVersionedResult(task.id(), encode(new CommitResult(result.taskId(), result.status(),
                        result.content(), build, result.processRecord())));
            }
            session.sourceSettled(task.id());
            return session.byId(task.id());
        });
    }

    private static UUID resultBuildId(CommitResult result) {
        if (!(result.buildResult() instanceof ObjectNode build) || !build.path("success").asBoolean()) {
            return null;
        }
        try {
            return UUID.fromString(build.path("buildId").asText());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private void publishVersionedImages(GenerationTaskStore.Session session, GenerationTask task, Path root,
                                        boolean history) {
        Set<String> known = session.versionedImageUrls(task);
        String prefix = publicImageUrl(PUBLIC_IMAGE_PREFIX);
        URI platform = prefix == null ? null : imageUri(prefix);
        Set<String> referenced;
        try {
            referenced = PublishedImageManifest.referencedUrls(root, url -> known.contains(url)
                    || prefix != null && url.startsWith(prefix) || platformImageUrl(platform, url));
        } catch (IOException error) {
            log.warn("交付图片引用核对失败，taskId={}", task.id(), error);
            throw new MaterialRejected("IMAGE_ASSET_CHECK_FAILED");
        }
        if (referenced.isEmpty()) {
            return;
        }
        session.withinTransaction(() -> {
            var images = new ArrayList<GenerationTaskStore.Session.VersionedImage>();
            for (String url : referenced.stream().sorted().toList()) {
                var image = session.versionedImage(task, url);
                if (image == null || !image.published() && !url.equals(publicImageUrl(image.asset().objectKey()))) {
                    throw new MaterialRejected("IMAGE_ASSET_NOT_AUTHORIZED");
                }
                images.add(image);
            }
            // 所有真实引用先通过授权核对，再复制尚未公开的素材。
            if (!history) {
                session.versionedImageManifest(task.id(), images.stream()
                        .map(GenerationTaskStore.Session.VersionedImage::asset).toList());
            }
            for (var image : images) {
                if (!image.published()) {
                    try {
                        cos.copyToPublic(image.privateKey(), image.asset().objectKey());
                    } catch (BusinessException error) {
                        throw new MaterialRejected("IMAGE_ASSET_COPY_FAILED");
                    }
                    session.imagePublished(image.asset().imageId());
                }
            }
        });
    }

    private String publicImageUrl(String key) {
        try {
            return cos.publicUrl(key);
        } catch (BusinessException unavailable) {
            return null;
        }
    }

    private static URI imageUri(String url) {
        try {
            return URI.create(url);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean platformImageUrl(URI platform, String url) {
        if (platform == null || platform.getHost() == null) {
            return false;
        }
        URI candidate = imageUri(url);
        return candidate != null && platform.getHost().equalsIgnoreCase(candidate.getHost())
                && candidate.getPath() != null && candidate.normalize().getPath().startsWith(platform.getPath());
    }

    private void publishImages(GenerationTaskStore.Session session, GenerationTask task, List<ImageAssetReservation> manifest) {
        for (var asset : manifest) {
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
            agent.registerFailedGeneration(task.appId(), task.id().toString(), Long.toString(task.userId()),
                    task.message(), task.imageAttachments());
            agent.commitResult(task.appId(), result);
        }
    }

    private void clean(GenerationTask task) {
        store.withTaskWorkspace(task.id(), false, session -> {
            try {
                if (task.source() == null) {
                    workspace.clean(task);
                } else {
                    sourceBuilds.clean(task.id());
                }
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

    private String encode(CommitResult result) {
        try {
            return mapper.writeValueAsString(result);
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

    public record Summary(UUID taskId, String appId, String status, boolean resultCommitted, boolean streamAvailable,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String sourceBlock,
                          @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode historyPreview) {
        public Summary(UUID taskId, String appId, String status, boolean resultCommitted, boolean streamAvailable) {
            this(taskId, appId, status, resultCommitted, streamAvailable, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Cancellation(UUID taskId, String status, String code, String message) {
    }

    private record RunDecision(Attempt attempt, GenerationTask settlement) {
    }

    private record Attempt(GenerationTask task, Lease lease, Instant startedAt, Snapshot memory) {
    }

    private record SourceResponse(JsonNode result, PythonAgentClient.SourceBuildRequest launch) {
        SourceResponse(VersionedBuilds.Response response) {
            this(response.result(), response.launch());
        }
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
        private final boolean versioned;
        private final StringBuilder content = new StringBuilder();
        private Candidate candidate;
        private CommitResult cancelled;

        private boolean chatOnly;
        private JsonNode memoryChanges;

        GenerationOutput(Attempt attempt) {
            this.id = attempt.task().id();
            this.lease = attempt.lease();
            this.process = new ProcessSnapshot(attempt.startedAt());
            this.memory = attempt.memory();
            this.versioned = attempt.task().source() != null;
        }

        void accept(PythonAgentClient.GenerationEvent event) {
            var data = event.data();
            switch (event.type()) {
                case "delta" -> {
                    String chunk = data.path("text").asText();
                    emit("message", Map.of("taskId", id.toString(), "d", chunk));
                    content.append(chunk);
                }
                case "process_reply" -> status("process_reply", data, "itemId", "text");
                case "tool_start", "tool_result" -> {
                    boolean error = data.path("isError").asBoolean();
                    String phase = event.type().equals("tool_start") ? "tool_running"
                            : error ? "tool_failed" : "tool_completed";
                    status(phase, data, "itemId", "toolName", "toolCallId", "label", "target", "summary",
                            "isError", "message");
                }
                case "build_status" -> {
                    int attempt = data.path("attempt").asInt(1);
                    String phase = data.path("phase").asText(attempt <= 1 ? "building" : "repairing");
                    status(phase, data, "itemId", "attempt", "label", "status", "summary", "message", "buildResult");
                }
                case "memory-staged" -> stageMemory(data);
                case "history_preview" -> {
                    if (versioned) {
                        historyPreview(data);
                    }
                }
                case "cancelled" -> {
                    JsonNode authoritative = data.get("processRecord");
                    JsonNode cancelledProcess = authoritative instanceof ObjectNode record
                            ? record.deepCopy().put("outcome", "cancelled") : process.finish("cancelled");
                    JsonNode build = data.has("buildResult") ? data.get("buildResult") : process.buildResult;
                    cancelled = new CommitResult(id.toString(), "cancelled", CANCELLED_MESSAGE, build, cancelledProcess);
                }
                case "completed", "failed" -> {
                    JsonNode build = data.path("buildResult");
                    build = build.isObject() ? build : null;
                    String full = data.path("content").asText(content.toString());
                    boolean success = event.type().equals("completed");
                    chatOnly = success && (versioned || memory != null) && data.path("chatOnly").isBoolean()
                            && data.path("chatOnly").booleanValue();
                    if (success && memory != null && memory.mode() == Mode.ENABLED) {
                        memoryChanges = data.get("memoryChanges");
                    }
                    String outcome = success ? "success" : "failed";
                    JsonNode authoritative = data.get("processRecord");
                    if (authoritative == null || authoritative.isNull()) {
                        authoritative = process.finish(outcome);
                    }
                    candidate = success
                            ? new Candidate(new CommitResult(id.toString(), outcome, full, build, authoritative), null, null)
                            : failure(id, full, build, authoritative, data.path("code").asText("GENERATION_FAILED"),
                                    data.path("message").asText("生成失败"));
                }
                default -> log.debug("忽略未知 Python 事件，taskId={} type={}", id, event.type());
            }
        }

        private void historyPreview(JsonNode data) {
            UUID buildId;
            try {
                buildId = UUID.fromString(data.path("buildId").asText());
            } catch (IllegalArgumentException invalid) {
                return;
            }
            JsonNode saved = sourceBuilds.historyPreview(id, buildId);
            if (saved != null) {
                ObjectNode payload = mapper.createObjectNode().put("taskId", id.toString());
                copyFields(saved, payload, "buildId", "artifactId", "commitId", "previewUrl", "expiresAt");
                emit("history_preview", payload);
            }
        }

        private void stageMemory(JsonNode data) {
            if (memory == null || memory.mode() != Mode.ENABLED || !data.isObject() || data.size() != 2
                    || !data.path("region").isTextual() || !data.path("operation").isTextual()) {
                return;
            }
            Stage stage;
            try {
                stage = mapper.treeToValue(data, Stage.class);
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
                emit("status", memoryStep(stage, "已暂存，等待结算").put("taskId", id.toString())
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
            limitText(payload, "text", MAX_REPLY_CODE_POINTS);
            limitText(payload, "summary", MAX_SUMMARY_CODE_POINTS);
            emit("status", payload);
            process.accept(payload);
        }

        private void emit(String type, Object payload) {
            if (!events.append(lease, type, payload, false)) {
                throw new LostLease();
            }
        }
    }

    private final class ProcessSnapshot {
        private final Instant startedAt;
        private final Map<String, ObjectNode> items = new LinkedHashMap<>();
        private JsonNode buildResult;

        ProcessSnapshot(Instant startedAt) {
            this.startedAt = startedAt;
        }

        void accept(JsonNode data) {
            String phase = data.path("phase").asText();
            String kind = switch (phase) {
                case "process_reply" -> "reply";
                case "tool_running", "tool_completed", "tool_failed" -> "tool";
                case "building", "repairing" -> "build";
                default -> null;
            };
            if (kind == null || "agentMemory".equals(data.path("toolName").asText())) {
                return;
            }
            if (kind.equals("build") && data.path("buildResult").isObject()) {
                buildResult = data.get("buildResult");
            }
            String id = data.path("itemId").asText("");
            if (id.isBlank()) {
                // 兼容升级前写入 Redis 的工具和构建事件。
                id = switch (kind) {
                    case "tool" -> data.hasNonNull("toolCallId") ? "tc-" + data.path("toolCallId").asText() : "";
                    case "build" -> "bld-" + data.path("attempt").asInt(1);
                    default -> "";
                };
            }
            if (id.isBlank() || (!items.containsKey(id) && items.size() >= MAX_PROCESS_ITEMS)) {
                return;
            }
            String itemId = id;
            var item = items.computeIfAbsent(itemId,
                    key -> mapper.createObjectNode().put("id", key).put("kind", kind));
            switch (kind) {
                case "reply" -> {
                    copyFields(data, item, "text");
                    limitText(item, "text", MAX_REPLY_CODE_POINTS);
                }
                case "tool" -> {
                    copyFields(data, item, "toolName", "label", "target", "summary");
                    item.put("status", phase.substring("tool_".length()));
                }
                case "build" -> {
                    copyFields(data, item, "attempt", "label", "status", "summary");
                    if (!item.hasNonNull("status")) {
                        item.put("status", "running");
                    }
                }
            }
            limitText(item, "summary", MAX_SUMMARY_CODE_POINTS);
        }

        ObjectNode finish(String outcome) {
            var process = mapper.createObjectNode().put("version", 1).put("startedAt", startedAt.toString());
            var steps = process.putArray("items");
            for (ObjectNode item : items.values()) {
                if (outcome.equals("cancelled") && item.path("status").asText().equals("running")) {
                    item = item.deepCopy().put("status", "failed").put("summary", "执行未完成");
                }
                steps.add(item);
            }
            return finishProcess(process, outcome, startedAt);
        }
    }

    private static void copyFields(JsonNode source, ObjectNode target, String... fields) {
        for (String field : fields) {
            if (source.has(field)) {
                target.set(field, source.get(field));
            }
        }
    }

    private static void limitText(ObjectNode node, String field, int maxCodePoints) {
        JsonNode value = node.path(field);
        if (value.isTextual()) {
            String text = value.textValue();
            if (text.codePointCount(0, text.length()) > maxCodePoints) {
                node.put(field, text.substring(0, text.offsetByCodePoints(0, maxCodePoints)));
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
