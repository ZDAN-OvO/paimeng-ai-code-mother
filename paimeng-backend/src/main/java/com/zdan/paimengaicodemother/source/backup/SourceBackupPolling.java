package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;

final class SourceBackupPolling {

    private static final Logger LOG = LoggerFactory.getLogger(SourceBackupPolling.class);
    private static final int BATCH_SIZE = 16;

    private final ObjectProvider<SourceBackupService> backup;
    private final ObjectProvider<SourceDeletion> deletion;
    private final ObjectProvider<SourceWorkspaceRecovery> recovery;
    private final ObjectProvider<SourceBackupCleanup> cleanup;
    private final WorkspaceProperties paths;
    private final boolean reclaimEnabled;

    SourceBackupPolling(ObjectProvider<SourceBackupService> backup, ObjectProvider<SourceDeletion> deletion,
                        ObjectProvider<SourceWorkspaceRecovery> recovery, ObjectProvider<SourceBackupCleanup> cleanup,
                        WorkspaceProperties paths, boolean reclaimEnabled) {
        this.backup = backup;
        this.deletion = deletion;
        this.recovery = recovery;
        this.cleanup = cleanup;
        this.paths = paths;
        this.reclaimEnabled = reclaimEnabled;
    }

    @Scheduled(fixedDelayString = "${paimeng.source.backup.poll-delay-ms:5000}")
    void backup() {
        var service = backup.getIfAvailable();
        if (service != null) {
            run("备份", service.dueBackupApps(BATCH_SIZE), service::runBackup);
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.backup.deletion-poll-delay-ms:5000}")
    void deletionAndRecovery() {
        var deleting = deletion.getIfAvailable();
        if (deleting != null) {
            run("应用删除", deleting.due(BATCH_SIZE), deleting::resume);
        }
        var restoring = recovery.getIfAvailable();
        if (restoring != null) {
            for (SourceWorkspaceState state : restoring.dueInFlight(BATCH_SIZE)) {
                run("回收或恢复", List.of(state), restoring::resumeInFlight);
            }
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.backup.cleanup-poll-delay-ms:30000}")
    void cleanup() {
        var service = cleanup.getIfAvailable();
        if (service != null) {
            run("清理", service.due(BATCH_SIZE), service::run);
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.backup.reclaim-poll-delay-ms:60000}")
    void reclaim() {
        var service = recovery.getIfAvailable();
        if (!reclaimEnabled || service == null || Files.notExists(paths.getSourceRootDir())) {
            return;
        }
        try {
            var store = Files.getFileStore(paths.getSourceRootDir());
            java.util.function.IntSupplier usage = () -> {
                try {
                    long total = store.getTotalSpace();
                    return total > 0 ? (int) (100.0 * (total - store.getUsableSpace()) / total) : 0;
                } catch (IOException unavailable) {
                    throw new UncheckedIOException(unavailable);
                }
            };
            if (usage.getAsInt() >= 80) {
                service.reclaimAtWatermark(service.eligibleByAccess(), usage);
            }
        } catch (IOException | RuntimeException unavailable) {
            LOG.warn("源码卷回收待重试，异常={}", unavailable.getClass().getSimpleName());
        }
    }

    private static <T> void run(String operation, List<T> intents, Job<T> job) {
        for (T id : intents) {
            try {
                job.run(id);
            } catch (IOException | RuntimeException failure) {
                // 错误内容可能含源码路径。日志只记录任务、标识和异常类型。
                Object identity = id instanceof SourceWorkspaceState state ? state.appId() : id;
                LOG.warn("源码{}待重试，标识={}，异常={}", operation, identity, failure.getClass().getSimpleName());
            }
        }
    }

    @FunctionalInterface
    private interface Job<T> {
        boolean run(T intent) throws IOException;
    }
}
