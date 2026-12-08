package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.ai.enums.CodeGenTypeEnum;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.constant.UserConstant;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.User;
import com.zdan.paimengaicodemother.task.GenerationTaskStore.Publication;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class WorkspacePublicationService {
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private final GenerationTaskStore store;
    private final WorkspaceProperties workspace;
    private final WorkspaceFiles files;
    private final WriteBarrier barrier;
    private final java.util.concurrent.ScheduledExecutorService recovery = Executors.newSingleThreadScheduledExecutor();

    public WorkspacePublicationService(GenerationTaskStore store, WorkspaceProperties workspace,
                                       WorkspaceFiles files, WriteBarrier barrier) {
        this.store = store;
        this.workspace = workspace;
        this.files = files;
        this.barrier = barrier;
    }

    public Status status(long appId, User user) {
        return store.admission(appId, session -> {
            App app = requireAccess(session, appId, user, true);
            return assess(session, app).status();
        });
    }

    public String publish(long appId, User user) {
        return store.admissionAndDelivery(appId, true, session -> {
            App app = requireAccess(session, appId, user, false);
            Assessment checked = assess(session, app);
            if (!checked.status().deployable()) {
                throw new WorkspaceConflict(checked.status().reasonCode(), checked.message());
            }
            try {
                return publish(session, app, checked);
            } catch (IOException error) {
                log.warn("发布工作区失败，appId={}", appId, error);
                if (session.publicationPending(appId)) {
                    throw new WorkspaceConflict("PUBLICATION_PENDING", "发布切换等待恢复");
                }
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "发布工作区失败");
            }
        });
    }

    private Assessment assess(GenerationTaskStore.Session session, App app) {
        long appId = app.getId();
        GenerationTask running = session.active(appId);
        boolean active = running != null;
        boolean pending = session.writerPending(appId);
        Path root = workspace.getCodeOutputRootDir().resolve(app.getCodeGenType() + "_" + appId);
        WorkspaceGit.State git;
        try {
            if (CodeGenTypeEnum.getEnumByValue(app.getCodeGenType()) == null) {
                throw new IOException("应用生成类型无效");
            }
            git = WorkspaceGit.inspect(root, true);
        } catch (IOException | java.io.UncheckedIOException error) {
            git = WorkspaceGit.State.unknown();
            log.debug("无法读取 Git 工作区，appId={}", appId, error);
        }
        if (session.publicationPending(appId)) {
            return blocked(git, active, pending, "PUBLICATION_PENDING", "上一轮发布正在等待恢复");
        }
        if (pending && (!active || running.cancelRequestedAt() != null)) {
            return blocked(git, active, true, "WRITER_PENDING", "需要等待上一轮工作区写入退出");
        }
        if (active) {
            return blocked(git, true, pending, "TASK_ACTIVE", "生成结束后可部署");
        }
        if ("uninitialized".equals(git.repositoryState())) {
            return blocked(git, false, false, "WORKSPACE_UNINITIALIZED", "请先在对话中初始化并验证工作区");
        }
        if (!"ready".equals(git.repositoryState()) || git.dirty() == null) {
            return blocked(git, false, false, "WORKSPACE_UNKNOWN", "暂时无法确认工作区状态");
        }
        if (git.treeOid() == null) {
            return blocked(git, false, false, "NO_COMMIT", "请先在对话中完成并验证一个版本");
        }
        if (git.dirty()) {
            return blocked(git, false, false, "WORKSPACE_DIRTY", "请先处理工作区未提交改动");
        }
        try {
            if (WorkspaceValidation.vue(app.getCodeGenType()) && !WorkspaceGit.matchesVueSources(root, git.treeOid(), files)) {
                return blocked(git.withChanges(), false, false, "WORKSPACE_DIRTY", "Vue 实际源码与已提交的源码树不一致");
            }
            var validation = session.latestValidation(appId);
            var artifacts = WorkspaceValidation.verifiedFiles(files, root, app.getCodeGenType(), git, validation, true);
            if (!WorkspaceValidation.unpublishedReferences(session, artifacts).isEmpty()) {
                return blocked(git, false, false, "MATERIAL_PENDING", "当前版本仍引用待公开的图片素材");
            }
            String digest = WorkspaceValidation.vue(app.getCodeGenType())
                    ? validation.validationArtifactDigest() : WorkspaceFiles.digest(artifacts);
            return new Assessment(status(git, false, false, null), null, artifacts, digest, root, git.treeOid());
        } catch (IOException | java.io.UncheckedIOException error) {
            log.debug("当前发布产物未获验证，appId={}", appId, error);
            return blocked(git, false, false, "BUILD_UNVERIFIED", "请先在对话中验证当前版本的产物");
        }
    }

    private String publish(GenerationTaskStore.Session session, App app, Assessment checked) throws IOException {
        ensureRoots();
        String key = app.getDeployKey();
        boolean assigned = key != null && !key.isBlank();
        if (!assigned) {
            key = UUID.randomUUID().toString().replace("-", "");
        }
        Path target = target(key);
        boolean exists = Files.exists(target, NO_LINKS);
        if (exists) {
            WorkspaceFiles.directory(target);
            if (!assigned) {
                throw new IOException("新发布键已存在于磁盘");
            }
        }
        UUID id = UUID.randomUUID();
        var journal = new Publication(id, app.getId(), key, prepared(id), exists ? previous(id) : null,
                checked.digest(), "PREPARING");
        if (!session.registerPublication(journal)) {
            throw new WorkspaceConflict("PUBLICATION_PENDING", "无法预留发布键，请稍后重试");
        }
        try {
            prepareFiles(journal.prepared(), checked.artifacts());
            var preparedFiles = files.verifiedFiles(journal.prepared(), false, false);
            WorkspaceFiles.requireIndex(preparedFiles);
            if (!journal.digest().equals(WorkspaceFiles.digest(preparedFiles))) {
                throw new IOException("发布准备区与验证后的文件不一致");
            }
            if (!WorkspaceValidation.vue(app.getCodeGenType())) {
                WorkspaceGit.trackedFiles(checked.project(), journal.prepared(), checked.treeOid(), files, true);
            }
            if (!WorkspaceValidation.unpublishedReferences(session, preparedFiles).isEmpty()) {
                throw new WorkspaceConflict("MATERIAL_PENDING", "当前版本仍引用待公开的图片素材");
            }
        } catch (IOException | WorkspaceConflict | java.io.UncheckedIOException error) {
            // PREPARING 状态只可能有未公开的文件，旧目录此时仍在原位。
            discard(journal.prepared());
            session.completePublication(journal, false);
            throw error;
        }
        session.publicationPhase(id, "READY");
        if (journal.previous() != null) {
            move(target, journal.previous());
            session.publicationPhase(id, "OLD_MOVED");
        }
        move(journal.prepared(), target);
        afterFirstPublicationMoveToTarget(journal);
        session.completePublication(journal, true);
        discardAfterRegistration(journal.previous(), journal.appId());
        return key;
    }

    void prepareFiles(Path prepared, List<WorkspaceFiles.Entry> artifacts) throws IOException {
        Files.createDirectory(prepared);
        for (var artifact : artifacts) {
            Path destination = prepared.resolve(artifact.name());
            Files.createDirectories(destination.getParent());
            Files.copy(artifact.file(), destination, NO_LINKS);
        }
    }

    void afterFirstPublicationMoveToTarget(Publication journal) {
        // 生产发布在移动后由同一数据库事务登记。
    }

    @EventListener(ApplicationReadyEvent.class)
    void startRecovery() {
        recovery.scheduleWithFixedDelay(this::recoverPending, 0, 5, TimeUnit.SECONDS);
    }

    private void recoverPending() {
        try {
            for (long appId : store.pendingPublications()) {
                try (var ticket = barrier.recover("workspace.publication.recover:" + appId)) {
                    if (ticket != null) {
                        recover(appId);
                    }
                } catch (RuntimeException error) {
                    log.warn("应用发布等待恢复，appId={}", appId, error);
                }
            }
        } catch (RuntimeException error) {
            log.warn("扫描待恢复应用发布失败", error);
        }
    }

    void recover(long appId) {
        store.admissionAndDelivery(appId, true, session -> {
            Publication journal = session.pendingPublication(appId);
            if (journal != null) {
                try {
                    recover(session, journal);
                } catch (IOException error) {
                    throw new IllegalStateException("应用发布等待恢复", error);
                }
            }
            return null;
        });
    }

    private void recover(GenerationTaskStore.Session session, Publication journal) throws IOException {
        ensureRoots();
        Path target = target(journal.key());
        Path prepared = prepared(journal.id());
        Path previous = previous(journal.id());
        if (!prepared.equals(journal.prepared()) || journal.previous() != null && !previous.equals(journal.previous())) {
            throw new IOException("恢复发布路径与登记不符");
        }
        if ("PREPARING".equals(journal.phase())) {
            discard(prepared);
            session.completePublication(journal, false);
            return;
        }
        if (matches(target, journal.digest())) {
            session.completePublication(journal, true);
            discardAfterRegistration(prepared, journal.appId());
            discardAfterRegistration(journal.previous(), journal.appId());
            return;
        }
        boolean oldAvailable = journal.previous() != null && Files.exists(previous, NO_LINKS);
        boolean targetExists = Files.exists(target, NO_LINKS);
        if (matches(prepared, journal.digest())) {
            if (targetExists && journal.previous() != null && !oldAvailable) {
                move(target, previous);
                targetExists = false;
            }
            if (!targetExists) {
                move(prepared, target);
                session.completePublication(journal, true);
                discardAfterRegistration(journal.previous(), journal.appId());
                return;
            }
        }
        if (oldAvailable || journal.previous() == null) {
            if (targetExists) {
                move(target, privateRoot().resolve(journal.id() + ".failed"));
            }
            if (oldAvailable) {
                move(previous, target);
            }
        } else if (!targetExists) {
            throw new IOException("未能确认新发布，也未找到旧发布目录");
        }
        discard(prepared);
        session.completePublication(journal, false);
    }

    private void ensureRoots() throws IOException {
        Path visible = workspace.getCodeDeployRootDir();
        Path hidden = privateRoot();
        Path development = workspace.getCodeOutputRootDir();
        if (development.startsWith(hidden) || hidden.startsWith(development)
                || development.startsWith(visible) || visible.startsWith(development)) {
            throw new IOException("开发目录和发布目录必须隔离");
        }
        Files.createDirectories(visible.getParent());
        WorkspaceFiles.directory(visible.getParent());
        Files.createDirectories(visible);
        Files.createDirectories(hidden);
        WorkspaceFiles.directory(visible);
        WorkspaceFiles.directory(hidden);
        if (!Files.getFileStore(visible).equals(Files.getFileStore(hidden))) {
            throw new IOException("发布目录与准备区必须位于同一文件系统");
        }
    }

    private Path target(String key) throws IOException {
        if (!key.matches("[A-Za-z0-9_-]{1,64}") || !WorkspaceFiles.canonicalName(key)) {
            throw new IOException("发布键格式无效");
        }
        return workspace.getCodeDeployRootDir().resolve(key);
    }

    private Path privateRoot() {
        Path root = workspace.getCodeDeployRootDir();
        return root.resolveSibling("." + root.getFileName() + "-prepare");
    }

    private Path prepared(UUID id) {
        return privateRoot().resolve(id + ".new");
    }

    private Path previous(UUID id) {
        return privateRoot().resolve(id + ".old");
    }

    private boolean matches(Path root, String expected) throws IOException {
        if (!Files.exists(root, NO_LINKS)) {
            return false;
        }
        try {
            var actual = files.verifiedFiles(root, false, false);
            WorkspaceFiles.requireIndex(actual);
            return expected.equals(WorkspaceFiles.digest(actual));
        } catch (IOException | java.io.UncheckedIOException error) {
            log.debug("发布目录摘要无法确认", error);
            return false;
        }
    }

    void move(Path from, Path to) throws IOException {
        WorkspaceFiles.directory(from);
        if (!Files.notExists(to, NO_LINKS)) {
            throw new IOException("发布移动目标已存在");
        }
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void discard(Path path) throws IOException {
        if (path == null || Files.notExists(path, NO_LINKS)) {
            return;
        }
        WorkspaceFiles.directory(path);
        try (var paths = Files.walk(path)) {
            for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(entry);
            }
        }
    }

    private static void discardAfterRegistration(Path path, long appId) {
        try {
            discard(path);
        } catch (IOException error) {
            log.warn("发布已登记，隔离目录等待清理，appId={}", appId, error);
        }
    }

    private static App requireAccess(GenerationTaskStore.Session session, long id, User user, boolean allowAdmin) {
        App app = session.app(id);
        if (app == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        }
        if (!app.getUserId().equals(user.getId()) && !(allowAdmin && UserConstant.ADMIN_ROLE.equals(user.getUserRole()))) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "无权访问该应用的工作区");
        }
        return app;
    }

    private Assessment blocked(WorkspaceGit.State git, boolean active, boolean pending, String reason,
                                      String message) {
        return new Assessment(status(git, active, pending, reason), message, List.of(), null, null, null);
    }

    private Status status(WorkspaceGit.State git, boolean active, boolean pending, String reason) {
        HeadCommit head = git.shortHash() == null ? null : new HeadCommit(git.shortHash(), files.redactText(git.message()));
        return new Status(git.repositoryState(), head, git.dirty(), git.stashCount(), active, pending,
                reason == null, reason);
    }

    @PreDestroy
    void stopRecovery() {
        recovery.shutdownNow();
    }

    public record Status(String repositoryState, HeadCommit headCommit, Boolean hasUncommitted, Integer stashCount,
                         boolean hasActiveTask, boolean writerPending, boolean deployable, String reasonCode) { }

    public record HeadCommit(String shortHash, String message) { }

    private record Assessment(Status status, String message, List<WorkspaceFiles.Entry> artifacts, String digest,
                              Path project, String treeOid) { }
}
