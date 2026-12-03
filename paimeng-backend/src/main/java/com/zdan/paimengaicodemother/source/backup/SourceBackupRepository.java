package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.source.backup.BackupFiles.Fingerprint;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

final class SourceBackupRepository {

    private static final RowMapper<Backup> BACKUP = (row, index) -> new Backup(
            row.getObject("backup_id", UUID.class), row.getLong("app_id"),
            row.getObject("repository_id", UUID.class), row.getLong("generation"), row.getLong("revision"),
            row.getString("head"), row.getString("retained"), row.getString("git_manifest"),
            row.getString("bundle_key"), row.getString("manifest_key"),
            new Fingerprint(row.getLong("bundle_bytes"), row.getString("bundle_sha")),
            new Fingerprint(row.getLong("manifest_bytes"), row.getString("manifest_sha")),
            row.getBoolean("put_bundle_started"), row.getBoolean("put_bundle_settled"),
            row.getBoolean("put_manifest_started"), row.getBoolean("put_manifest_settled"),
            row.getString("phase"), row.getObject("retry_after", OffsetDateTime.class).toInstant());

    final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final TransactionTemplate transactions;

    SourceBackupRepository(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    boolean runExclusive(long appId, Work work) throws IOException {
        return runWithLock("source-backup:" + appId, work);
    }

    boolean runWithAdmission(long appId, Work work) throws IOException {
        return runWithLock("admission:" + appId, work);
    }

    private boolean runWithLock(String key, Work work) throws IOException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            var session = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            if (!Boolean.TRUE.equals(session.queryForObject(
                    "SELECT pg_try_advisory_lock(hashtextextended(?, 0))", Boolean.class, key))) {
                return false;
            }
            try {
                return work.run();
            } finally {
                try {
                    if (!Boolean.TRUE.equals(session.queryForObject(
                            "SELECT pg_advisory_unlock(hashtextextended(?, 0))", Boolean.class, key))) {
                        throw new IllegalStateException("源码后台任务数据库锁已丢失");
                    }
                } catch (RuntimeException error) {
                    connection.abort(Runnable::run);
                    throw error;
                }
            }
        } catch (SQLException error) {
            throw new IOException("无法取得源码后台任务数据库会话", error);
        }
    }

    boolean enqueue(SourceWorkspaceState state, long revision, String commit) {
        int inserted = jdbc.update("""
                INSERT INTO public.app_source_backup_queue(app_id, repository_id, revision, generation, commit_id)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (app_id, repository_id, revision) DO NOTHING
                """, state.appId(), state.repositoryId(), revision, state.generation(), commit);
        require(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_backup_queue
                    WHERE app_id = ? AND repository_id = ? AND revision = ? AND commit_id = ?)
                """, Boolean.class, state.appId(), state.repositoryId(), revision, commit)));
        return inserted == 1;
    }

    void requeueHead(SourceWorkspaceState state, String head) {
        jdbc.update("""
                UPDATE public.app_source_backup_queue SET phase = 'QUEUED', queued_at = clock_timestamp(),
                    generation = ?
                WHERE app_id = ? AND repository_id = ? AND phase = 'COVERED'
                  AND revision = (SELECT max(revision) FROM public.app_source_backup_queue
                                  WHERE app_id = ? AND repository_id = ? AND commit_id = ?)
                """, state.generation(), state.appId(), state.repositoryId(),
                state.appId(), state.repositoryId(), head);
    }

    Revision latestQueued(SourceWorkspaceState state) {
        return jdbc.query("""
                SELECT revision, commit_id FROM public.app_source_backup_queue
                WHERE app_id = ? AND repository_id = ? AND generation = ? AND phase = 'QUEUED'
                ORDER BY revision DESC LIMIT 1
                """, (row, index) -> new Revision(row.getLong(1), row.getString(2)),
                state.appId(), state.repositoryId(), state.generation()).stream().findFirst().orElse(null);
    }

    List<Revision> queued(Backup backup) {
        return jdbc.query("""
                SELECT revision, commit_id FROM public.app_source_backup_queue
                WHERE app_id = ? AND repository_id = ? AND generation = ? AND revision <= ? AND phase = 'QUEUED'
                """, (row, index) -> new Revision(row.getLong(1), row.getString(2)), backup.appId(),
                backup.repositoryId(), backup.generation(), backup.revision());
    }

    Backup inflight(long appId) {
        return jdbc.query("""
                SELECT * FROM public.app_source_backup WHERE app_id = ? AND phase IN ('PINNING', 'PINNED', 'STAGED')
                """, BACKUP, appId).stream().findFirst().orElse(null);
    }

    List<Backup> outstandingPuts(long appId) {
        return jdbc.query("""
                SELECT * FROM public.app_source_backup WHERE app_id = ? AND phase = 'RETIRED'
                  AND ((put_bundle_started AND NOT put_bundle_settled)
                    OR (put_manifest_started AND NOT put_manifest_settled))
                ORDER BY created_at
                """, BACKUP, appId);
    }

    boolean queuedNow(SourceWorkspaceState state, long revision) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT queued_at <= clock_timestamp() FROM public.app_source_backup_queue
                WHERE app_id = ? AND repository_id = ? AND revision = ?
                """, Boolean.class, state.appId(), state.repositoryId(), revision));
    }

    boolean hasRecoveryRef(Backup backup, UUID reference) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_backup_ref
                    WHERE backup_id = ? AND ref_id = ? AND target_commit = ? AND kind = 'RECOVERY')
                """, Boolean.class, backup.id(), reference, backup.head()));
    }

    Backup byId(UUID id, boolean lock) {
        String sql = "SELECT * FROM public.app_source_backup WHERE backup_id = ?";
        return jdbc.query(lock ? sql + " FOR UPDATE" : sql, BACKUP, id).stream().findFirst().orElse(null);
    }

    List<Backup> verified(SourceWorkspaceState state) {
        return jdbc.query("""
                SELECT * FROM public.app_source_backup WHERE app_id = ? AND repository_id = ? AND phase = 'VERIFIED'
                ORDER BY revision DESC, verified_at DESC, backup_id DESC
                """, BACKUP, state.appId(), state.repositoryId());
    }

    boolean hasAttempt(SourceWorkspaceState state, String commit) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_backup
                    WHERE app_id = ? AND repository_id = ? AND generation = ? AND head = ?)
                """, Boolean.class, state.appId(), state.repositoryId(), state.generation(), commit));
    }

    long maxRevision(SourceWorkspaceState state) {
        return jdbc.queryForObject("""
                SELECT COALESCE(MAX(revision), 0) FROM public.app_source_backup_queue
                WHERE app_id = ? AND repository_id = ?
                """, Long.class, state.appId(), state.repositoryId());
    }

    void putRef(Backup backup, UUID referenceId, String target, String kind) {
        require(jdbc.update("""
                INSERT INTO public.app_source_backup_ref(app_id, repository_id, ref_id, backup_id, target_commit, kind)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (app_id, repository_id, ref_id) DO UPDATE SET backup_id = EXCLUDED.backup_id
                WHERE app_source_backup_ref.kind = EXCLUDED.kind
                  AND app_source_backup_ref.target_commit = EXCLUDED.target_commit
                """, backup.appId(), backup.repositoryId(), referenceId, backup.id(), target, kind) == 1);
    }

    boolean hasRefs(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_backup_ref WHERE backup_id = ?)
                """, Boolean.class, id));
    }

    static void require(boolean condition) {
        if (!condition) {
            throw new IllegalStateException("源码备份持久记录已变化或与请求不符");
        }
    }

    @FunctionalInterface
    interface Work {
        boolean run() throws IOException;
    }

    record Revision(long revision, String commit) {
    }

    record Backup(UUID id, long appId, UUID repositoryId, long generation, long revision, String head,
                  String retained, String gitManifest, String bundleKey, String manifestKey,
                  Fingerprint bundle, Fingerprint manifest, boolean bundleStarted, boolean bundleSettled,
                  boolean manifestStarted, boolean manifestSettled, String phase, Instant retryAfter) {

        boolean boundTo(SourceWorkspaceState state) {
            return state != null && state.appId() == appId && state.repositoryId().equals(repositoryId);
        }

        boolean current(SourceWorkspaceState state) {
            return boundTo(state) && state.generation() == generation
                    && state.status() == SourceWorkspaceState.Status.ACTIVE;
        }

        boolean writesSettled() {
            return (!bundleStarted || bundleSettled) && (!manifestStarted || manifestSettled);
        }
    }
}
