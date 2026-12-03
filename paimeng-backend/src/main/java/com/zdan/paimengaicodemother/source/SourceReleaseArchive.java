package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** 发布产物写入单独挂载的私有备份目标，固定发布 ID 和发布时的数据库记录。 */
@Component
@ConditionalOnProperty(prefix = "paimeng.source.release-archive", name = "enabled", havingValue = "true")
public final class SourceReleaseArchive {
    private static final Logger LOG = LoggerFactory.getLogger(SourceReleaseArchive.class);
    private final Path root;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ReleaseVolume releases;
    private final SourceArtifacts artifacts;
    private final SourceWorkspaceStore states;
    private final SourceWorkspace volume;
    private final GenerationTaskStore deliveries;
    private final WriteBarrier barrier;
    @Value("${paimeng.source.recovery.operator-mode:false}")
    private boolean operatorMode;

    public SourceReleaseArchive(@Value("${paimeng.source.release-archive.root}") Path root,
                                DataSource dataSource, ObjectMapper json, WorkspaceProperties properties,
                                ReleaseVolume releases, SourceArtifacts artifacts, SourceWorkspaceStore states,
                                GenerationTaskStore deliveries, WriteBarrier barrier) {
        if (!root.isAbsolute() || !root.equals(root.normalize())
                || overlaps(root, properties.getRoot()) || overlaps(root, properties.getSourceRootDir())
                || overlaps(root, properties.getCodeDeployRootDir())) {
            throw new IllegalArgumentException("发布产物备份需要独立的私有挂载目录");
        }
        this.root = root;
        this.db = new JdbcTemplate(dataSource);
        this.json = json;
        this.releases = releases;
        this.artifacts = artifacts;
        this.states = states;
        this.volume = new SourceWorkspace(properties.getSourceRootDir());
        this.deliveries = deliveries;
        this.barrier = barrier;
    }

    private static boolean overlaps(Path first, Path second) {
        return first.startsWith(second) || second.startsWith(first);
    }

    @Scheduled(fixedDelayString = "${paimeng.source.release-archive.delay-ms:30000}")
    public void verifyDue() {
        if (operatorMode) {
            return;
        }
        for (UUID id : db.queryForList("""
                SELECT r.release_id FROM public.app_source_release r JOIN public.app a ON a.id = r.app_id
                WHERE r.phase IN ('CURRENT', 'SUPERSEDED') AND NOT r.retired AND a."isDelete" = 0 AND
                    (r.backup_checked_at IS NULL OR r.phase = 'CURRENT' AND
                        r.backup_checked_at < clock_timestamp() - interval '1 day')
                ORDER BY r.backup_attempt_at NULLS FIRST, published_at LIMIT 2
                """, UUID.class)) {
            try (Ticket ticket = barrier.begin("source.release-backup:" + id)) {
                db.update("UPDATE public.app_source_release SET backup_attempt_at = clock_timestamp() WHERE release_id = ?", id);
                checkpoint(id, ticket);
            } catch (WriteBarrier.Paused paused) {
                return;
            } catch (IOException | RuntimeException unavailable) {
                LOG.warn("发布产物备份尚未验证，releaseId={}", id, unavailable);
            }
        }
    }

    public void checkpoint(UUID id, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        ArchiveRecord record = metadata(id);
        Path app = archiveApp(record);
        SourcePaths.checkedDirectories(root.getRoot(), root);
        SourcePaths.directories(app);
        Path target = app.resolve(id.toString());
        if (!SourcePaths.exists(target)) {
            Path candidate = Files.createTempDirectory(app, ".pending-");
            try {
                Map<String, String> copied = ReleaseVolume.stageDirectory(candidate, id,
                        releases.directory(record.deployKey(), id));
                if (!record.files().equals(copied)) {
                    throw new IOException("发布目录与备份清单校验不一致");
                }
                SourcePaths.write(candidate.resolve("release.json"), json.writeValueAsBytes(record));
                SourcePaths.syncDirectories(candidate);
                try {
                    Files.move(candidate, target, ATOMIC_MOVE);
                } catch (IOException collision) {
                    if (!SourcePaths.exists(target)) {
                        throw collision;
                    }
                }
            } finally {
                SourceWorkspace.deleteTemporaryTree(candidate);
            }
        }
        SourcePaths.syncDirectory(app);
        verifiedArchive(record);
        db.update("""
                UPDATE public.app_source_release SET backup_verified = true, backup_checked_at = clock_timestamp()
                WHERE release_id = ? AND NOT retired
                """, id);
    }

