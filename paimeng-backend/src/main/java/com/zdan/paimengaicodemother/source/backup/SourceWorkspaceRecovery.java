package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Temporary;
import com.zdan.paimengaicodemother.source.backup.SourceBackupRepository.Backup;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Restore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.IntSupplier;

public final class SourceWorkspaceRecovery implements Restore {

    private final SourceBackupService service;
    private final SourceBackupRepository db;
    private final RecoveryIntegration integration;

    public SourceWorkspaceRecovery(SourceBackupService service, RecoveryIntegration integration) {
        this.service = Objects.requireNonNull(service);
        this.db = service.db;
        this.integration = Objects.requireNonNull(integration);
    }

    public interface RecoveryIntegration {
        /** 在源码锁内确认没有待恢复的源码写意图。 */
        boolean canReclaim(SourceWorkspaceState active);

        default void validateRestored(SourceWorkspaceState target, LockedWorkspace candidate) throws IOException {
        }

        /** 在恢复接回的同数据源事务内切换持久草稿指针，按需要结算历史任务和过期预览。 */
        void settleLoss(SourceWorkspaceState fenced, Loss recoveryPoint);

        /** 在持久丢卷意图内核对并结算已证实停止的旧构建。 */
        default void settleLostBuilds(SourceWorkspaceState fenced, List<BuildStopProof> buildStops) {
        }
    }

    public record BuildStopProof(UUID proofId, UUID buildId, long sourceGeneration, String daemonId,
                                 String evidenceSha256) {
        public BuildStopProof {
            Objects.requireNonNull(proofId);
            Objects.requireNonNull(buildId);
            if (sourceGeneration <= 0 || daemonId == null || !daemonId.matches("[A-Za-z0-9:._-]{1,128}")
                    || evidenceSha256 == null || !evidenceSha256.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("构建停止证明的代次、Docker daemon 或证据摘要无效");
            }
        }
    }

    public record Loss(String commit, long restoredRevision, long formerRevision, List<BuildStopProof> buildStops) {
        public Loss {
            buildStops = List.copyOf(buildStops);
        }

        public Loss(String commit, long restoredRevision, long formerRevision) {
            this(commit, restoredRevision, formerRevision, List.of());
        }
    }

    public record Access(SourceWorkspaceState state, Instant lastAccessAt) {
    }

    List<Access> eligibleByAccess() {
        return db.jdbc.query("""
                SELECT w.app_id, w.owner_id, w.repository_id, w.workspace_generation,
                    GREATEST(w.last_access_at,
                        (SELECT MAX(t.created_at) FROM public.generation_task t WHERE t.app_id = w.app_id),
                        (SELECT MAX(c.created_at) FROM public.app_source_confirmation c
                            WHERE c.app_id = w.app_id)) AS last_access
                FROM public.app_source_workspace w JOIN public.app a ON a.id = w.app_id
                WHERE w.workspace_status = 'ACTIVE' AND a."isDelete" = 0
                    AND EXISTS (SELECT 1 FROM public.app_source_backup b WHERE b.app_id = w.app_id
                        AND b.repository_id = w.repository_id AND b.phase = 'VERIFIED')
                """, (row, ordinal) -> new Access(new SourceWorkspaceState(
                        row.getLong("app_id"), row.getLong("owner_id"), row.getObject("repository_id", UUID.class),
                        row.getLong("workspace_generation"), Status.ACTIVE, null),
                        row.getObject("last_access", OffsetDateTime.class).toInstant()));
    }

    /** 按最近有效访问时间从旧到新。在实际使用率降到 70% 时停止。 */
    public int reclaimAtWatermark(List<Access> applications, IntSupplier usedPercent) throws IOException {
        if (usedPercent.getAsInt() < 80) {
            return 0;
        }
        int reclaimed = 0;
        for (Access access : applications.stream().sorted(Comparator.comparing(Access::lastAccessAt)).toList()) {
            if (usedPercent.getAsInt() <= 70) {
                break;
            }
            try (Ticket ticket = service.barrier.begin("source.reclaim:" + access.state().appId())) {
                if (reclaim(access.state(), ticket)) {
                    reclaimed++;
                }
            } catch (WriteBarrier.Paused paused) {
                break;
            } catch (IOException | BusinessException unavailable) {
                org.slf4j.LoggerFactory.getLogger(SourceWorkspaceRecovery.class).warn(
                        "工作区未回收，appId={}，异常={}", access.state().appId(), unavailable.getClass().getSimpleName());
            }
        }
        return reclaimed;
    }

