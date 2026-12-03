package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.SourceWorkspace.BundleManifest;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Manifest;
import com.zdan.paimengaicodemother.source.backup.BackupFiles.Temporary;
import com.zdan.paimengaicodemother.source.backup.SourceBackupRepository.Backup;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectStore;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;

public final class SourceBackupService {

    public enum BackupStatus {
        VERIFIED, BACKUP_PENDING, BACKUP_UNVERIFIED, CONFIRMATION_EXPIRED
    }

    public record Selection(BackupStatus status, UUID backupId) {
        private static Selection of(BackupStatus status) {
            return new Selection(status, null);
        }
    }

    public record Limits(long bundleBytes, long verificationBytes, long restoreBytes) {
        public Limits {
            if (bundleBytes <= 0 || verificationBytes <= bundleBytes || restoreBytes <= bundleBytes) {
                throw new IllegalArgumentException("需要分别配置全量包、回读和恢复候选的磁盘预算");
            }
        }
    }

    /** 检查指定引用可达的完整待出站历史。拒绝或未完成检查时抛异常，任务保留待处理。 */
    @FunctionalInterface
    public interface OutboundPolicy {
        void check(LockedWorkspace validatedCandidate) throws IOException;
    }

    final SourceBackupRepository db;
    final SourceWorkspace volume;
    final SourceWorkspaceStore states;
    final WriteBarrier barrier;
    final PrivateObjectStore objects;
    final BackupFiles files;
    final Limits limits;
    final Clock clock;
    final String prefix;
    private final SourceBackupWorker worker;
    private final SourceBackupQueue queue;

