package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.generation.VersionedArtifactReceiver;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.task.WorkspaceResponseSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

@Component
public final class SourceArtifacts implements VersionedArtifactReceiver {
    private static final String TABLE = "public.app_source_artifact";
    private static final RowMapper<Artifact> ARTIFACT = SourceArtifacts::read;

    private final JdbcTemplate database;
    private final ObjectMapper json;
    private final SourceWorkspaceStore states;
    private final SourceWorkspace lock;
    private final Path candidateRoot;
    private final Path root;
    private final Duration historyLifetime;

    public SourceArtifacts(DataSource dataSource, ObjectMapper json, WorkspaceProperties properties,
                           SourceWorkspaceStore states,
                           @Value("${paimeng.source.preview.history-lifetime:PT24H}") Duration historyLifetime) {
        if (historyLifetime.isZero() || historyLifetime.isNegative()) {
            throw new IllegalArgumentException("历史预览有效期必须为正数");
        }
        this.database = new JdbcTemplate(dataSource);
        this.json = json;
        this.states = states;
        this.lock = new SourceWorkspace(properties.getSourceRootDir());
        this.candidateRoot = properties.getSourceRootDir();
        this.root = candidateRoot.resolve("previews");
        this.historyLifetime = historyLifetime;
    }

    @Override
    public Receipt receive(BuildArtifact build, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        SourceWorkspaceState state = requireBuild(build);
        Path candidate = build.releaseRoot();
        if (!candidate.isAbsolute() || !candidate.equals(candidate.normalize()) || candidate.equals(candidateRoot)
                || !candidate.startsWith(candidateRoot) || candidate.startsWith(root)) {
            throw new IOException("构建候选必须位于 Java 源码卷内");
        }
        SourcePaths.checkedDirectories(candidateRoot, candidate);
        Path parent = root.resolve(Long.toString(build.appId()));
        SourcePaths.directories(parent);
        var hashes = ReleaseVolume.stageDirectory(parent, build.buildId(), candidate);
        database.update("""
                INSERT INTO public.app_source_artifact(artifact_id, app_id, repository_id, generation,
                    commit_id, revision, history, capability, hashes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (artifact_id) DO NOTHING
                """, build.buildId(), build.appId(), state.repositoryId(), state.generation(),
                build.commitId(), build.revision(), build.history(), UUID.randomUUID(), json.writeValueAsString(hashes));
        Artifact artifact = get(build.buildId()).orElseThrow();
        if (!artifact.matches(state, build) || !hashes.equals(hashes(artifact))) {
            throw new IOException("构建收据与不可变产物不一致");
        }
        return artifact.receipt();
    }

    @Override
    public void markReady(BuildArtifact build, Receipt receipt, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        var state = requireBuild(build);
        var artifact = get(receipt.artifactId()).orElseThrow();
        if (!artifact.matches(state, build) || !artifact.receipt().equals(receipt) || artifact.retired()) {
            throw new IOException("无法完成不匹配的产物收据");
        }
        database.update("""
                UPDATE public.app_source_artifact
                SET ready = true, expires_at = CASE WHEN history THEN clock_timestamp()
                    + make_interval(secs => ?) ELSE NULL END
                WHERE artifact_id = ? AND NOT ready AND NOT retired
                """, (double) historyLifetime.toSeconds(), artifact.id());
        if (!artifact.history()) {
            database.update("""
                    UPDATE public.app_source_artifact
                    SET expires_at = clock_timestamp() + interval '15 minutes'
                    WHERE app_id = ? AND repository_id = ? AND ready AND NOT retired AND NOT invalidated
                        AND NOT history AND expires_at IS NULL AND artifact_id <> (
                            SELECT artifact_id FROM public.app_source_artifact
                            WHERE app_id = ? AND repository_id = ? AND ready AND NOT retired
                                AND NOT invalidated AND NOT history
                            ORDER BY revision DESC, created_at DESC, artifact_id DESC LIMIT 1
                        )
                    """, state.appId(), state.repositoryId(), state.appId(), state.repositoryId());
        }
    }