    public boolean reclaim(SourceWorkspaceState active, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        if (active.status() != Status.ACTIVE) {
            return false;
        }
        return db.runExclusive(active.appId(), () -> {
            if (db.inflight(active.appId()) != null) {
                return false;
            }
            String head = service.lock(active.appId(), workspace -> {
                service.states.requireActive(active);
                workspace.requireRepository(active.repositoryId());
                if (!canReclaim(active) || workspace.hasBundlePins() || !workspace.isClean()) {
                    return null;
                }
                return workspace.head();
            });
            if (head == null) {
                return false;
            }
            service.requireNoCloudTombstone(active);
            for (Backup backup : db.verified(active)) {
                if (backup.head().equals(head) && reclaimWithBackup(active, ticket, backup)) {
                    return true;
                }
            }
            return false;
        });
    }

    private boolean reclaimWithBackup(SourceWorkspaceState active, Ticket ticket, Backup backup) throws IOException {
        try (Temporary candidate = service.files.temporary("verification", service.limits.verificationBytes())) {
            service.downloadAndValidate(backup, candidate);
        } catch (IOException unverified) {
            return false;
        }
        var retained = BackupFiles.retained(backup.retained());
        return db.runWithAdmission(active.appId(), () -> service.lock(active.appId(), workspace -> {
            service.states.requireActive(active);
            workspace.requireRepository(active.repositoryId());
            if (!canReclaim(active) || workspace.hasBundlePins() || !workspace.isClean()
                    || !backup.head().equals(workspace.head()) || !workspace.retainedCommits().equals(retained)) {
                return false;
            }
            Recovery intent = db.transaction(() -> register(active, backup, "ISOLATING", null, ticket));
            if (intent == null) {
                return false;
            }
            workspace.isolate(active.repositoryId(), intent.id());
            workspace.purgeIsolated(intent.id());
            mark(intent.id(), "ISOLATING", "RECLAIMED");
            return true;
        }));
    }

