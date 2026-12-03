package com.zdan.paimengaicodemother.source.state;

import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.AppStatus;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Confirmation;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Deletion;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Delivery;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Generation;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Publication;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Restore;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.Submission;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.SubmitRequest;
import com.zdan.paimengaicodemother.task.WorkspaceResponseSnapshot;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
public class VersionedAppOperations {

    public static final int CONFIRMATION_REQUIRED_CODE = 40901;
    public static final int DELETION_PENDING_CODE = 40902;

    private final SourceWorkspaceStore states;
    private final DeployProperties deployProperties;
    private final WriteBarrier barrier;
    private final ObjectProvider<Generation> generation;
    private final ObjectProvider<Restore> restore;
    private final ObjectProvider<Deletion> deletion;
    private final ObjectProvider<Delivery> delivery;
    private final SourceContentGuard sourceGuard;

    public VersionedAppOperations(SourceWorkspaceStore states, DeployProperties deployProperties, WriteBarrier barrier,
                                  ObjectProvider<Generation> generation, ObjectProvider<Restore> restore,
                                  ObjectProvider<Deletion> deletion, ObjectProvider<Delivery> delivery,
                                  SourceContentGuard sourceGuard) {
        this.states = states;
        this.deployProperties = deployProperties;
        this.barrier = barrier;
        this.generation = generation;
        this.restore = restore;
        this.deletion = deletion;
        this.delivery = delivery;
        this.sourceGuard = sourceGuard;
    }

    public Optional<Submission> submitIfVersioned(SubmitRequest request, long ownerId) {
        Long appId = request.appId();
        if (appId == null || appId <= 0 || !states.isVersioned(appId)) {
            return Optional.empty();
        }
        SourceWorkspaceState state = ownedWorkspace(appId, ownerId);
        Generation handler = requireHandler(generation, "版本化源码生成");
        return Optional.of(write("app.source-generation", appId,
                ticket -> Objects.requireNonNull(handler.submit(state, request, ticket))));
    }

    public boolean deleteIfVersioned(long appId) {
        if (!states.isVersioned(appId)) {
            return false;
        }
        return write("app.source-delete", appId, ticket -> {
            SourceWorkspaceState tombstone = states.registerDeletion(appId, ticket);
            if (states.deletionCompleted(tombstone)) {
                return true;
            }
            Deletion handler = deletion.getIfAvailable();
            if (handler == null) {
                throw new BusinessException(DELETION_PENDING_CODE, "应用删除已登记，版本化源码删除处理器未配置");
            }
            handler.continueDeletion(tombstone, ticket);
            if (!states.deletionCompleted(tombstone)) {
                throw new BusinessException(DELETION_PENDING_CODE, "应用删除办理中，请稍后重试");
            }
            return true;
        });
    }

    public void download(long appId, long ownerId, HttpServletResponse response) {
        SourceWorkspaceState state = ownedWorkspace(appId, ownerId);
        if (state.status() == Status.NEW) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用代码不存在，请先生成代码");
        }
        if (state.status() == Status.RECLAIMED) {
            Restore handler = requireHandler(restore, "版本化源码恢复");
            SourceWorkspaceState reclaimed = state;
            write("app.source-restore", appId, ticket -> {
                handler.restore(reclaimed, ticket);
                return null;
            });
            state = ownedWorkspace(appId, ownerId);
        }
        try (var copy = new DraftCopy(Files.createTempDirectory("paimeng-source-download-"));
             var snapshot = draftSnapshot(state, copy.path())) {
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + appId + ".zip\"");
            snapshot.send(response);
        } catch (IOException error) {
            throw new UncheckedIOException("下载版本化源码失败", error);
        }
    }

    private WorkspaceResponseSnapshot draftSnapshot(SourceWorkspaceState expected, Path copy) throws IOException {
        states.withActiveWorkspace(expected, workspace -> {
            if (sourceGuard.checkDraft(workspace).isPresent()) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "草稿包含需要清理的敏感内容，暂时无法下载");
            }
            workspace.copyDraft(copy);
            try (Ticket access = barrier.begin("app.source-access:" + expected.appId())) {
                if (access != null) {
                    states.noteAccess(expected, access);
                }
            } catch (WriteBarrier.Paused paused) {
                // 维护期间仍可读取已经核验的草稿快照。
            }
            return null;
        });
        return WorkspaceResponseSnapshot.create(output -> {
            try (var zip = new ZipOutputStream(output); var paths = Files.walk(copy)) {
                for (Path file : paths.filter(Files::isRegularFile).toList()) {
                    String name = copy.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                    zip.putNextEntry(new ZipEntry(name));
                    Files.copy(file, zip);
                    zip.closeEntry();
                }
            }
        });
    }

    public AppStatus status(long appId, long ownerId) {
        SourceWorkspaceState workspace = ownedWorkspace(appId, ownerId);
        Delivery handler = requireHandler(delivery, "版本化产物");
        var draft = handler.draftStatus(workspace);
        return new AppStatus(Long.toString(appId), true, workspace.status(), handler.status(workspace),
                draft == null ? null : draft.commitId(), draft == null ? null : draft.dirty(),
                draft == null ? null : draft.latestBuild());
    }

    public Confirmation confirm(long appId, long ownerId, UUID artifactId) {
        SourceWorkspaceState workspace = ownedWorkspace(appId, ownerId);
        Delivery handler = requireHandler(delivery, "版本化产物");
        return write("app.source-confirm", appId,
                ticket -> Objects.requireNonNull(handler.confirm(workspace, artifactId, ticket)));
    }

    public Publication publish(long appId, long ownerId, String confirmationToken, String apiHost) {
        if (deployProperties.isOnHost(apiHost)) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "发布站点必须与平台 API 使用不同主机");
        }
        SourceWorkspaceState workspace = ownedWorkspace(appId, ownerId);
        Delivery handler = requireHandler(delivery, "版本化产物");
        return write("app.source-publish", appId,
                ticket -> Objects.requireNonNull(handler.publish(workspace, confirmationToken, ticket)));
    }

    private SourceWorkspaceState ownedWorkspace(long appId, long ownerId) {
        SourceWorkspaceState workspace = states.findVersioned(appId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用没有版本化源码"));
        if (workspace.ownerId() != ownerId) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR);
        }
        if (workspace.status() == Status.DELETING) {
            throw new BusinessException(DELETION_PENDING_CODE, "应用正在删除");
        }
        return workspace;
    }

    private <T> T write(String operation, long appId, Function<Ticket, T> work) {
        try (Ticket ticket = barrier.begin(operation + ":" + appId)) {
            try {
                return work.apply(ticket);
            } catch (BusinessException error) {
                throw error;
            } catch (RuntimeException | Error error) {
                ticket.fail(error);
                throw error;
            }
        }
    }

    private static <T> T requireHandler(ObjectProvider<T> provider, String name) {
        T handler = provider.getIfAvailable();
        if (handler == null) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, name + "处理器未配置");
        }
        return handler;
    }

    private record DraftCopy(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try (var paths = Files.walk(path)) {
                for (Path entry : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(entry);
                }
            }
        }
    }
}
