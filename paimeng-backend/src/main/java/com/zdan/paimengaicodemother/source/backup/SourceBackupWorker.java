package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace.BundlePin;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Fingerprint;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Manifest;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Temporary;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.WrongObject;
import com.zdan.paimengaicodemother.source.backup.SourceBackupRepository.Backup;
import com.zdan.paimengaicodemother.source.backup.SourceBackupRepository.Revision;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectStore.CreationRejected;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;

final class SourceBackupWorker {

    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    private final SourceBackupService service;
    private final SourceBackupRepository db;
    private final SourceBackupService.OutboundPolicy policy;

    SourceBackupWorker(SourceBackupService service, SourceBackupService.OutboundPolicy policy) {
        this.service = service;
        this.db = service.db;
        this.policy = policy;
    }

    boolean run(long appId) throws IOException {
        return db.runExclusive(appId, () -> {
            Backup inflight = db.inflight(appId);
            if (inflight != null && service.clock.instant().isBefore(inflight.retryAfter())) {
                return false;
            }
            String operation = "source.backup:" + appId;
            Ticket ticket;
            try {
                ticket = service.barrier.begin(operation);
            } catch (WriteBarrier.Paused paused) {
                if (inflight == null && db.outstandingPuts(appId).isEmpty()) {
                    return false;
                }
                try (Ticket recovery = service.barrier.recover(operation)) {
                    if (recovery == null) {
                        return false;
                    }
                    return inflight == null ? reconcileOutstanding(appId, true) : advance(appId, inflight, false);
                }
            }
            try (ticket) {
                boolean reconciled = reconcileOutstanding(appId, false);
                return advance(appId, inflight, true) || reconciled;
            }
        });
    }

    /** 调用方已持后台应用锁，应用删除只核对已启动的固定键。 */
    boolean drainDeletion(long appId) throws IOException {
        Backup backup = db.inflight(appId);
        if (backup != null) {
            advance(appId, backup, false);
        }
        reconcileOutstanding(appId, true);
        return db.inflight(appId) == null && db.outstandingPuts(appId).isEmpty();
    }

    boolean settleAbsentPut(long appId, UUID backupId, boolean bundle, String evidence) throws IOException {
        return db.runExclusive(appId, () -> {
            Backup backup = db.byId(backupId, false);
            if (backup == null || backup.appId() != appId || !java.util.List.of("STAGED", "RETIRED").contains(backup.phase())) {
                throw new IOException("找不到待结算的固定备份尝试");
            }
            if (!(bundle ? backup.bundleStarted() : backup.manifestStarted())) {
                throw new IOException("固定对象未发起上传");
            }
            if (bundle ? backup.bundleSettled() : backup.manifestSettled()) {
                return true;
            }
            if (service.objects.size(bundle ? backup.bundleKey() : backup.manifestKey()).isPresent()) {
                throw new IOException("固定对象已存在，应按原键回读结算");
            }
            String stem = bundle ? "put_bundle_" : "put_manifest_";
            db.jdbc.update("UPDATE public.app_source_backup SET phase = 'RETIRED', " + stem + "settled = TRUE, "
                    + stem + "absence_evidence = ? WHERE backup_id = ?", evidence, backupId);
            if (db.byId(backupId, false).writesSettled()) {
                BackupFiles.removeTree(service.files.spool(backupId));
            }
            return true;
        });
    }

    private boolean advance(long appId, Backup backup, boolean allowUpload) throws IOException {
        SourceWorkspaceState state = service.states.findVersioned(appId).orElse(null);
        if (backup == null) {
            if (state == null || state.status() != Status.ACTIVE) {
                return false;
            }
            service.requireNoCloudTombstone(state);
            backup = plan(state);
            if (backup == null) {
                return false;
            }
        }
        try {
            if (!allowUpload || !backup.current(state)) {
                settleWithoutUpload(backup);
                return true;
            }
            service.requireNoCloudTombstone(state);
            if (!backup.phase().equals("STAGED")) {
                backup = stage(state, backup);
            }
            releasePin(backup);
            send(backup, true);
            send(backup, false);
            verifyAndFinish(backup);
            BackupFiles.removeTree(service.files.spool(backup.id()));
            return true;
        } catch (PendingPut unknown) {
            // 旧键继续查证。后续尝试使用独立的新键，避免一件未知写入长期阻塞整个队列。
            db.jdbc.update("""
                    UPDATE public.app_source_backup SET phase = 'RETIRED',
                        retry_after = clock_timestamp() + (? * interval '1 second')
                    WHERE backup_id = ? AND phase = 'STAGED'
                    """, RETRY_DELAY.toSeconds(), backup.id());
            throw unknown;
        } catch (OutboundBlocked blocked) {
            retireBlocked(backup);
            throw blocked;
        } catch (WrongObject mismatch) {
            settleWithoutUpload(db.byId(backup.id(), false));
            throw mismatch;
        } catch (IOException | RuntimeException failure) {
            db.jdbc.update("""
                    UPDATE public.app_source_backup
                    SET retry_after = clock_timestamp() + (? * interval '1 second') WHERE backup_id = ?
                    """, RETRY_DELAY.toSeconds(), backup.id());
            throw failure;
        }
    }