    /** 同次发布的 PG 记录已恢复后，在隔离的部署卷恢复完整产物和原稳定入口。 */
    public void restoreCurrent(SourceWorkspaceState expected, UUID id, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        ArchiveRecord record = metadata(id);
        if (expected.appId() != record.appId() || !expected.repositoryId().equals(record.repositoryId())) {
            throw new IOException("备份与应用或仓库不匹配");
        }
        Path verified = verifiedArchive(record);
        try {
            deliveries.withVersionedDelivery(expected.appId(), () -> {
                try {
                    return volume.withLock(Long.toString(expected.appId()), ignored -> {
                        states.requireCurrent(expected);
                        if (!Boolean.TRUE.equals(db.queryForObject("""
                                SELECT EXISTS (SELECT 1 FROM public.app_source_release r
                                  JOIN public.app a ON a.id = r.app_id
                                  WHERE r.release_id = ? AND r.phase = 'CURRENT' AND a."deployKey" = r.deploy_key
                                    AND a."isDelete" = 0)
                                """, Boolean.class, id))) {
                            throw new IOException("当前发布记录已变化");
                        }
                        if (!releases.stage(record.deployKey(), id, verified).equals(record.files())) {
                            throw new IOException("恢复产物的文件校验不一致");
                        }
                        releases.activate(record.deployKey(), null, id);
                        return null;
                    });
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private Path verifiedArchive(ArchiveRecord record) throws IOException {
        Path archived = archiveApp(record).resolve(record.releaseId().toString());
        Path files = archived.resolve(record.releaseId().toString());
        SourcePaths.checkedDirectories(root.getRoot(), files);
        Path manifest = archived.resolve("release.json");
        SourcePaths.singleFile(manifest);
        if (!record.equals(json.readValue(Files.readAllBytes(manifest), ArchiveRecord.class))
                || !record.files().equals(ReleaseVolume.copyAndHash(files, null))) {
            throw new IOException("发布备份未通过回读校验");
        }
        return files;
    }

    private Path archiveApp(ArchiveRecord record) {
        return root.resolve(Long.toString(record.appId()));
    }

    private ArchiveRecord metadata(UUID id) throws IOException {
        var metadata = db.query("""
                SELECT r.app_id, r.repository_id, r.release_id, r.deploy_key, r.artifact_id, r.generation,
                    r.backup_id, r.previous_id, r.published_at, a."userId", v.commit_id
                FROM public.app_source_release r JOIN public.app a ON a.id = r.app_id
                JOIN public.app_source_artifact v ON v.artifact_id = r.artifact_id
                WHERE r.release_id = ? AND r.phase IN ('CURRENT', 'SUPERSEDED')
                """, SourceReleaseArchive::readMetadata, id).stream().findFirst()
                .orElseThrow(() -> new IOException("找不到固定发布的数据库记录"));
        var files = artifacts.hashes(artifacts.get(metadata.artifactId()).orElseThrow());
        return new ArchiveRecord(metadata.appId(), metadata.repositoryId(), metadata.releaseId(), metadata.deployKey(),
                metadata.artifactId(), metadata.generation(), metadata.sourceBackupId(), metadata.previousReleaseId(),
                metadata.publishedAt(), metadata.ownerId(), metadata.commitId(), files);
    }

    private static ArchiveRecord readMetadata(ResultSet row, int ordinal) throws SQLException {
        return new ArchiveRecord(row.getLong("app_id"), row.getObject("repository_id", UUID.class),
                row.getObject("release_id", UUID.class), row.getString("deploy_key"),
                row.getObject("artifact_id", UUID.class), row.getLong("generation"), row.getObject("backup_id", UUID.class),
                row.getObject("previous_id", UUID.class), row.getObject("published_at", OffsetDateTime.class).toInstant(),
                row.getLong("userId"), row.getString("commit_id"), Map.of());
    }

    record ArchiveRecord(long appId, UUID repositoryId, UUID releaseId, String deployKey, UUID artifactId,
                         long generation, UUID sourceBackupId, UUID previousReleaseId, Instant publishedAt,
                         long ownerId, String commitId, Map<String, String> files) {
    }
}
