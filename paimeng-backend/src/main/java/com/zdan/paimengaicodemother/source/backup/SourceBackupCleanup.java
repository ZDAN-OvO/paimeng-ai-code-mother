package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.backup.SourceBackupRepository.Backup;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectCleanup;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;

/** 独立清理角色只需要受管包的 HEAD 和 DELETE 权限。配置的保留期由部署方批准。 */
public final class SourceBackupCleanup {

    private final SourceBackupRepository db;
    private final SourceWorkspace volume;
    private final SourceWorkspaceStore states;
    private final WriteBarrier barrier;
    private final PrivateObjectCleanup objects;
    private final Duration deletionRetention;

    public SourceBackupCleanup(DataSource dataSource, SourceWorkspace volume, SourceWorkspaceStore states,
                               WriteBarrier barrier, PrivateObjectCleanup objects, Duration deletionRetention) {
        this.db = new SourceBackupRepository(dataSource);
        this.volume = Objects.requireNonNull(volume);
        this.states = Objects.requireNonNull(states);
        this.barrier = Objects.requireNonNull(barrier);
        this.objects = Objects.requireNonNull(objects);
        this.deletionRetention = Objects.requireNonNull(deletionRetention);
        if (deletionRetention.isNegative()) {
            throw new IllegalArgumentException("删除保留期不得为负数");
        }
    }

    public List<UUID> due(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("领取上限必须为正数");
        }
        return db.jdbc.queryForList("""
                SELECT b.backup_id FROM public.app_source_backup b
                JOIN public.app_source_workspace w ON w.app_id = b.app_id AND w.repository_id = b.repository_id
                LEFT JOIN public.app_source_tombstone t ON t.app_id = b.app_id AND t.repository_id = b.repository_id
                WHERE b.retry_after <= clock_timestamp() AND (b.phase = 'DELETE_PENDING' OR (
                    b.phase IN ('VERIFIED', 'RETIRED')
                    AND (NOT b.put_bundle_started OR b.put_bundle_settled)
                    AND (NOT b.put_manifest_started OR b.put_manifest_settled)
                    AND NOT EXISTS (SELECT 1 FROM public.app_source_backup_ref r WHERE r.backup_id = b.backup_id)
                    AND ((w.workspace_status <> 'DELETING' AND (b.phase = 'RETIRED' OR EXISTS (
                            SELECT 1 FROM public.app_source_backup n
                            WHERE n.app_id = b.app_id AND n.repository_id = b.repository_id AND n.phase = 'VERIFIED'
                              AND (n.revision, n.verified_at, n.backup_id) > (b.revision, b.verified_at, b.backup_id)
                        ))) OR (t.completed_at IS NOT NULL
                            AND t.completed_at + (? * interval '1 second') <= clock_timestamp()))
                )) ORDER BY (b.phase = 'DELETE_PENDING') DESC, b.retry_after, b.created_at LIMIT ?
                """, UUID.class, deletionRetention.toSeconds(), limit);
    }

    public boolean run(UUID backupId) throws IOException {
        Backup snapshot = db.byId(Objects.requireNonNull(backupId), false);
        if (snapshot == null || "DELETED".equals(snapshot.phase())) {
            return false;
        }
        return db.runExclusive(snapshot.appId(), () -> {
            Backup latest = db.byId(snapshot.id(), false);
            String operation = "source.backup-cleanup:" + backupId;
            if ("DELETE_PENDING".equals(latest.phase())) {
                try (Ticket ticket = barrier.recover(operation)) {
                    return ticket != null && finish(latest);
                }
            }
            try (Ticket ticket = barrier.begin(operation)) {
                Objects.requireNonNull(ticket);
                boolean eligible = volume.withLock(Long.toString(latest.appId()), workspace ->
                        db.transaction(() -> begin(backupId)));
                return eligible && finish(latest);
            } catch (WriteBarrier.Paused paused) {
                return false;
            }
        });
    }

    private boolean begin(UUID backupId) {
        Backup backup = db.byId(backupId, true);
        if (backup == null || !List.of("VERIFIED", "RETIRED").contains(backup.phase())
                || !backup.writesSettled() || db.hasRefs(backupId)) {
            return false;
        }
        var deleting = states.findDeletion(backup.appId());
        if (deleting.isPresent()) {
            if (!backup.boundTo(deleting.get()) || !Boolean.TRUE.equals(db.jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM public.app_source_tombstone
                        WHERE app_id = ? AND repository_id = ? AND completed_at IS NOT NULL
                        AND completed_at + (? * interval '1 second') <= clock_timestamp())
                    """, Boolean.class, backup.appId(), backup.repositoryId(), deletionRetention.toSeconds()))) {
                return false;
            }
        } else {
            var state = states.findVersioned(backup.appId()).orElse(null);
            if (!backup.boundTo(state)) {
                return false;
            }
            if ("VERIFIED".equals(backup.phase())) {
                var available = db.verified(state);
                if (available.isEmpty() || available.getFirst().id().equals(backup.id())) {
                    return false;
                }
            }
        }
        return db.jdbc.update("""
                UPDATE public.app_source_backup SET phase = 'DELETE_PENDING' WHERE backup_id = ?
                """, backupId) == 1;
    }

    private boolean finish(Backup backup) throws IOException {
        try {
            deleteAndCheck(backup.bundleKey());
            deleteAndCheck(backup.manifestKey());
        } catch (IOException failure) {
            db.jdbc.update("""
                    UPDATE public.app_source_backup SET retry_after = clock_timestamp() + interval '30 seconds'
                    WHERE backup_id = ? AND phase = 'DELETE_PENDING'
                    """, backup.id());
            throw failure;
        }
        return volume.withLock(Long.toString(backup.appId()), workspace -> db.transaction(() -> {
            Backup intent = db.byId(backup.id(), true);
            SourceBackupRepository.require("DELETE_PENDING".equals(intent.phase()) && !db.hasRefs(backup.id()));
            return db.jdbc.update("""
                    UPDATE public.app_source_backup SET phase = 'DELETED' WHERE backup_id = ?
                    """, backup.id()) == 1;
        }));
    }

    private void deleteAndCheck(String key) throws IOException {
        if (objects.size(key).isEmpty()) {
            return;
        }
        try {
            objects.delete(key);
        } catch (IOException unknown) {
            try {
                if (objects.size(key).isEmpty()) {
                    return;
                }
            } catch (IOException unavailable) {
                unknown.addSuppressed(unavailable);
            }
            throw unknown;
        }
        if (objects.size(key).isPresent()) {
            throw new IOException("固定备份对象仍可读取，保留删除意图");
        }
    }
}