    public SourceBackupService(DataSource dataSource, SourceWorkspace volume, SourceWorkspaceStore states,
                               WriteBarrier barrier, PrivateObjectStore objects, String prefix, Path stagingRoot,
                               Limits limits, OutboundPolicy outboundPolicy, Clock clock) {
        if (prefix == null || !prefix.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]*(/[a-zA-Z0-9_-][a-zA-Z0-9._-]*)*")
                || prefix.length() > 700) {
            throw new IllegalArgumentException("源码备份对象前缀无效");
        }
        this.db = new SourceBackupRepository(Objects.requireNonNull(dataSource));
        this.volume = Objects.requireNonNull(volume);
        this.states = Objects.requireNonNull(states);
        this.barrier = Objects.requireNonNull(barrier);
        this.objects = Objects.requireNonNull(objects);
        this.prefix = prefix;
        this.files = new BackupFiles(stagingRoot);
        this.limits = Objects.requireNonNull(limits);
        this.clock = Objects.requireNonNull(clock);
        this.queue = new SourceBackupQueue(db, states);
        this.worker = new SourceBackupWorker(this, Objects.requireNonNull(outboundPolicy));
    }

    public void enqueueCommitted(SourceWorkspaceState state, long revision, String commit, Ticket ticket)
            throws IOException {
        lock(state.appId(), workspace -> {
            enqueueCommittedLocked(state, revision, commit, workspace, ticket);
            return null;
        });
    }

    public void reconcileCommitted(SourceWorkspaceState state, long revision, String commit, Ticket ticket)
            throws IOException {
        enqueueCommitted(state, revision, commit, ticket);
    }

    /** 生成收尾已持源码锁时调用，可与调用方的同数据源事务一起提交。 */
    public void enqueueCommittedLocked(SourceWorkspaceState state, long revision, String commit,
                                       LockedWorkspace workspace, Ticket ticket) throws IOException {
        queue.enqueueCommittedLocked(state, revision, commit, workspace, ticket);
    }

    /** 补排队使用当前代次已登记的最新提交。目标必须仍在本地受管历史内。 */
    public void request(SourceWorkspaceState state, String commit, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        requireCommit(commit);
        lock(state.appId(), workspace -> {
            states.requireCurrent(state);
            if (state.status() == Status.ACTIVE) {
                workspace.requireRepository(state.repositoryId());
                if (workspace.containsCommit(commit)) {
                    db.requeueHead(state, workspace.head());
                }
            }
            return null;
        });
    }

    public Selection status(SourceWorkspaceState state, String target, Instant expiresAt) throws IOException {
        return select(state, target, null, expiresAt, ignored -> { });
    }

    public Selection acquire(SourceWorkspaceState state, String target, UUID referenceId, Instant expiresAt,
                             Ticket ticket) throws IOException {
        return acquire(state, target, referenceId, expiresAt, ticket, ignored -> { });
    }

    /** publishIntent 在引用创建事务内运行。需要完整发布意图时，回调用同一 DataSource 持久化它。 */
    public Selection acquire(SourceWorkspaceState state, String target, UUID referenceId, Instant expiresAt,
                             Ticket ticket, Consumer<UUID> publishIntent) throws IOException {
        Objects.requireNonNull(ticket);
        Objects.requireNonNull(referenceId);
        return select(state, target, referenceId, expiresAt, Objects.requireNonNull(publishIntent));
    }

    private Selection select(SourceWorkspaceState state, String target, UUID referenceId, Instant expiresAt,
                             Consumer<UUID> publishIntent) throws IOException {
        requireCommit(target);
        states.requireCurrent(state);
        if (expired(expiresAt)) {
            return Selection.of(BackupStatus.CONFIRMATION_EXPIRED);
        }
        boolean unverified = db.hasAttempt(state, target);
        for (Backup backup : db.verified(state)) {
            boolean reachable;
            try (Temporary candidate = files.temporary("verification", limits.verificationBytes())) {
                requireNoCloudTombstone(state);
                downloadAndValidate(backup, candidate);
                reachable = candidate.workspace().withLock(Long.toString(state.appId()),
                        locked -> locked.containsCommit(target));
            } catch (IOException failure) {
                unverified = true;
                continue;
            }
            if (!reachable) {
                continue;
            }
            Selection selected = lock(state.appId(), locked -> {
                states.requireCurrent(state);
                if (expired(expiresAt)) {
                    return Selection.of(BackupStatus.CONFIRMATION_EXPIRED);
                }
                return db.transaction(() -> {
                    Backup candidate = db.byId(backup.id(), true);
                    if (candidate == null || !candidate.boundTo(state) || !candidate.phase().equals("VERIFIED")) {
                        return null;
                    }
                    if (referenceId != null) {
                        db.putRef(candidate, referenceId, target, "PUBLICATION");
                        publishIntent.accept(candidate.id());
                    }
                    return new Selection(BackupStatus.VERIFIED, candidate.id());
                });
            });
            if (selected != null) {
                return selected;
            }
        }
        if (expired(expiresAt)) {
            return Selection.of(BackupStatus.CONFIRMATION_EXPIRED);
        }
        return Selection.of(unverified ? BackupStatus.BACKUP_UNVERIFIED : BackupStatus.BACKUP_PENDING);
    }

    public void release(SourceWorkspaceState state, UUID referenceId, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        Objects.requireNonNull(referenceId);
        lock(state.appId(), locked -> {
            SourceWorkspaceState current = states.findVersioned(state.appId())
                    .or(() -> states.findDeletion(state.appId())).orElseThrow();
            SourceBackupRepository.require(current.repositoryId().equals(state.repositoryId()));
            return db.transaction(() -> {
                var ids = db.jdbc.queryForList("""
                        SELECT backup_id FROM public.app_source_backup_ref
                        WHERE app_id = ? AND repository_id = ? AND ref_id = ? AND kind = 'PUBLICATION'
                        """, UUID.class, state.appId(), state.repositoryId(), referenceId);
                if (!ids.isEmpty()) {
                    db.byId(ids.getFirst(), true);
                    db.jdbc.update("""
                            DELETE FROM public.app_source_backup_ref
                            WHERE app_id = ? AND repository_id = ? AND ref_id = ? AND kind = 'PUBLICATION'
                            """, state.appId(), state.repositoryId(), referenceId);
                }
                return null;
            });
        });
    }

    /** 轮询器可据此发现到期工作。排队中的记录在关闭停写门禁后不会被领取。 */
    public List<Long> dueBackupApps(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("领取上限必须为正数");
        }
        return db.jdbc.queryForList("""
                SELECT app_id FROM (
                    SELECT app_id, retry_after AS due FROM public.app_source_backup
                    WHERE retry_after <= clock_timestamp() AND (phase IN ('PINNING', 'PINNED', 'STAGED')
                        OR (phase = 'RETIRED' AND ((put_bundle_started AND NOT put_bundle_settled)
                            OR (put_manifest_started AND NOT put_manifest_settled))))
                    UNION ALL
                    SELECT q.app_id, q.queued_at AS due
                    FROM public.app_source_backup_queue q
                    JOIN public.app_source_workspace w ON w.app_id = q.app_id
                        AND w.repository_id = q.repository_id AND w.workspace_generation = q.generation
                    WHERE w.workspace_status = 'ACTIVE' AND q.phase = 'QUEUED' AND q.queued_at <= clock_timestamp()
                      AND NOT EXISTS (SELECT 1 FROM public.app_source_backup_queue newer WHERE newer.app_id = q.app_id
                          AND newer.repository_id = q.repository_id AND newer.generation = q.generation
                          AND newer.phase = 'QUEUED' AND newer.revision > q.revision)
                      AND NOT EXISTS (SELECT 1 FROM public.app_source_backup b WHERE b.app_id = q.app_id
                          AND b.phase IN ('PINNING', 'PINNED', 'STAGED'))
                ) pending GROUP BY app_id ORDER BY min(due), app_id LIMIT ?
                """, Long.class, limit);
    }

    /** 仅供已核对外部请求终态的隔离灾备操作使用。 */
    public boolean settleAbsentPut(long appId, UUID backupId, boolean bundle, String evidence, Ticket ticket)
            throws IOException {
        Objects.requireNonNull(ticket);
        if (evidence == null || !evidence.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,199}")) {
            throw new IllegalArgumentException("需要提供已核验的上传终态证据编号");
        }
        return worker.settleAbsentPut(appId, backupId, bundle, evidence);
    }

    public boolean runBackup(long appId) throws IOException {
        return worker.run(appId);
    }

    boolean drainDeletedBackup(long appId) throws IOException {
        return worker.drainDeletion(appId);
    }

    <T> T lock(long appId, SourceWorkspace.LockedOperation<T> work) throws IOException {
        return volume.withLock(Long.toString(appId), work);
    }

    String tombstoneKey(SourceWorkspaceState state) {
        return prefix + "/tombstones/" + state.appId() + "/" + state.repositoryId() + "/tombstone.json";
    }

    public void requireNoCloudTombstone(SourceWorkspaceState state) throws IOException {
        if (objects.size(tombstoneKey(state)).isPresent()) {
            throw new IOException("独立源码墓碑存在，应用保持隔离");
        }
    }

    Path downloadAndValidate(Backup backup, Temporary candidate) throws IOException {
        BundleManifest git = BackupFiles.gitManifest(backup.gitManifest());
        var expected = new Manifest(1, backup.appId(), backup.repositoryId(), backup.revision(), backup.generation(),
                backup.bundleKey(), backup.bundle(), git);
        String keyPrefix = prefix + "/backups/" + backup.appId() + "/" + backup.repositoryId() + "/" + backup.id();
        if (!backup.bundleKey().equals(keyPrefix + "/source.bundle")
                || !backup.manifestKey().equals(keyPrefix + "/manifest.json")
                || !backup.id().equals(git.attemptId()) || !backup.head().equals(git.head())
                || !BackupFiles.fingerprint(BackupFiles.json(expected)).equals(backup.manifest())) {
            throw new IOException("备份对象键、仓库归属或清单内容与登记不一致");
        }
        BackupFiles.fetch(objects, backup.manifestKey(), backup.manifest(), candidate.path().resolve("manifest.json"),
                BackupFiles.MAX_MANIFEST_BYTES);
        Path bundle = candidate.path().resolve("source.bundle");
        BackupFiles.fetch(objects, backup.bundleKey(), backup.bundle(), bundle, limits.bundleBytes());
        candidate.workspace().withLock(Long.toString(backup.appId()), locked -> {
            locked.restore(backup.repositoryId(), bundle, git);
            if (!locked.retainedCommits().equals(BackupFiles.retained(backup.retained()))) {
                throw new IOException("恢复出的 Git 保留引用与备份记录不一致");
            }
            return null;
        });
        return bundle;
    }

    /** 从独立清单回建已知修订的索引。只在停写、隔离和核实 WAL 边界之后使用。 */
    public UUID rebuildIndex(SourceWorkspaceState state, UUID attemptId, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        Objects.requireNonNull(attemptId);
        states.requireCurrent(state);
        requireNoCloudTombstone(state);
        String key = prefix + "/backups/" + state.appId() + "/" + state.repositoryId() + "/" + attemptId;
        byte[] encoded;
        try (var input = objects.open(key + "/manifest.json")) {
            encoded = input.readNBytes((int) BackupFiles.MAX_MANIFEST_BYTES + 1);
        }
        if (encoded.length > BackupFiles.MAX_MANIFEST_BYTES) {
            throw new IOException("灾备清单超出读取限制");
        }
        Manifest manifest = BackupFiles.manifest(encoded);
        if (manifest.version() != 1 || manifest.appId() != state.appId()
                || !state.repositoryId().equals(manifest.repositoryId()) || manifest.revision() <= 0
                || manifest.generation() <= 0 || manifest.generation() > state.generation()
                || !attemptId.equals(manifest.git().attemptId())
                || !manifest.bundleKey().equals(key + "/source.bundle")
                || !Arrays.equals(encoded, BackupFiles.json(manifest))) {
            throw new IOException("灾备清单与本应用、代次或对象键不匹配");
        }
        requireCommit(manifest.git().head());
        String retained;
        try (Temporary candidate = files.temporary("index-rebuild", limits.verificationBytes())) {
            Path bundle = candidate.path().resolve("source.bundle");
            BackupFiles.fetch(objects, manifest.bundleKey(), manifest.bundle(), bundle, limits.bundleBytes());
            retained = candidate.workspace().withLock(Long.toString(state.appId()), workspace -> {
                workspace.restore(state.repositoryId(), bundle, manifest.git());
                return BackupFiles.jsonText(workspace.retainedCommits());
            });
        }
        requireNoCloudTombstone(state);
        String gitManifest = BackupFiles.jsonText(manifest.git());
        var fingerprint = BackupFiles.fingerprint(encoded);
        return lock(state.appId(), ignored -> {
            states.requireCurrent(state);
            return db.transaction(() -> {
                SourceBackupRepository.require(Boolean.TRUE.equals(db.jdbc.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM public.app_source_backup_queue
                            WHERE app_id = ? AND repository_id = ? AND revision = ? AND generation = ?
                                AND commit_id = ? AND phase <> 'ABANDONED')
                        """, Boolean.class, state.appId(), state.repositoryId(), manifest.revision(),
                        manifest.generation(), manifest.git().head())));
                db.jdbc.update("""
                        INSERT INTO public.app_source_backup (
                            backup_id, app_id, repository_id, generation, revision, head, retained, git_manifest,
                            bundle_key, manifest_key, bundle_bytes, bundle_sha, manifest_bytes, manifest_sha,
                            put_bundle_started, put_bundle_settled, put_manifest_started, put_manifest_settled,
                            phase, verified_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, true, true, true, true, 'VERIFIED', clock_timestamp())
                        ON CONFLICT (backup_id) DO NOTHING
                        """, attemptId, state.appId(), state.repositoryId(), manifest.generation(), manifest.revision(),
                        manifest.git().head(), retained, gitManifest, manifest.bundleKey(), key + "/manifest.json",
                        manifest.bundle().bytes(), manifest.bundle().sha256(), fingerprint.bytes(), fingerprint.sha256());
                Backup registered = db.byId(attemptId, true);
                SourceBackupRepository.require(registered != null && registered.boundTo(state)
                        && registered.generation() == manifest.generation() && registered.revision() == manifest.revision()
                        && registered.phase().equals("VERIFIED") && registered.manifest().equals(fingerprint)
                        && registered.bundle().equals(manifest.bundle()) && registered.gitManifest().equals(gitManifest));
                db.jdbc.update("""
                        UPDATE public.app_source_backup_queue SET phase = 'COVERED'
                        WHERE app_id = ? AND repository_id = ? AND revision = ?
                        """, state.appId(), state.repositoryId(), manifest.revision());
                return attemptId;
            });
        });
    }

    private boolean expired(Instant expiresAt) {
        return expiresAt != null && !clock.instant().isBefore(expiresAt);
    }

    static void requireCommit(String commit) {
        if (commit == null || !commit.matches("[0-9a-f]{40}")) {
            throw new IllegalArgumentException("需要完整 Git 提交 ID");
        }
    }
}
