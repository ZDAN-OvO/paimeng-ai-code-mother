package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService.Limits;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectCleanup;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectStore;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.HashSet;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
public class SourceBackupConfiguration {

    private static final int MAX_HISTORICAL_FILE_BYTES = 4 * 1024 * 1024;

    @Bean
    @ConditionalOnProperty(name = "paimeng.source.cos.backup.enabled", havingValue = "true")
    SourceBackupService sourceBackupService(DataSource dataSource, WorkspaceProperties workspace,
                                            SourceWorkspaceStore states, WriteBarrier barrier,
                                            PrivateObjectStore objects, SourceContentGuard guard,
                                            Environment environment) {
        String prefix = environment.getRequiredProperty("paimeng.source.cos.prefix");
        Path stagingRoot = Path.of(environment.getRequiredProperty("paimeng.source.backup.staging-root"));
        Limits limits = new Limits(
                environment.getRequiredProperty("paimeng.source.backup.bundle-bytes", Long.class),
                environment.getRequiredProperty("paimeng.source.backup.verification-bytes", Long.class),
                environment.getRequiredProperty("paimeng.source.backup.restore-bytes", Long.class));
        return new SourceBackupService(dataSource, new SourceWorkspace(workspace.getSourceRootDir()), states,
                barrier, objects, prefix, stagingRoot, limits, candidate -> checkHistory(candidate, guard), Clock.systemUTC());
    }

    private static void checkHistory(LockedWorkspace candidate, SourceContentGuard guard) throws IOException {
        var pending = new ArrayDeque<>(candidate.retainedCommits().values());
        var visited = new HashSet<String>();
        pending.add(candidate.head());
        while (!pending.isEmpty()) {
            String commit = pending.removeLast();
            if (!visited.add(commit)) {
                continue;
            }
            var revision = candidate.commitInfo(commit);
            requireAllowed(guard, revision.message().getBytes(StandardCharsets.UTF_8));
            for (String file : candidate.listFiles(commit)) {
                requireAllowed(guard, file.getBytes(StandardCharsets.UTF_8));
                requireAllowed(guard, candidate.readCommit(commit, file, MAX_HISTORICAL_FILE_BYTES));
            }
            pending.addAll(revision.parents());
        }
    }

    private static void requireAllowed(SourceContentGuard guard, byte[] value) throws IOException {
        if (guard.check(value).isPresent()) {
            throw new SourceBackupWorker.OutboundBlocked();
        }
    }

    @Bean
    @ConditionalOnProperty(name = "paimeng.source.cos.backup.enabled", havingValue = "true")
    SourceDeletion sourceDeletion(SourceBackupService service, ObjectProvider<SourceDeletion.SiteDeletion> site) {
        return new SourceDeletion(service, (state, ticket) -> {
            var handler = site.getIfAvailable();
            return handler != null && handler.quiesceAndDisable(state, ticket);
        });
    }

    @Bean
    @ConditionalOnProperty(name = "paimeng.source.cos.backup.enabled", havingValue = "true")
    SourceWorkspaceRecovery sourceWorkspaceRecovery(SourceBackupService service, SourceContentGuard guard,
            ObjectProvider<SourceWorkspaceRecovery.RecoveryIntegration> integrations) {
        return new SourceWorkspaceRecovery(service, new SourceWorkspaceRecovery.RecoveryIntegration() {
            @Override
            public boolean canReclaim(SourceWorkspaceState state) {
                var integration = integrations.getIfAvailable();
                return integration != null && integration.canReclaim(state);
            }

            @Override
            public void validateRestored(SourceWorkspaceState state, LockedWorkspace candidate) throws IOException {
                checkHistory(candidate, guard);
            }

            @Override
            public void settleLoss(SourceWorkspaceState state, SourceWorkspaceRecovery.Loss loss) {
                var integration = integrations.getIfAvailable();
                if (integration == null) {
                    throw new IllegalStateException("未配置源码丢失后的业务结算处理器");
                }
                integration.settleLoss(state, loss);
            }

            @Override
            public void settleLostBuilds(SourceWorkspaceState state, List<SourceWorkspaceRecovery.BuildStopProof> stops) {
                var integration = integrations.getIfAvailable();
                if (integration == null) {
                    throw new IllegalStateException("未配置构建停止证明的业务结算处理器");
                }
                integration.settleLostBuilds(state, stops);
            }
        });
    }

    @Bean
    @ConditionalOnProperty(name = "paimeng.source.cos.cleanup.enabled", havingValue = "true")
    SourceBackupCleanup sourceBackupCleanup(DataSource dataSource, WorkspaceProperties workspace,
                                            SourceWorkspaceStore states, WriteBarrier barrier,
                                            PrivateObjectCleanup objects, Environment environment) {
        Duration retention = Duration.parse(environment.getRequiredProperty("paimeng.source.cos.cleanup.retention"));
        return new SourceBackupCleanup(dataSource, new SourceWorkspace(workspace.getSourceRootDir()), states,
                barrier, objects, retention);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnExpression("${paimeng.source.backup.schedule-enabled:false} && !${paimeng.source.recovery.operator-mode:false}")
    static class Scheduling {
        @Bean
        SourceBackupPolling sourceBackupPolling(ObjectProvider<SourceBackupService> backup,
                ObjectProvider<SourceDeletion> deletion, ObjectProvider<SourceWorkspaceRecovery> recovery,
                ObjectProvider<SourceBackupCleanup> cleanup, WorkspaceProperties workspace, Environment environment) {
            return new SourceBackupPolling(backup, deletion, recovery, cleanup, workspace,
                    environment.getProperty("paimeng.source.backup.reclaim-enabled", Boolean.class, false));
        }
    }
}
