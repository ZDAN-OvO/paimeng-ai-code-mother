package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.BuildStopProof;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Component
@ConditionalOnProperty(name = "paimeng.source.recovery.operator-mode", havingValue = "true")
final class SourceRecoveryCommand implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(SourceRecoveryCommand.class);
    private static final String PREFIX = "paimeng.source.recovery.";

    private final Environment settings;
    private final ObjectMapper json;
    private final SourceWorkspaceStore states;
    private final WriteBarrier barrier;
    private final ObjectProvider<SourceBackupService> backups;
    private final ObjectProvider<SourceWorkspaceRecovery> workspaces;
    private final ObjectProvider<SourceReleaseArchive> archives;

    SourceRecoveryCommand(Environment settings, ObjectMapper json, SourceWorkspaceStore states, WriteBarrier barrier,
                          ObjectProvider<SourceBackupService> backups, ObjectProvider<SourceWorkspaceRecovery> workspaces,
                          ObjectProvider<SourceReleaseArchive> archives) {
        this.settings = settings;
        this.json = json;
        this.states = states;
        this.barrier = barrier;
        this.backups = backups;
        this.workspaces = workspaces;
        this.archives = archives;
    }

    @Override
    public void run(ApplicationArguments arguments) throws Exception {
        if (!arguments.containsOption("paimeng.source.recovery.operator-mode")
                || !"none".equals(settings.getProperty("spring.main.web-application-type", "none"))) {
            throw new IllegalStateException("灾备操作需要显式启动隔离的无 HTTP 服务进程");
        }
        String action = settings.getRequiredProperty(PREFIX + "action");
        long appId = settings.getRequiredProperty(PREFIX + "app-id", Long.class);
        try (var ticket = barrier.recoverWhilePaused("operator.source-recovery:" + appId)) {
            if (ticket == null) {
                throw new IllegalStateException("灾备操作需要处于暂停且尚未封闭的写入屏障");
            }
            if ("settle-absent-put".equals(action)) {
                settleAbsentPut(appId, ticket);
                return;
            }
            var state = states.requireLive(appId);
            switch (action) {
                case "rebuild-index" -> {
                    UUID id = settings.getRequiredProperty(PREFIX + "backup-id", UUID.class);
                    backups.getObject().rebuildIndex(state, id, ticket);
                    LOG.info("已验证独立清单并登记源码备份，appId={}，backupId={}", appId, id);
                }
                case "fence-lost-volume" -> {
                    boolean available = workspaces.getObject().fenceLostVolume(state, buildStopProofs(), ticket);
                    if (states.requireLive(appId).status() != Status.RECLAIMED) {
                        throw new IllegalStateException("整卷丢失围栏尚未落库");
                    }
                    LOG.info("已处理整卷丢失围栏，appId={}，有可核验恢复点={}", appId, available);
                }
                case "add-build-stop-proofs" -> {
                    if (!workspaces.getObject().addBuildStopProofs(state, buildStopProofs(), ticket)) {
                        throw new IllegalStateException("构建停止证明尚未登记");
                    }
                    LOG.info("构建停止证明已登记，appId={}", appId);
                }
                case "restore-workspace" -> {
                    if (!workspaces.getObject().restoreIfReady(state, ticket)) {
                        throw new IllegalStateException("工作区恢复尚未结算");
                    }
                    LOG.info("工作区恢复完成，appId={}，generation={}", appId, states.requireLive(appId).generation());
                }
                case "restore-release" -> {
                    UUID id = settings.getRequiredProperty(PREFIX + "release-id", UUID.class);
                    backups.getObject().requireNoCloudTombstone(state);
                    archives.getObject().restoreCurrent(state, id, ticket);
                    LOG.info("当前发布恢复完成，appId={}，releaseId={}", appId, id);
                }
                default -> throw new IllegalArgumentException("未知源码灾备操作");
            }
        }
    }

    private List<BuildStopProof> buildStopProofs() throws IOException {
        Path file = settings.getProperty(PREFIX + "build-stop-proof-file", Path.class);
        if (file == null) {
            return List.of();
        }
        if (!file.isAbsolute() || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw new IOException("构建停止证明清单必须是绝对路径下的常规文件");
        }
        try (var stream = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] input = stream.readNBytes(1024 * 1024 + 1);
            if (input.length > 1024 * 1024) {
                throw new IOException("构建停止证明清单超过大小上限");
            }
            return List.copyOf(json.readValue(input, new TypeReference<List<BuildStopProof>>() {}));
        }
    }

    private void settleAbsentPut(long appId, WriteBarrier.Ticket ticket) throws IOException {
        UUID id = settings.getRequiredProperty(PREFIX + "backup-id", UUID.class);
        boolean bundle = switch (settings.getRequiredProperty(PREFIX + "backup-object")) {
            case "bundle" -> true;
            case "manifest" -> false;
            default -> throw new IllegalArgumentException("备份对象必须为 bundle 或 manifest");
        };
        String evidence = settings.getRequiredProperty(PREFIX + "absence-evidence");
        if (!backups.getObject().settleAbsentPut(appId, id, bundle, evidence, ticket)) {
            throw new IllegalStateException("固定对象上传尚未结算");
        }
        LOG.info("已按经核对的证据结算固定对象上传，appId={}，backupId={}", appId, id);
    }

}