    private void retireBlocked(Backup backup) throws IOException {
        settleWithoutUpload(db.byId(backup.id(), false));
        db.jdbc.update("""
                UPDATE public.app_source_backup_queue SET queued_at = clock_timestamp() + interval '5 minutes'
                WHERE app_id = ? AND repository_id = ? AND revision = ? AND phase = 'QUEUED'
                """, backup.appId(), backup.repositoryId(), backup.revision());
    }

    private Backup plan(SourceWorkspaceState state) throws IOException {
        return service.lock(state.appId(), workspace -> {
            service.states.requireActive(state);
            Revision queued = db.latestQueued(state);
            if (queued == null || !db.queuedNow(state, queued.revision())) {
                return null;
            }
            workspace.requireRepository(state.repositoryId());
            if (!queued.commit().equals(workspace.head())) {
                // 本地提交先于数据库收尾。等待该提交按原任务补登记。
                return null;
            }
            UUID id = UUID.randomUUID();
            String key = service.prefix + "/backups/" + state.appId() + "/" + state.repositoryId() + "/" + id;
            db.jdbc.update("""
                    INSERT INTO public.app_source_backup(backup_id, app_id, repository_id, generation, revision,
                        head, retained, bundle_key, manifest_key, phase)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'PINNING')
                    """, id, state.appId(), state.repositoryId(), state.generation(), queued.revision(), queued.commit(),
                    BackupFiles.jsonText(workspace.retainedCommits()), key + "/source.bundle", key + "/manifest.json");
            return db.byId(id, false);
        });
    }

