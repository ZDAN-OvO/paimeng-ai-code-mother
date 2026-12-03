package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Temporary;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Tombstone;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Deletion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class SourceDeletion implements Deletion {

    private final SourceBackupService service;
    private final SourceBackupRepository db;
    private final SiteDeletion site;

    public SourceDeletion(SourceBackupService service, SiteDeletion site) {
        this.service = Objects.requireNonNull(service);
        this.db = service.db;
        this.site = Objects.requireNonNull(site);
    }

    @FunctionalInterface
    public interface SiteDeletion {
        /** 按墓碑重放站点停用，确认没有待结算的发布之后返回 true。 */
        boolean quiesceAndDisable(SourceWorkspaceState tombstone, Ticket ticket) throws IOException;
    }

    public List<Long> due(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("领取上限必须为正数");
        }
        return db.jdbc.queryForList("""
                SELECT w.app_id FROM public.app_source_workspace w JOIN public.app a ON a.id = w.app_id
                WHERE w.workspace_status = 'DELETING' AND a."isDelete" = 0
                ORDER BY w.deletion_requested_at LIMIT ?
                """, Long.class, limit);
    }

    public boolean resume(long appId) throws IOException {
        var state = service.states.findDeletion(appId).orElse(null);
        if (state == null || service.states.deletionCompleted(state)) {
            return false;
        }
        try (Ticket ticket = service.barrier.recover("source.deletion:" + appId)) {
            return ticket != null && continueIfReady(state, ticket);
        }
    }

    @Override
    public void continueDeletion(SourceWorkspaceState tombstone, Ticket ticket) {
        try {
            continueIfReady(tombstone, ticket);
        } catch (IOException unavailable) {
            throw new BusinessException(40902, "应用删除办理中，请稍后重试");
        }
    }

    public boolean continueIfReady(SourceWorkspaceState tombstone, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        if (tombstone.status() != Status.DELETING) {
            throw new IllegalArgumentException("需要已经登记的源码删除意图");
        }
        return db.runExclusive(tombstone.appId(), () -> {
            if (service.states.deletionCompleted(tombstone)) {
                return true;
            }
            String key = service.tombstoneKey(tombstone);
            persistIntent(tombstone, key);
            verifyTombstone(tombstone, key);
            if (!service.drainDeletedBackup(tombstone.appId()) || !site.quiesceAndDisable(tombstone, ticket)) {
                return false;
            }
            return finish(tombstone);
        });
    }

    private void requireCurrentTombstone(SourceWorkspaceState tombstone) {
        SourceBackupRepository.require(service.states.findDeletion(tombstone.appId())
                .filter(tombstone::equals).isPresent());
    }

    private void persistIntent(SourceWorkspaceState tombstone, String key) throws IOException {
        service.lock(tombstone.appId(), workspace -> {
            requireCurrentTombstone(tombstone);
            db.jdbc.update("""
                    INSERT INTO public.app_source_tombstone(app_id, repository_id, generation, deletion_requested_at,
                        object_key) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (app_id, repository_id) DO NOTHING
                    """, tombstone.appId(), tombstone.repositoryId(), tombstone.generation(),
                    tombstone.deletionRequestedAt().atOffset(java.time.ZoneOffset.UTC), key);
            SourceBackupRepository.require(Boolean.TRUE.equals(db.jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM public.app_source_tombstone
                        WHERE app_id = ? AND repository_id = ? AND generation = ?
                          AND deletion_requested_at = ? AND object_key = ?)
                    """, Boolean.class, tombstone.appId(), tombstone.repositoryId(), tombstone.generation(),
                    tombstone.deletionRequestedAt().atOffset(java.time.ZoneOffset.UTC), key)));
            return null;
        });
    }

    private void verifyTombstone(SourceWorkspaceState tombstone, String key) throws IOException {
        byte[] body = BackupFiles.json(new Tombstone(1, tombstone.appId(), tombstone.repositoryId(),
                tombstone.generation(), tombstone.deletionRequestedAt().toString()));
        var fingerprint = BackupFiles.fingerprint(body);
        try {
            BackupFiles.fetch(service.objects, key, fingerprint, null, BackupFiles.MAX_MANIFEST_BYTES);
        } catch (NoSuchFileException missing) {
            try (Temporary temp = service.files.temporary("tombstone", BackupFiles.MAX_MANIFEST_BYTES)) {
                var source = Files.write(temp.path().resolve("tombstone.json"), body);
                IOException writeFailure = null;
                try {
                    service.objects.create(key, source);
                } catch (IOException unknown) {
                    writeFailure = unknown;
                }
                try {
                    BackupFiles.fetch(service.objects, key, fingerprint, null, BackupFiles.MAX_MANIFEST_BYTES);
                } catch (IOException readFailure) {
                    if (writeFailure != null) {
                        readFailure.addSuppressed(writeFailure);
                    }
                    throw readFailure;
                }
            }
        }
        service.lock(tombstone.appId(), workspace -> {
            requireCurrentTombstone(tombstone);
            SourceBackupRepository.require(db.jdbc.update("""
                    UPDATE public.app_source_tombstone SET verified_at = COALESCE(verified_at, clock_timestamp())
                    WHERE app_id = ? AND repository_id = ? AND generation = ?
                    """, tombstone.appId(), tombstone.repositoryId(), tombstone.generation()) == 1);
            return null;
        });
    }

    private boolean finish(SourceWorkspaceState tombstone) throws IOException {
        return service.lock(tombstone.appId(), workspace -> {
            requireCurrentTombstone(tombstone);
            if (db.inflight(tombstone.appId()) != null) {
                return false;
            }
            var isolations = db.jdbc.queryForList("""
                    SELECT recovery_id FROM public.app_source_recovery
                    WHERE app_id = ? AND repository_id = ? AND phase = 'ISOLATING'
                    """, UUID.class, tombstone.appId(), tombstone.repositoryId());
            for (UUID id : isolations) {
                workspace.purgeIsolated(id);
            }
            UUID removal = UUID.nameUUIDFromBytes(service.tombstoneKey(tombstone).getBytes(StandardCharsets.UTF_8));
            if (workspace.exists()) {
                workspace.isolate(tombstone.repositoryId(), removal);
            }
            workspace.purgeIsolated(removal);
            return db.transaction(() -> complete(tombstone));
        });
    }

    private boolean complete(SourceWorkspaceState tombstone) {
        SourceBackupRepository.require(db.jdbc.update("""
                UPDATE public.app_source_tombstone SET completed_at = COALESCE(completed_at, clock_timestamp())
                WHERE app_id = ? AND repository_id = ? AND generation = ? AND verified_at IS NOT NULL
                """, tombstone.appId(), tombstone.repositoryId(), tombstone.generation()) == 1);
        db.jdbc.update("""
                UPDATE public.app_source_recovery SET phase = 'CANCELLED'
                WHERE app_id = ? AND repository_id = ? AND phase IN ('ISOLATING', 'RECLAIMED', 'RESTORING', 'NO_BACKUP')
                """, tombstone.appId(), tombstone.repositoryId());
        db.jdbc.update("""
                DELETE FROM public.app_source_backup_ref WHERE app_id = ? AND repository_id = ?
                """, tombstone.appId(), tombstone.repositoryId());
        db.jdbc.update("""
                UPDATE public.app_source_backup_queue SET phase = 'ABANDONED'
                WHERE app_id = ? AND repository_id = ? AND phase = 'QUEUED'
                """, tombstone.appId(), tombstone.repositoryId());
        SourceBackupRepository.require(db.jdbc.update("""
                UPDATE public.app SET "isDelete" = 1 WHERE id = ? AND source_versioned AND "isDelete" = 0
                """, tombstone.appId()) == 1);
        db.jdbc.update("""
                INSERT INTO public.generation_history_deletion (app_id) VALUES (?)
                ON CONFLICT (app_id) DO NOTHING
                """, tombstone.appId());
        return true;
    }
}