    private boolean canReclaim(SourceWorkspaceState active) {
        return !Boolean.TRUE.equals(db.jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.generation_task
                    WHERE app_id = ? AND status IN ('RUNNING', 'COMMITTING'))
                """, Boolean.class, active.appId())) && integration.canReclaim(active);
    }

    /**
     * 经授权的整卷丢失入口。调用方须先隔离已失效卷及旧节点，然后使用新卷实例检查并提升代次。
     * 返回恢复点是否可用。没有首个已验证备份时仍持久围栏，新卷不会初始化空历史。
     */
    public boolean fenceLostVolume(SourceWorkspaceState active, Ticket ticket) throws IOException {
        return fenceLostVolume(active, List.of(), ticket);
    }

    public boolean fenceLostVolume(SourceWorkspaceState active, List<BuildStopProof> buildStops, Ticket ticket)
            throws IOException {
        Objects.requireNonNull(ticket);
        List<BuildStopProof> proofs = combineProofs(List.of(), buildStops, active.generation());
        return db.runExclusive(active.appId(), () -> {
            service.states.requireActive(active);
            service.requireNoCloudTombstone(active);
            Backup selected = null;
            List<Backup> verified = db.verified(active);
            for (Backup backup : verified) {
                try (Temporary candidate = service.files.temporary("restore", service.limits.restoreBytes())) {
                    service.downloadAndValidate(backup, candidate);
                    selected = backup;
                    break;
                } catch (IOException unavailable) {
                    // 逐个验证，选择能够证明完整的最近恢复点。
                }
            }
            if (selected == null && !verified.isEmpty()) {
                throw new IOException("已登记的恢复点暂时均无法校验");
            }
            Backup backup = selected;
            return service.lock(active.appId(), workspace -> {
                service.states.requireActive(active);
                if (workspace.exists()) {
                    throw new IOException("整卷恢复要求目标工作区为空");
                }
                long latest = db.maxRevision(active);
                long restored = backup == null ? 0 : backup.revision();
                Loss loss = new Loss(backup == null ? null : backup.head(), restored, latest, proofs);
                Recovery registered = db.transaction(() -> {
                    Recovery intent = register(active, backup, backup == null ? "NO_BACKUP" : "RECLAIMED", loss, ticket);
                    if (intent != null) {
                        db.jdbc.update("""
                                UPDATE public.app_source_backup_queue SET phase = 'ABANDONED'
                                WHERE app_id = ? AND repository_id = ? AND generation = ? AND phase = 'QUEUED'
                                """, active.appId(), active.repositoryId(), active.generation());
                        if (backup == null) {
                            integration.settleLoss(service.states.requireLive(active.appId()), loss);
                        }
                    }
                    return intent;
                });
                return registered != null && backup != null;
            });
        });
    }

    public boolean addBuildStopProofs(SourceWorkspaceState state, List<BuildStopProof> buildStops, Ticket ticket)
            throws IOException {
        Objects.requireNonNull(ticket);
        if (buildStops.isEmpty()) {
            throw new IllegalArgumentException("需要已有构建停止证明");
        }
        return db.runExclusive(state.appId(), () -> service.lock(state.appId(), workspace -> {
            service.states.requireCurrent(state);
            long oldGeneration = buildStops.getFirst().sourceGeneration();
            if (oldGeneration >= state.generation()) {
                throw new IOException("构建停止证明所指的源码代次尚未围栏");
            }
            var fenced = new SourceWorkspaceState(state.appId(), state.ownerId(), state.repositoryId(),
                    oldGeneration + 1, Status.RECLAIMED, null);
            Recovery recovery = intent(fenced);
            if (recovery == null || recovery.loss() == null || "CANCELLED".equals(recovery.phase())) {
                throw new IOException("找不到对应代次的持久整卷丢失意图");
            }
            var proofs = combineProofs(recovery.loss().buildStops(), buildStops, oldGeneration);
            return db.transaction(() -> {
                db.jdbc.update("""
                        UPDATE public.app_source_recovery SET build_stop_proofs = CAST(? AS jsonb)
                        WHERE recovery_id = ?
                        """, BackupFiles.buildStopsText(proofs), recovery.id());
                integration.settleLostBuilds(fenced, proofs);
                return true;
            });
        }));
    }

    private static List<BuildStopProof> combineProofs(List<BuildStopProof> recorded, List<BuildStopProof> supplied,
                                                      long oldGeneration) {
        var proofs = new LinkedHashMap<UUID, BuildStopProof>();
        recorded.forEach(proof -> proofs.put(proof.buildId(), proof));
        for (BuildStopProof proof : supplied) {
            if (proof.sourceGeneration() != oldGeneration) {
                throw new IllegalArgumentException("构建停止证明不属于被围栏的源码代次");
            }
            BuildStopProof existing = proofs.putIfAbsent(proof.buildId(), proof);
            if (existing != null && !existing.equals(proof)) {
                throw new IllegalArgumentException("构建已有不同的停止证明");
            }
        }
        return List.copyOf(proofs.values());
    }

    private Recovery register(SourceWorkspaceState active, Backup backup, String phase, Loss loss, Ticket ticket) {
        if (backup != null) {
            Backup row = db.byId(backup.id(), true);
            if (!row.boundTo(active) || !row.phase().equals("VERIFIED")) {
                return null;
            }
        }
        UUID id = UUID.randomUUID();
        SourceWorkspaceState fenced = service.states.markReclaimed(active, ticket);
        if (backup != null) {
            db.putRef(backup, id, backup.head(), "RECOVERY");
        }
        db.jdbc.update("""
                INSERT INTO public.app_source_recovery(recovery_id, app_id, repository_id, reclaimed_generation,
                    backup_id, head, lost_after_revision, lost_through_revision, phase, build_stop_proofs)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, id, active.appId(), active.repositoryId(), fenced.generation(), backup == null ? null : backup.id(),
                backup == null ? null : backup.head(), loss == null ? null : loss.restoredRevision(),
                loss == null ? null : loss.formerRevision(), phase,
                loss == null ? "[]" : BackupFiles.buildStopsText(loss.buildStops()));
        return intent(fenced);
    }

    @Override
    public void restore(SourceWorkspaceState reclaimed, Ticket ticket) {
        Objects.requireNonNull(ticket);
        try {
            if (!restoreIfReady(reclaimed, ticket)) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "源码正在恢复，请稍后重试");
            }
        } catch (IOException unavailable) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "源码恢复暂未完成，请稍后重试");
        }
    }

    public boolean restoreIfReady(SourceWorkspaceState reclaimed, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        return db.runExclusive(reclaimed.appId(), () -> resume(reclaimed, ticket, true));
    }

    List<SourceWorkspaceState> dueInFlight(int limit) {
        return db.jdbc.queryForList("""
                SELECT w.app_id FROM public.app_source_recovery r
                JOIN public.app_source_workspace w ON w.app_id = r.app_id AND w.repository_id = r.repository_id
                    AND w.workspace_generation = r.reclaimed_generation
                WHERE w.workspace_status = 'RECLAIMED' AND r.phase IN ('ISOLATING', 'RESTORING')
                ORDER BY r.created_at LIMIT ?
                """, Long.class, limit).stream().flatMap(appId -> service.states.findVersioned(appId).stream()).toList();
    }

    /** 暂停写入期间只继续已经领取的回收及恢复。 */
    public boolean resumeInFlight(SourceWorkspaceState reclaimed) throws IOException {
        return db.runExclusive(reclaimed.appId(), () -> {
            Recovery intent = intent(reclaimed);
            if (intent == null || !List.of("ISOLATING", "RESTORING").contains(intent.phase())) {
                return false;
            }
            try (Ticket ticket = service.barrier.recover("source.recovery:" + reclaimed.appId())) {
                return ticket != null && resume(reclaimed, ticket, false);
            }
        });
    }

    private boolean resume(SourceWorkspaceState reclaimed, Ticket ticket, boolean allowNew) throws IOException {
        service.states.requireCurrent(reclaimed);
        Recovery intent = intent(reclaimed);
        if (reclaimed.status() != Status.RECLAIMED || intent == null || "NO_BACKUP".equals(intent.phase())) {
            throw new IOException("没有可用的已验证源码恢复点");
        }
        service.requireNoCloudTombstone(reclaimed);
        if ("ISOLATING".equals(intent.phase())) {
            service.lock(reclaimed.appId(), workspace -> {
                service.states.requireCurrent(reclaimed);
                workspace.isolate(reclaimed.repositoryId(), intent.id());
                workspace.purgeIsolated(intent.id());
                mark(intent.id(), "ISOLATING", "RECLAIMED");
                return null;
            });
            if (!allowNew) {
                return true;
            }
        }
        Backup backup = service.lock(reclaimed.appId(), workspace -> {
            service.states.requireCurrent(reclaimed);
            return db.transaction(() -> {
                Backup row = db.byId(intent.backupId(), true);
                SourceBackupRepository.require(row.boundTo(reclaimed) && row.head().equals(intent.head())
                        && "VERIFIED".equals(row.phase()) && db.hasRecoveryRef(row, intent.id()));
                if (!"RESTORING".equals(intent.phase())) {
                    mark(intent.id(), "RECLAIMED", "RESTORING");
                }
                return row;
            });
        });
        try (Temporary candidate = service.files.temporary("restore", service.limits.restoreBytes())) {
            Path bundle = service.downloadAndValidate(backup, candidate);
            candidate.workspace().withLock(Long.toString(reclaimed.appId()), locked -> {
                integration.validateRestored(reclaimed, locked);
                return null;
            });
            service.requireNoCloudTombstone(reclaimed);
            return service.lock(reclaimed.appId(), workspace -> {
                service.states.requireCurrent(reclaimed);
                var manifest = BackupFiles.gitManifest(backup.gitManifest());
                if (!workspace.exists()) {
                    workspace.restore(reclaimed.repositoryId(), bundle, manifest);
                }
                workspace.requireRepository(reclaimed.repositoryId());
                if (!intent.head().equals(workspace.head()) || !workspace.isClean()
                        || !workspace.retainedCommits().equals(BackupFiles.retained(backup.retained()))) {
                    throw new IOException("接回的工作区与恢复点不一致");
                }
                return db.transaction(() -> {
                    Backup held = db.byId(backup.id(), true);
                    SourceBackupRepository.require("VERIFIED".equals(held.phase()));
                    if (intent.loss() != null) {
                        integration.settleLoss(reclaimed, intent.loss());
                    }
                    service.states.markRestored(reclaimed, ticket);
                    mark(intent.id(), "RESTORING", "RESTORED");
                    db.jdbc.update("""
                            DELETE FROM public.app_source_backup_ref
                            WHERE app_id = ? AND repository_id = ? AND ref_id = ? AND kind = 'RECOVERY'
                            """, reclaimed.appId(), reclaimed.repositoryId(), intent.id());
                    return true;
                });
            });
        }
    }

    private Recovery intent(SourceWorkspaceState state) {
        return db.jdbc.query("""
                SELECT recovery_id, backup_id, head, phase, lost_after_revision, lost_through_revision, build_stop_proofs
                FROM public.app_source_recovery WHERE app_id = ? AND repository_id = ? AND reclaimed_generation = ?
                """, (row, index) -> {
            String head = row.getString("head");
            Long after = row.getObject("lost_after_revision", Long.class);
            Loss loss = after == null ? null : new Loss(head, after, row.getLong("lost_through_revision"),
                    BackupFiles.buildStops(row.getString("build_stop_proofs")));
            return new Recovery(row.getObject("recovery_id", UUID.class), row.getObject("backup_id", UUID.class),
                    head, row.getString("phase"), loss);
        }, state.appId(), state.repositoryId(), state.generation()).stream().findFirst().orElse(null);
    }

    private void mark(UUID intent, String from, String to) {
        SourceBackupRepository.require(db.jdbc.update("""
                UPDATE public.app_source_recovery SET phase = ? WHERE recovery_id = ? AND phase = ?
                """, to, intent, from) == 1);
    }

    private record Recovery(UUID id, UUID backupId, String head, String phase, Loss loss) {
    }
}