    private Backup stage(SourceWorkspaceState state, Backup backup) throws IOException {
        BundlePin pin = service.lock(state.appId(), workspace -> {
            service.states.requireActive(state);
            workspace.requireRepository(backup.repositoryId());
            BundlePin fixed = pin(workspace, backup);
            int changed = db.jdbc.update("""
                    UPDATE public.app_source_backup SET git_manifest = ?, phase = 'PINNED'
                    WHERE backup_id = ? AND phase IN ('PINNING', 'PINNED')
                    """, BackupFiles.jsonText(fixed.manifest()), backup.id());
            SourceBackupRepository.require(changed == 1);
            return fixed;
        });
        Path spool = service.files.spool(backup.id());
        Path bundle = spool.resolve("source.bundle");
        if (!Files.exists(bundle, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            BackupFiles.requireSpace(spool, service.limits.bundleBytes());
            pin.writeBundle(bundle);
        }
        Fingerprint fingerprint;
        try {
            fingerprint = BackupFiles.fingerprint(bundle, service.limits.bundleBytes());
        } catch (WrongObject oversize) {
            throw new OutboundBlocked("全量源码包超过本次磁盘预算", oversize);
        }
        try (Temporary candidate = service.files.temporary("outbound", service.limits.verificationBytes())) {
            candidate.workspace().withLock(Long.toString(state.appId()), locked -> {
                locked.restore(state.repositoryId(), bundle, pin.manifest());
                policy.check(locked);
                return null;
            });
        }
        byte[] manifest = BackupFiles.json(new Manifest(1, state.appId(), state.repositoryId(), backup.revision(),
                backup.generation(), backup.bundleKey(), fingerprint, pin.manifest()));
        if (manifest.length > BackupFiles.MAX_MANIFEST_BYTES) {
            throw new IOException("恢复清单超过大小上限");
        }
        Fingerprint manifestFingerprint = BackupFiles.fingerprint(manifest);
        db.jdbc.update("""
                UPDATE public.app_source_backup
                SET bundle_bytes = ?, bundle_sha = ?, manifest_bytes = ?, manifest_sha = ?, phase = 'STAGED'
                WHERE backup_id = ? AND phase = 'PINNED'
                """, fingerprint.bytes(), fingerprint.sha256(), manifestFingerprint.bytes(),
                manifestFingerprint.sha256(), backup.id());
        return db.byId(backup.id(), false);
    }

    private static BundlePin pin(LockedWorkspace workspace, Backup backup) throws IOException {
        return workspace.pinBundle(backup.id(), backup.head(), BackupFiles.retained(backup.retained()));
    }

    private void releasePin(Backup backup) throws IOException {
        service.lock(backup.appId(), workspace -> {
            if (workspace.exists() && workspace.repositoryId().equals(backup.repositoryId())) {
                if (backup.gitManifest() != null) {
                    workspace.releaseBundle(BackupFiles.gitManifest(backup.gitManifest()));
                } else if (workspace.containsCommit(backup.head())) {
                    // PINNING 提交后，Git 引用与 PG 清单写入之间也可能重启。
                    workspace.releaseBundle(pin(workspace, backup).manifest());
                }
            }
            return null;
        });
    }

    private void send(Backup backup, boolean bundle) throws IOException {
        String key = bundle ? backup.bundleKey() : backup.manifestKey();
        Fingerprint expected = bundle ? backup.bundle() : backup.manifest();
        if (probe(backup, bundle)) {
            return;
        }
        boolean started = bundle ? backup.bundleStarted() : backup.manifestStarted();
        if (started) {
            // 缺失只能说明当前尚不可读。重发会留下两个可能延迟完成的 PUT。
            throw new PendingPut();
        }
        Path source = service.files.spool(backup.id()).resolve(bundle ? "source.bundle" : "manifest.json");
        if (!bundle && !Files.exists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            var manifest = new Manifest(1, backup.appId(), backup.repositoryId(), backup.revision(), backup.generation(),
                    backup.bundleKey(), backup.bundle(), BackupFiles.gitManifest(backup.gitManifest()));
            Files.write(source, BackupFiles.json(manifest), StandardOpenOption.CREATE_NEW);
        }
        try {
            if (!BackupFiles.fingerprint(source, expected.bytes()).equals(expected)) {
                throw new WrongObject();
            }
        } catch (NoSuchFileException missing) {
            if (!bundle || backup.bundleStarted()) {
                throw missing;
            }
            settleWithoutUpload(backup);
            throw missing;
        }
        boolean authorized = service.lock(backup.appId(), workspace -> {
            SourceWorkspaceState current = service.states.findVersioned(backup.appId()).orElse(null);
            if (!backup.current(current)) {
                return false;
            }
            String column = bundle ? "put_bundle_started" : "put_manifest_started";
            return db.jdbc.update("UPDATE public.app_source_backup SET " + column
                    + " = TRUE WHERE backup_id = ? AND phase = 'STAGED' AND NOT " + column, backup.id()) == 1;
        });
        if (!authorized) {
            throw new IOException("应用状态变化，停止上传并保留原键用于结算");
        }
        try {
            service.objects.create(key, source);
        } catch (CreationRejected rejected) {
            String stem = bundle ? "put_bundle_" : "put_manifest_";
            db.jdbc.update("UPDATE public.app_source_backup SET " + stem + "started = FALSE"
                    + " WHERE backup_id = ? AND phase = 'STAGED' AND NOT " + stem + "settled", backup.id());
            throw rejected;
        } catch (IOException unknown) {
            try {
                if (!probe(db.byId(backup.id(), false), bundle)) {
                    throw new NoSuchFileException(key);
                }
            } catch (IOException unavailable) {
                if (unavailable instanceof WrongObject) {
                    unavailable.addSuppressed(unknown);
                    throw unavailable;
                }
                unknown.addSuppressed(unavailable);
                throw unknown;
            }
            return;
        }
        if (!probe(db.byId(backup.id(), false), bundle)) {
            throw new IOException("固定对象上传后尚无法读回");
        }
    }

    private boolean probe(Backup backup, boolean bundle) throws IOException {
        String key = bundle ? backup.bundleKey() : backup.manifestKey();
        Fingerprint expected = bundle ? backup.bundle() : backup.manifest();
        long limit = bundle ? service.limits.bundleBytes() : BackupFiles.MAX_MANIFEST_BYTES;
        try {
            BackupFiles.fetch(service.objects, key, expected, null, limit);
        } catch (NoSuchFileException missing) {
            return false;
        } catch (WrongObject mismatch) {
            if (service.objects.size(key).isPresent()) {
                markSettled(backup.id(), bundle);
            } else {
                throw new IOException("对象回读截断，当前状态无法确认", mismatch);
            }
            throw mismatch;
        }
        markSettled(backup.id(), bundle);
        return true;
    }

    private void markSettled(UUID id, boolean bundle) {
        String stem = bundle ? "put_bundle_" : "put_manifest_";
        db.jdbc.update("UPDATE public.app_source_backup SET " + stem + "started = TRUE, "
                + stem + "settled = TRUE WHERE backup_id = ? AND phase IN ('STAGED', 'RETIRED')", id);
    }

    private void settleWithoutUpload(Backup backup) throws IOException {
        releasePin(backup);
        if (backup.bundleStarted() && !backup.bundleSettled()) {
            probeForRetirement(backup, true);
        }
        if (backup.manifestStarted() && !backup.manifestSettled()) {
            probeForRetirement(backup, false);
        }
        if (db.byId(backup.id(), false).writesSettled()) {
            db.jdbc.update("""
                    UPDATE public.app_source_backup SET phase = 'RETIRED'
                    WHERE backup_id = ? AND phase IN ('PINNING', 'PINNED', 'STAGED')
                    """, backup.id());
            BackupFiles.removeTree(service.files.spool(backup.id()));
        } else {
            throw new IOException("已发起的对象写入尚无法确认，保留原键和待结算状态");
        }
    }

    private void probeForRetirement(Backup backup, boolean bundle) throws IOException {
        try {
            probe(backup, bundle);
        } catch (WrongObject mismatch) {
            // 固定键下已有完整对象，内容不符的尝试只能退休。
        }
    }

    private boolean reconcileOutstanding(long appId, boolean force) throws IOException {
        boolean processed = false;
        for (Backup backup : db.outstandingPuts(appId)) {
            if (!force && service.clock.instant().isBefore(backup.retryAfter())) {
                continue;
            }
            try {
                if (backup.bundleStarted() && !backup.bundleSettled()) {
                    probeForRetirement(backup, true);
                }
                if (backup.manifestStarted() && !backup.manifestSettled()) {
                    probeForRetirement(backup, false);
                }
                if (db.byId(backup.id(), false).writesSettled()) {
                    BackupFiles.removeTree(service.files.spool(backup.id()));
                    processed = true;
                }
            } catch (IOException unavailable) {
                if (force) {
                    throw unavailable;
                }
            } finally {
                db.jdbc.update("""
                        UPDATE public.app_source_backup
                        SET retry_after = clock_timestamp() + (? * interval '1 second') WHERE backup_id = ?
                        """, RETRY_DELAY.toSeconds(), backup.id());
            }
        }
        return processed;
    }

    private void verifyAndFinish(Backup backup) throws IOException {
        try (Temporary candidate = service.files.temporary("verification", service.limits.verificationBytes())) {
            service.downloadAndValidate(backup, candidate);
            var covered = new ArrayList<Revision>();
            var queued = db.queued(backup);
            candidate.workspace().withLock(Long.toString(backup.appId()), locked -> {
                for (Revision revision : queued) {
                    if (locked.containsCommit(revision.commit())) {
                        covered.add(revision);
                    }
                }
                return null;
            });
            service.lock(backup.appId(), workspace -> db.transaction(() -> {
                SourceWorkspaceState current = service.states.findVersioned(backup.appId()).orElse(null);
                Backup attempt = db.byId(backup.id(), true);
                if (!attempt.phase().equals("STAGED") || !attempt.bundleSettled() || !attempt.manifestSettled()) {
                    throw new IllegalStateException("备份尝试未完成原键结算");
                }
                if (!backup.current(current)) {
                    db.jdbc.update("UPDATE public.app_source_backup SET phase = 'RETIRED' WHERE backup_id = ?", backup.id());
                    return null;
                }
                db.jdbc.update("""
                        UPDATE public.app_source_backup SET phase = 'VERIFIED', verified_at = clock_timestamp()
                        WHERE backup_id = ?
                        """, backup.id());
                for (Revision revision : covered) {
                    db.jdbc.update("""
                            UPDATE public.app_source_backup_queue SET phase = 'COVERED'
                            WHERE app_id = ? AND repository_id = ? AND revision = ? AND commit_id = ? AND phase = 'QUEUED'
                            """, backup.appId(), backup.repositoryId(), revision.revision(), revision.commit());
                }
                return null;
            }));
        }
    }

    private static final class PendingPut extends IOException {
        PendingPut() {
            super("固定对象写入结果待确认");
        }
    }

    static final class OutboundBlocked extends IOException {
        OutboundBlocked() {
            super("待出站源码历史触发内容检查，需授权处置");
        }

        OutboundBlocked(String message, IOException cause) {
            super(message, cause);
        }
    }
}