    private SourceWorkspaceState requireBuild(BuildArtifact build) throws IOException {
        var state = states.requireLive(build.appId());
        boolean valid = Boolean.TRUE.equals(database.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM public.generation_source_build b JOIN public.generation_task t ON t.task_id = b.task_id
                    WHERE b.build_id = ? AND t.task_id = ? AND t.app_id = ? AND t.source_repository_id = ?
                        AND t.source_generation = ? AND b.commit_id = ? AND b.revision = ? AND b.input_hash = ?
                        AND b.history = ? AND b.status IN ('running', 'received', 'succeeded')
                )
                """, Boolean.class, build.buildId(), build.taskId(), build.appId(), state.repositoryId(),
                state.generation(), build.commitId(), build.revision(), build.inputHash(), build.history()));
        if (!valid) {
            throw new IOException("构建产物与持久构建记录不匹配");
        }
        return state;
    }

    Optional<Artifact> get(UUID id) {
        return database.query("SELECT * FROM " + TABLE + " WHERE artifact_id = ?", ARTIFACT, id).stream().findFirst();
    }

    Optional<Artifact> current(SourceWorkspaceState state) {
        return database.query("""
                SELECT * FROM public.app_source_artifact
                WHERE app_id = ? AND repository_id = ? AND ready AND NOT history AND NOT retired AND NOT invalidated
                ORDER BY revision DESC, created_at DESC, artifact_id DESC LIMIT 1
                """, ARTIFACT, state.appId(), state.repositoryId()).stream().findFirst();
    }

    Optional<String> currentCommit(SourceWorkspaceState state) {
        return database.query("""
                SELECT commit_id FROM public.generation_source_revision WHERE app_id = ? AND repository_id = ?
                ORDER BY revision DESC LIMIT 1
                """, (row, ordinal) -> row.getString(1), state.appId(), state.repositoryId()).stream().findFirst();
    }

    /** 由整卷损毁恢复在源码锁和恢复事务内调用，普通回收不影响已有预览。 */
    public void invalidateAfterLoss(SourceWorkspaceState fenced, long restoredRevision) {
        database.update("""
                UPDATE public.app_source_artifact SET invalidated = true
                WHERE app_id = ? AND repository_id = ? AND revision > ?
                """, fenced.appId(), fenced.repositoryId(), restoredRevision);
    }

    Path directory(Artifact artifact) throws IOException {
        Path directory = root.resolve(Long.toString(artifact.appId())).resolve(artifact.id().toString());
        SourcePaths.checkedDirectories(root, directory);
        return directory;
    }

    Map<String, String> hashes(Artifact artifact) throws IOException {
        return json.readValue(artifact.hashesJson(), new TypeReference<>() {});
    }

    @FunctionalInterface
    public interface PreviewWriter {
        void write(Path file, boolean editable, java.io.OutputStream output) throws IOException;
    }

    /** 初次查找只定位应用，在卷锁内复核能力链接和当前状态，再复制响应的内容。 */
    public WorkspaceResponseSnapshot snapshot(UUID capability, String resource, PreviewWriter writer) throws IOException {
        var match = byCapability(capability);
        if (match.isEmpty()) {
            return null;
        }
        return lock.withLock(Long.toString(match.get().appId()), ignored -> {
            var artifact = byCapability(capability).orElse(null);
            if (artifact == null) {
                return null;
            }
            var state = states.findVersioned(artifact.appId()).orElse(null);
            if (state == null || state.status() == SourceWorkspaceState.Status.DELETING
                    || !artifact.availableFor(state)
                    || (!artifact.visibleFor(state, databaseTime()) && !hasActiveConfirmation(artifact, state))) {
                return null;
            }
            try {
                Path path = directory(artifact);
                Path file = path.resolve(SourcePaths.relative(resource));
                SourcePaths.checkedDirectories(path, file.getParent());
                SourcePaths.singleFile(file);
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                    return null;
                }
                boolean editable = !artifact.history()
                        && current(state).filter(current -> current.id().equals(artifact.id())).isPresent();
                return WorkspaceResponseSnapshot.create(output -> writer.write(file, editable, output));
            } catch (NoSuchFileException | IllegalArgumentException invalid) {
                return null;
            }
        });
    }

    void retire(Artifact candidate) throws IOException {
        lock.withLock(Long.toString(candidate.appId()), ignored -> {
            boolean eligible = Boolean.TRUE.equals(database.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM public.app_source_artifact v JOIN public.app a ON a.id = v.app_id
                        WHERE v.artifact_id = ? AND NOT v.retired AND (
                            a."isDelete" <> 0 OR v.invalidated OR v.expires_at <= clock_timestamp()
                            OR NOT v.ready AND EXISTS (SELECT 1 FROM public.generation_source_build g
                                WHERE g.build_id = v.artifact_id AND g.status IN ('failed', 'cancelled'))
                        ) AND NOT EXISTS (SELECT 1 FROM public.app_source_confirmation c
                            WHERE c.artifact_id = v.artifact_id AND c.expires_at > clock_timestamp()
                                AND NOT v.invalidated AND a."isDelete" = 0)
                          AND NOT EXISTS (SELECT 1 FROM public.app_source_release r
                            WHERE r.artifact_id = v.artifact_id AND r.phase IN ('PREPARING', 'STAGED'))
                    )
                    """, Boolean.class, candidate.id()));
            if (eligible) {
                Path app = root.resolve(Long.toString(candidate.appId()));
                Path artifact = app.resolve(candidate.id().toString());
                if (SourcePaths.exists(artifact)) {
                    SourcePaths.checkedDirectories(root, artifact);
                    SourceWorkspace.deleteTemporaryTree(artifact);
                    SourcePaths.syncDirectory(app);
                }
                database.update("UPDATE public.app_source_artifact SET retired = true WHERE artifact_id = ?", candidate.id());
            }
            return null;
        });
    }

    java.util.List<Artifact> dueForRetirement(int limit) {
        return database.query("""
                SELECT v.* FROM public.app_source_artifact v JOIN public.app a ON a.id = v.app_id
                WHERE NOT v.retired AND (a."isDelete" <> 0 OR v.invalidated OR v.expires_at <= clock_timestamp()
                    OR NOT v.ready AND EXISTS (SELECT 1 FROM public.generation_source_build g
                        WHERE g.build_id = v.artifact_id AND g.status IN ('failed', 'cancelled')))
                    AND NOT EXISTS (SELECT 1 FROM public.app_source_confirmation c
                        WHERE c.artifact_id = v.artifact_id AND c.expires_at > clock_timestamp()
                            AND NOT v.invalidated AND a."isDelete" = 0)
                    AND NOT EXISTS (SELECT 1 FROM public.app_source_release r
                        WHERE r.artifact_id = v.artifact_id AND r.phase IN ('PREPARING', 'STAGED'))
                ORDER BY v.created_at LIMIT ?
                """, ARTIFACT, limit);
    }

    private boolean hasActiveConfirmation(Artifact artifact, SourceWorkspaceState state) {
        return Boolean.TRUE.equals(database.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.app_source_confirmation
                    WHERE artifact_id = ? AND app_id = ? AND repository_id = ? AND owner_id = ?
                      AND expires_at > clock_timestamp())
                """, Boolean.class, artifact.id(), state.appId(), state.repositoryId(), state.ownerId()));
    }

    private Optional<Artifact> byCapability(UUID capability) {
        return database.query("SELECT * FROM " + TABLE + " WHERE capability = ? AND ready AND NOT retired",
                ARTIFACT, capability).stream().findFirst();
    }

    Instant databaseTime() {
        return database.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }

    private static Artifact read(ResultSet row, int ordinal) throws SQLException {
        var expires = row.getObject("expires_at", OffsetDateTime.class);
        return new Artifact(row.getObject("artifact_id", UUID.class), row.getLong("app_id"),
                row.getObject("repository_id", UUID.class), row.getLong("generation"), row.getString("commit_id"),
                row.getLong("revision"), row.getBoolean("history"), row.getObject("capability", UUID.class),
                row.getString("hashes"), expires == null ? null : expires.toInstant(),
                row.getBoolean("ready"), row.getBoolean("retired"), row.getBoolean("invalidated"));
    }

    record Artifact(UUID id, long appId, UUID repository, long generation, String commit, long revision,
                    boolean history, UUID capability, String hashesJson, Instant expiresAt,
                    boolean ready, boolean retired, boolean invalidated) {
        boolean visibleFor(SourceWorkspaceState state, Instant now) {
            return availableFor(state) && (expiresAt == null || now.isBefore(expiresAt));
        }

        boolean availableFor(SourceWorkspaceState state) {
            return ready && !retired && !invalidated && appId == state.appId() && repository.equals(state.repositoryId());
        }

        boolean matches(SourceWorkspaceState state, BuildArtifact build) {
            return id.equals(build.buildId()) && appId == state.appId() && repository.equals(state.repositoryId())
                    && generation == state.generation() && commit.equals(build.commitId())
                    && revision == build.revision() && history == build.history();
        }

        Receipt receipt() {
            return new Receipt(id, "/api/static/v/" + capability + "/");
        }
    }
}
