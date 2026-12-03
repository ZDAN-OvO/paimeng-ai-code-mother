package com.zdan.paimengaicodemother.source;

import cn.hutool.core.util.RandomUtil;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.source.SourceArtifacts.Artifact;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService.BackupStatus;
import com.zdan.paimengaicodemother.source.backup.SourceDeletion.SiteDeletion;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.BuildStatus;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Confirmation;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Delivery;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.DeliveryState;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.DraftStatus;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Preview;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.Publication;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.PublicationStatus;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public final class SourcePublication implements Delivery, SiteDeletion {
    private static final Logger LOG = LoggerFactory.getLogger(SourcePublication.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final SourceWorkspaceStore states;
    private final GenerationTaskStore deliveries;
    private final SourceWorkspace volume;
    private final ReleaseVolume releases;
    private final SourceArtifacts artifacts;
    private final ObjectProvider<SourceBackupService> backups;
    private final DeployProperties deployment;
    private final ScreenshotService screenshots;
    private final WriteBarrier barrier;
    @Value("${paimeng.source.recovery.operator-mode:false}")
    private boolean operatorMode;
    private final Duration confirmationLifetime;

    public SourcePublication(DataSource dataSource, SourceWorkspaceStore states, GenerationTaskStore deliveries,
                             WorkspaceProperties properties, ReleaseVolume releases, SourceArtifacts artifacts,
                             ObjectProvider<SourceBackupService> backups, DeployProperties deployment,
                             ScreenshotService screenshots, WriteBarrier barrier,
                             @Value("${paimeng.source.publish.confirmation-lifetime:PT30M}") Duration confirmationLifetime) {
        if (confirmationLifetime.isZero() || confirmationLifetime.isNegative()) {
            throw new IllegalArgumentException("发布确认凭证有效期必须为正数");
        }
        this.db = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.states = states;
        this.deliveries = deliveries;
        this.volume = new SourceWorkspace(properties.getSourceRootDir());
        this.releases = releases;
        this.artifacts = artifacts;
        this.backups = backups;
        this.deployment = deployment;
        this.screenshots = screenshots;
        this.barrier = barrier;
        this.confirmationLifetime = confirmationLifetime;
    }

    @Override
    public DeliveryState status(SourceWorkspaceState state) {
        var preview = artifacts.current(state).filter(candidate -> candidate.visibleFor(state, artifacts.databaseTime()))
                .map(candidate -> new Preview(candidate.id(), candidate.commit(), candidate.receipt().previewUrl(),
                        candidate.expiresAt(), artifacts.currentCommit(state)
                        .filter(head -> !head.equals(candidate.commit())).isPresent())).orElse(null);
        var publication = current(state.appId())
                .map(release -> published(release, artifacts.get(release.artifact()).orElseThrow())).orElse(null);
        return new DeliveryState(preview, publication);
    }

    @Override
    public DraftStatus draftStatus(SourceWorkspaceState state) {
        var latest = db.query("""
                SELECT g.build_id, g.commit_id, g.status, v.artifact_id, g.result->>'errorCode' AS error_code
                FROM public.generation_source_build g JOIN public.generation_task t ON t.task_id = g.task_id
                LEFT JOIN public.app_source_artifact v ON v.artifact_id = g.build_id
                    AND v.ready AND NOT v.invalidated AND NOT v.retired
                WHERE t.app_id = ? AND t.source_repository_id = ? AND NOT g.history AND g.phase = 'build'
                ORDER BY g.created_at DESC, g.build_id DESC LIMIT 1
                """, (row, ordinal) -> new BuildStatus(row.getObject("build_id", UUID.class),
                row.getString("commit_id"), row.getString("status"),
                row.getObject("artifact_id", UUID.class), row.getString("error_code")),
                state.appId(), state.repositoryId()).stream().findFirst().orElse(null);
        if (state.status() == SourceWorkspaceState.Status.ACTIVE) {
            try {
                return states.withActiveWorkspace(state, workspace ->
                        new DraftStatus(workspace.head(), !workspace.isClean(), latest));
            } catch (IOException unavailable) {
                return new DraftStatus(artifacts.currentCommit(state).orElse(null), null, latest);
            }
        }
        return new DraftStatus(artifacts.currentCommit(state).orElse(null), null, latest);
    }

    @Override
    public Confirmation confirm(SourceWorkspaceState state, UUID artifactId, Ticket ticket) {
        Objects.requireNonNull(ticket);
        return withVolume(state.appId(), () -> {
            states.requireCurrent(state);
            Artifact artifact = artifacts.get(artifactId)
                    .filter(candidate -> candidate.visibleFor(state, artifacts.databaseTime()))
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND_ERROR, "预览产物已过期或不存在"));
            byte[] random = new byte[32];
            RANDOM.nextBytes(random);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            UUID id = UUID.randomUUID();
            Instant expires = artifacts.databaseTime().plus(confirmationLifetime);
            db.update("""
                    INSERT INTO public.app_source_confirmation
                        (confirmation_id, token_hash, app_id, owner_id, repository_id, artifact_id, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, id, hash(token), state.appId(), state.ownerId(), state.repositoryId(),
                    artifact.id(), expires.atOffset(ZoneOffset.UTC));
            return new Confirmation(artifact.id(), artifact.commit(), token, expires);
        });
    }

    @Override
    public Publication publish(SourceWorkspaceState state, String token, Ticket ticket) {
        Objects.requireNonNull(ticket);
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "发布确认凭证无效");
        }
        return deliveries.withVersionedDelivery(state.appId(), () -> {
            var approval = db.query("""
                    SELECT * FROM public.app_source_confirmation
                    WHERE token_hash = ? AND app_id = ? AND owner_id = ? AND repository_id = ?
                    """, SourcePublication::readApproval, hash(token), state.appId(), state.ownerId(),
                    state.repositoryId()).stream().findFirst()
                    .orElseThrow(() -> new BusinessException(ErrorCode.PARAMS_ERROR, "发布确认凭证无效"));
            try {
                return io(() -> apply(state, approval, ticket));
            } catch (DataAccessException | UncheckedIOException unavailable) {
                LOG.warn("发布待核对，appId={}，releaseId={}", state.appId(), approval.id(), unavailable);
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "发布暂未完成，请稍后查看状态或使用原凭证重试");
            }
        });
    }

    private Publication apply(SourceWorkspaceState state, Approval approval, Ticket ticket) throws IOException {
        Artifact artifact = artifacts.get(approval.artifact()).orElseThrow();
        Release existing = find(approval.id()).orElse(null);
        if (existing != null && existing.phase().equals("CURRENT")) {
            return published(existing, artifact);
        }
        if (existing != null && existing.pending()
                && inVolume(state.appId(), () -> finishSwitched(state, existing))) {
            return published(existing, artifact);
        }
        if (!artifacts.databaseTime().isBefore(approval.expiresAt())
                || existing != null && !existing.pending()
                || artifact.invalidated() || artifact.retired()
                || existing != null && existing.generation() != state.generation()) {
            if (existing != null && existing.pending()) {
                abort(state, existing, ticket);
            }
            return response(PublicationStatus.CONFIRMATION_EXPIRED, artifact, null);
        }
        if (pending(state.appId()).filter(release -> !release.id().equals(approval.id())).isPresent()) {
            return response(PublicationStatus.BACKUP_PENDING, artifact, null);
        }
        SourceBackupService backup = backups.getIfAvailable();
        if (backup == null) {
            return response(PublicationStatus.BACKUP_UNVERIFIED, artifact, null);
        }
        if (existing == null) {
            var selection = backup.acquire(state, artifact.commit(), approval.id(), approval.expiresAt(),
                    ticket, backupId -> register(state, approval, backupId));
            if (selection.status() != BackupStatus.VERIFIED) {
                if (selection.status() != BackupStatus.CONFIRMATION_EXPIRED) {
                    backup.request(state, artifact.commit(), ticket);
                }
                return waiting(selection.status(), artifact);
            }
        }

        Release intent = find(approval.id()).orElseThrow();
        boolean staged = inVolume(state.appId(), () -> {
            states.requireCurrent(state);
            if (!artifacts.databaseTime().isBefore(approval.expiresAt())) {
                return false;
            }
            if (!releases.stage(intent.key(), intent.id(), artifacts.directory(artifact)).equals(artifacts.hashes(artifact))) {
                throw new IOException("发布候选与已登记的产物指纹不一致");
            }
            db.update("""
                    UPDATE public.app_source_release SET phase = 'STAGED'
                    WHERE release_id = ? AND phase = 'PREPARING'
                    """, intent.id());
            return true;
        });
        if (!staged) {
            abort(state, intent, ticket);
            return response(PublicationStatus.CONFIRMATION_EXPIRED, artifact, null);
        }

        var selection = backup.acquire(state, artifact.commit(), intent.id(), approval.expiresAt(), ticket,
                id -> db.update("""
                        UPDATE public.app_source_release SET backup_id = ?
                        WHERE release_id = ? AND phase = 'STAGED'
                        """, id, intent.id()));
        if (selection.status() != BackupStatus.VERIFIED) {
            if (selection.status() == BackupStatus.CONFIRMATION_EXPIRED) {
                abort(state, intent, ticket);
            }
            return waiting(selection.status(), artifact);
        }
        boolean activated = inVolume(state.appId(), () -> {
            states.requireCurrent(state);
            if (!artifacts.databaseTime().isBefore(approval.expiresAt())) {
                return false;
            }
            releases.activate(intent.key(), intent.previous(), intent.id());
            finishCurrent(state, intent);
            return true;
        });
        if (!activated) {
            abort(state, intent, ticket);
            return response(PublicationStatus.CONFIRMATION_EXPIRED, artifact, null);
        }
        return published(intent, artifact);
    }

    /** 在备份取引用的同一事务内登记意图和部署标识。 */
    private void register(SourceWorkspaceState state, Approval approval, UUID backupId) {
        var artifact = artifacts.get(approval.artifact()).orElseThrow();
        if (!artifact.ready() || artifact.invalidated() || artifact.retired()) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "预览产物不可发布");
        }
        String key = db.queryForObject("""
                SELECT "deployKey" FROM public.app WHERE id = ? AND "isDelete" = 0 FOR UPDATE
                """, String.class, state.appId());
        if (key == null || key.isBlank()) {
            key = RandomUtil.randomString(6);
            db.update("""
                    UPDATE public.app SET "deployKey" = ? WHERE id = ? AND "isDelete" = 0
                    """, key, state.appId());
        }
        UUID previous = current(state.appId()).map(Release::id).orElse(null);
        db.update("""
                INSERT INTO public.app_source_release (release_id, app_id, repository_id, generation, artifact_id,
                    deploy_key, previous_id, backup_id, phase)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PREPARING')
                """, approval.id(), state.appId(), state.repositoryId(), state.generation(), artifact.id(),
                key, previous, backupId);
    }

    private boolean finishSwitched(SourceWorkspaceState state, Release intent) throws IOException {
        states.requireCurrent(state);
        if (!releases.current(intent.key()).filter(intent.id()::equals).isPresent()) {
            return false;
        }
        finishCurrent(state, intent);
        return true;
    }

    private void finishCurrent(SourceWorkspaceState state, Release intent) {
        transactions.executeWithoutResult(transaction -> {
            if (intent.previous() != null) {
                db.update("""
                        UPDATE public.app_source_release SET phase = 'SUPERSEDED', superseded_at = clock_timestamp()
                        WHERE release_id = ? AND phase = 'CURRENT'
                        """, intent.previous());
            }
            if (db.update("""
                    UPDATE public.app_source_release SET phase = 'CURRENT', published_at = clock_timestamp()
                    WHERE release_id = ? AND phase = 'STAGED'
                    """, intent.id()) != 1 || db.update("""
                    UPDATE public.app SET "deployedTime" = CURRENT_TIMESTAMP, cover = NULL
                    WHERE id = ? AND "isDelete" = 0 AND "deployKey" = ?
                    """, state.appId(), intent.key()) != 1) {
                throw new IllegalStateException("发布指针已切换，数据库登记仍待恢复");
            }
        });
    }

    private void abort(SourceWorkspaceState state, Release release, Ticket ticket) throws IOException {
        inVolume(state.appId(), () -> {
            if (releases.current(release.key()).filter(release.id()::equals).isPresent()) {
                throw new IOException("已激活的发布只能恢复其记录");
            }
            db.update("""
                    UPDATE public.app_source_release SET phase = 'ABORTED'
                    WHERE release_id = ? AND phase IN ('PREPARING', 'STAGED')
                    """, release.id());
            return null;
        });
        releaseReference(state, release, ticket);
    }

    private void releaseReference(SourceWorkspaceState state, Release release, Ticket ticket) throws IOException {
        SourceBackupService backup = backups.getIfAvailable();
        if (backup != null) {
            backup.release(state, release.id(), ticket);
            db.update("UPDATE public.app_source_release SET reference_released = true WHERE release_id = ?", release.id());
        }
    }

    @Override
    public boolean quiesceAndDisable(SourceWorkspaceState tombstone, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        try {
            return deliveries.withVersionedDelivery(tombstone.appId(), () -> io(() ->
                    inVolume(tombstone.appId(), () -> {
                        if (states.findDeletion(tombstone.appId()).filter(tombstone::equals).isEmpty()) {
                            throw new IOException("删除代次已变化");
                        }
                        String key = db.queryForObject("SELECT \"deployKey\" FROM public.app WHERE id = ?",
                                String.class, tombstone.appId());
                        if (key != null) {
                            releases.disable(key);
                        }
                        db.update("""
                                UPDATE public.app_source_release SET phase = 'ABORTED'
                                WHERE app_id = ? AND phase IN ('PREPARING', 'STAGED')
                                """, tombstone.appId());
                        return true;
                    })));
        } catch (UncheckedIOException error) {
            throw error.getCause();
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.publish.recovery-delay-ms:10000}")
    public void recoverPending() {
        if (operatorMode) {
            return;
        }
        var ids = db.queryForList("""
                SELECT release_id FROM public.app_source_release WHERE phase IN ('PREPARING', 'STAGED')
                ORDER BY recovered_at NULLS FIRST, created_at LIMIT 4
                """, UUID.class);
        for (UUID id : ids) {
            try (Ticket ticket = barrier.recover("source.release:" + id)) {
                if (ticket == null) {
                    return;
                }
                Release first = find(id).orElseThrow();
                deliveries.withVersionedDelivery(first.appId(), () -> {
                    var release = find(id).filter(Release::pending).orElse(null);
                    var state = states.findVersioned(first.appId())
                            .filter(workspace -> workspace.status() != SourceWorkspaceState.Status.DELETING)
                            .orElse(null);
                    if (release != null && state != null) {
                        db.update("UPDATE public.app_source_release SET recovered_at = clock_timestamp() WHERE release_id = ?", id);
                        Approval approval = db.queryForObject("""
                                SELECT * FROM public.app_source_confirmation WHERE confirmation_id = ?
                                """, SourcePublication::readApproval, id);
                        io(() -> apply(state, approval, ticket));
                    }
                    return null;
                });
            } catch (RuntimeException unavailable) {
                LOG.warn("版本化发布恢复待重试，releaseId={}", id, unavailable);
            }
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.publish.screenshot-delay-ms:30000}")
    public void takeScreenshot() {
        if (operatorMode) {
            return;
        }
        var rows = db.query("""
                SELECT * FROM public.app_source_release WHERE phase = 'CURRENT' AND NOT screenshot_done
                ORDER BY screenshot_attempt_at NULLS FIRST, published_at LIMIT 1
                """, SourcePublication::readRelease);
        for (Release release : rows) {
            try (Ticket ticket = barrier.begin("source.screenshot:" + release.id())) {
                db.update("UPDATE public.app_source_release SET screenshot_attempt_at = clock_timestamp() WHERE release_id = ?",
                        release.id());
                if (states.findVersioned(release.appId())
                        .filter(state -> state.status() != SourceWorkspaceState.Status.DELETING).isEmpty()) {
                    return;
                }
                String screenshot = screenshots.generateAndUploadScreenshot(deployment.getReleaseUrl(release.key(), release.id()));
                if (screenshot == null || screenshot.isBlank()) {
                    return;
                }
                deliveries.withVersionedDelivery(release.appId(), () -> withVolume(release.appId(), () -> {
                    var state = states.findVersioned(release.appId())
                            .filter(workspace -> workspace.status() != SourceWorkspaceState.Status.DELETING);
                    if (state.isPresent() && current(release.appId()).filter(r -> r.id().equals(release.id())).isPresent()) {
                        transactions.executeWithoutResult(ignored -> {
                            db.update("UPDATE public.app SET cover = ? WHERE id = ? AND \"isDelete\" = 0",
                                    screenshot, release.appId());
                            db.update("UPDATE public.app_source_release SET screenshot_done = true WHERE release_id = ?",
                                    release.id());
                        });
                    }
                    return null;
                }));
            } catch (WriteBarrier.Paused ignored) {
                return;
            } catch (RuntimeException unavailable) {
                LOG.warn("版本化站点截图待重试，releaseId={}", release.id(), unavailable);
            }
        }
    }

    @Scheduled(fixedDelayString = "${paimeng.source.publish.cleanup-delay-ms:60000}")
    public void retireOldFiles() {
        if (operatorMode) {
            return;
        }
        for (Artifact candidate : artifacts.dueForRetirement(20)) {
            try (Ticket ticket = barrier.begin("source.preview-cleanup:" + candidate.id())) {
                artifacts.retire(candidate);
            } catch (WriteBarrier.Paused paused) {
                return;
            } catch (IOException | RuntimeException unavailable) {
                LOG.warn("旧预览回收待重试，artifactId={}", candidate.id(), unavailable);
            }
        }
        for (Release candidate : db.query("""
                SELECT r.* FROM public.app_source_release r JOIN public.app a ON a.id = r.app_id
                WHERE (NOT r.retired OR NOT r.reference_released)
                    AND (a."isDelete" <> 0 OR r.phase = 'ABORTED' OR r.phase = 'SUPERSEDED'
                        AND r.backup_verified AND r.superseded_at <= clock_timestamp() - interval '15 minutes')
                ORDER BY r.created_at LIMIT 20
                """, SourcePublication::readRelease)) {
            try (Ticket ticket = barrier.begin("source.release-cleanup:" + candidate.id())) {
                deliveries.withVersionedDelivery(candidate.appId(), () -> io(() -> {
                    boolean retired = inVolume(candidate.appId(), () -> retireRelease(candidate));
                    var state = states.findVersioned(candidate.appId()).or(() -> states.findDeletion(candidate.appId()));
                    if (retired && state.isPresent()) {
                        releaseReference(state.get(), candidate, ticket);
                    }
                    return null;
                }));
            } catch (WriteBarrier.Paused paused) {
                return;
            } catch (RuntimeException unavailable) {
                LOG.warn("旧发布回收待重试，releaseId={}", candidate.id(), unavailable);
            }
        }
    }

    private boolean retireRelease(Release candidate) throws IOException {
        boolean deleted = states.findDeletion(candidate.appId()).filter(states::deletionCompleted).isPresent();
        boolean eligible = deleted || Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_release WHERE release_id = ?
                    AND (phase = 'ABORTED' OR phase = 'SUPERSEDED' AND backup_verified
                        AND superseded_at <= clock_timestamp() - interval '15 minutes'))
                """, Boolean.class, candidate.id()));
        if (!eligible) {
            return false;
        }
        releases.retire(candidate.key(), candidate.id(), deleted);
        db.update("UPDATE public.app_source_release SET retired = true WHERE release_id = ?", candidate.id());
        return true;
    }

    private Optional<Release> current(long appId) {
        return db.query("SELECT * FROM public.app_source_release WHERE app_id = ? AND phase = 'CURRENT'",
                SourcePublication::readRelease, appId).stream().findFirst();
    }

    private Optional<Release> pending(long appId) {
        return db.query("""
                SELECT * FROM public.app_source_release WHERE app_id = ? AND phase IN ('PREPARING', 'STAGED')
                """, SourcePublication::readRelease, appId).stream().findFirst();
    }

    private Optional<Release> find(UUID id) {
        return db.query("SELECT * FROM public.app_source_release WHERE release_id = ?",
                SourcePublication::readRelease, id).stream().findFirst();
    }

    private Publication published(Release release, Artifact artifact) {
        return response(PublicationStatus.PUBLISHED, artifact, deployment.getDeployUrl(release.key()));
    }

    private static Publication waiting(BackupStatus status, Artifact artifact) {
        return response(PublicationStatus.valueOf(status.name()), artifact, null);
    }

    private static Publication response(PublicationStatus status, Artifact artifact, String url) {
        return new Publication(status, artifact.id(), artifact.commit(), url);
    }

    private <T> T withVolume(long appId, DiskWork<T> work) {
        return io(() -> inVolume(appId, work));
    }

    private <T> T inVolume(long appId, DiskWork<T> work) throws IOException {
        return volume.withLock(Long.toString(appId), ignored -> work.run());
    }

    private static <T> T io(DiskWork<T> work) {
        try {
            return work.run();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static String hash(String token) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("缺少 SHA-256", impossible);
        }
    }

    private static Approval readApproval(ResultSet row, int ordinal) throws SQLException {
        return new Approval(row.getObject("confirmation_id", UUID.class), row.getObject("artifact_id", UUID.class),
                row.getObject("expires_at", OffsetDateTime.class).toInstant());
    }

    static Release readRelease(ResultSet row, int ordinal) throws SQLException {
        return new Release(row.getObject("release_id", UUID.class), row.getLong("app_id"),
                row.getLong("generation"), row.getObject("artifact_id", UUID.class), row.getString("deploy_key"),
                row.getObject("previous_id", UUID.class), row.getString("phase"));
    }

    @FunctionalInterface
    private interface DiskWork<T> {
        T run() throws IOException;
    }

    private record Approval(UUID id, UUID artifact, Instant expiresAt) {
    }

    record Release(UUID id, long appId, long generation, UUID artifact, String key, UUID previous, String phase) {
        boolean pending() {
            return phase.equals("PREPARING") || phase.equals("STAGED");
        }
    }
}
