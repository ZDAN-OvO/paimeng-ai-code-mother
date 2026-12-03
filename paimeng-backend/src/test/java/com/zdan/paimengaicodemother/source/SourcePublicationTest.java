package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService;
import com.zdan.paimengaicodemother.source.backup.SourceDeletion;
import com.zdan.paimengaicodemother.source.cos.FilePrivateObjectStorage;
import com.zdan.paimengaicodemother.source.generation.VersionedArtifactReceiver.BuildArtifact;
import com.zdan.paimengaicodemother.source.generation.VersionedArtifactReceiver.Receipt;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.PublicationStatus;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "PAIMENG_BACKUP_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
class SourcePublicationTest {
    @TempDir
    Path fixture;

    private final long app = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private final Ticket ticket = mock(Ticket.class);
    private final WriteBarrier barrier = mock(WriteBarrier.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private PGSimpleDataSource dataSource;
    private JdbcTemplate db;
    private WorkspaceProperties paths;
    private SourceWorkspaceStore states;
    private SourceWorkspaceState live;
    private SourceArtifacts artifacts;
    private SourceBackupService backups;
    private SourcePublication publication;
    private ReleaseVolume releases;
    private GenerationTaskStore deliveries;

    @BeforeEach
    void setUp() throws IOException {
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(System.getenv("PAIMENG_BACKUP_TEST_JDBC_URL"));
        db = new JdbcTemplate(dataSource);
        paths = settings(fixture.resolve("workspace"));
        states = new SourceWorkspaceStore(dataSource, paths);
        deliveries = new GenerationTaskStore(dataSource);
        artifacts = new SourceArtifacts(dataSource, json, paths, states, Duration.ofHours(24));
        releases = new ReleaseVolume(paths);
        db.update("INSERT INTO public.app(id, \"userId\", source_versioned) VALUES (?, 71, true)", app);
        db.update("INSERT INTO public.app_source_workspace(app_id, owner_id, repository_id) VALUES (?, 71, ?)",
                app, UUID.randomUUID());
        live = states.initialize(states.requireLive(app), ticket);
        var storage = new FilePrivateObjectStorage(fixture.resolve("object-store"), "test-delivery");
        backups = new SourceBackupService(dataSource, new SourceWorkspace(paths.getSourceRootDir()), states,
                barrier, storage.backup(), "test-delivery", fixture.resolve("bundle-scratch"),
                new SourceBackupService.Limits(1048576, 8388608, 8388608),
                validatedCandidate -> { }, Clock.systemUTC());
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("backup", backups);
        publication = new SourcePublication(dataSource, states, deliveries, paths, releases, artifacts,
                beans.getBeanProvider(SourceBackupService.class),
                new DeployProperties("https://sites.example.test", "https://studio.example.test"),
                mock(ScreenshotService.class), barrier, Duration.ofMinutes(30));
    }

    @Test
    void confirmsTheFixedPreviewAndRestoresArchivedReleaseAcrossSwitchAndDeletion() throws IOException {
        var first = build(1, "first.html", false);
        var approval = publication.confirm(live, first.artifactId(), ticket);
        assertThat(publication.publish(live, approval.token(), ticket).status()).isEqualTo(PublicationStatus.BACKUP_PENDING);
        var history = build(2, "second.html", true);
        assertThat(publication.status(live).preview().artifactId()).isEqualTo(first.artifactId());
        assertThat(publication.status(live).preview().stale()).isTrue();

        assertThat(backups.runBackup(app)).isTrue();
        var firstPublished = publication.publish(live, approval.token(), ticket);
        assertThat(firstPublished.status()).isEqualTo(PublicationStatus.PUBLISHED);
        assertThat(firstPublished.commitId()).isEqualTo(approval.commitId());
        String deployKey = db.queryForObject("SELECT \"deployKey\" FROM public.app WHERE id = ?", String.class, app);
        UUID releaseA = releases.current(deployKey).orElseThrow();
        assertThat(Files.readString(releases.directory(deployKey, releaseA).resolve("index.html"))).isEqualTo("first.html");

        Path archiveRoot = Files.createDirectory(fixture.resolve("archive"));
        var archive = new SourceReleaseArchive(archiveRoot, dataSource, json, paths, releases, artifacts, states,
                deliveries, barrier);
        var approvalB = publication.confirm(live, history.artifactId(), ticket);
        db.update("""
                UPDATE public.app_source_confirmation SET expires_at = clock_timestamp() - interval '1 second'
                WHERE artifact_id = ?
                """, history.artifactId());
        assertThat(publication.publish(live, approvalB.token(), ticket).status()).isEqualTo(PublicationStatus.CONFIRMATION_EXPIRED);
        var stillHistory = publication.confirm(live, history.artifactId(), ticket);
        assertThat(publication.publish(live, stillHistory.token(), ticket).status()).isEqualTo(PublicationStatus.PUBLISHED);
        UUID releaseB = releases.current(deployKey).orElseThrow();
        assertThat(releaseB).isNotEqualTo(releaseA);
        archive.checkpoint(releaseA, ticket);
        archive.checkpoint(releaseB, ticket);
        assertThat(Files.readString(releases.directory(deployKey, releaseA).resolve("index.html"))).isEqualTo("first.html");

        var restoredPaths = settings(fixture.resolve("restored"));
        var restored = new ReleaseVolume(restoredPaths);
        var recovery = new SourceReleaseArchive(archiveRoot, dataSource, json, restoredPaths, restored, artifacts,
                states, deliveries, barrier);
        recovery.restoreCurrent(live, releaseB, ticket);
        assertThat(restored.current(deployKey)).contains(releaseB);
        assertThat(Files.readString(restored.directory(deployKey, releaseB).resolve("index.html"))).isEqualTo("second.html");
        assertThatThrownBy(() -> recovery.restoreCurrent(live, releaseA, ticket)).isInstanceOf(IOException.class);

        SourceWorkspaceState tombstone = states.registerDeletion(app, ticket);
        assertThat(new SourceDeletion(backups, publication).continueIfReady(tombstone, ticket)).isTrue();
        assertThat(states.deletionCompleted(tombstone)).isTrue();
        assertThatThrownBy(() -> releases.activate(deployKey, releaseB, releaseA)).isInstanceOf(IOException.class);
    }

    @Test
    void confirmationKeepsItsFixedPreviewReadableUntilConfirmationExpires() throws IOException {
        var receipt = build(1, "待确认的内容", false);
        var confirmation = publication.confirm(live, receipt.artifactId(), ticket);
        build(2, "后续草稿", false);
        db.update("""
                UPDATE public.app_source_artifact SET expires_at = clock_timestamp() - interval '1 second'
                WHERE artifact_id = ?
                """, receipt.artifactId());
        UUID capability = UUID.fromString(receipt.previewUrl().split("/")[4]);
        try (var snapshot = artifacts.snapshot(capability, "index.html", (file, editable, output) -> {
            assertThat(editable).isFalse();
            Files.copy(file, output);
        })) {
            assertThat(snapshot).isNotNull();
            assertThat(Files.readString(snapshot.path())).isEqualTo("待确认的内容");
        }
        db.update("""
                UPDATE public.app_source_confirmation SET expires_at = clock_timestamp() - interval '1 second'
                WHERE artifact_id = ?
                """, receipt.artifactId());
        assertThat(artifacts.snapshot(capability, "index.html", (file, editable, output) -> Files.copy(file, output)))
                .isNull();
        assertThat(publication.publish(live, confirmation.token(), ticket).status())
                .isEqualTo(PublicationStatus.CONFIRMATION_EXPIRED);
    }

    private Receipt build(long revision, String html, boolean history) throws IOException {
        String commit = states.withActiveWorkspace(live, workspace -> {
            workspace.write("index.html", html.getBytes(StandardCharsets.UTF_8));
            return workspace.commit("测试产物 " + revision);
        });
        UUID build = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        db.update("""
                INSERT INTO public.generation_task(task_id, app_id, user_id, client_request_id, code_gen_type,
                    message, status, result_committed, cleaned_at, source_repository_id, source_generation, source_settled)
                VALUES (?, ?, 71, ?, 'html', 'fixture', 'SUCCEEDED', true, clock_timestamp(), ?, ?, true)
                """, task, app, "request-" + revision, live.repositoryId(), live.generation());
        db.update("""
                INSERT INTO public.generation_source_revision (app_id, repository_id, revision, commit_id, task_id)
                VALUES (?, ?, ?, ?, ?)
                """, app, live.repositoryId(), revision, commit, task);
        db.update("""
                INSERT INTO public.generation_source_build
                    (build_id, task_id, operation_id, phase, history, commit_id, revision, input_hash,
                      fingerprint, execution_token_hash, status)
                VALUES (?, ?, ?, 'build', ?, ?, ?, 'input-hash', 'fingerprint', 'token-hash', 'running')
                """, build, task, UUID.randomUUID(), history, commit, revision);
        Path directory = Files.createDirectories(paths.getSourceRootDir().resolve(".fixture").resolve(build.toString()));
        Files.writeString(directory.resolve("index.html"), html);
        var candidate = new BuildArtifact(app, task, build, commit, revision, "input-hash", null,
                json.createObjectNode(), history, directory);
        var receipt = artifacts.receive(candidate, ticket);
        UUID capability = UUID.fromString(receipt.previewUrl().split("/")[4]);
        assertThat(artifacts.snapshot(capability, "index.html", (file, editable, output) -> Files.copy(file, output)))
                .isNull();
        artifacts.markReady(candidate, receipt, ticket);
        try (var snapshot = artifacts.snapshot(capability, "index.html", (file, editable, output) -> {
            assertThat(editable).isEqualTo(!history);
            Files.copy(file, output);
        })) {
            assertThat(Files.readString(snapshot.path())).isEqualTo(html);
        }
        backups.enqueueCommitted(live, revision, commit, ticket);
        return receipt;
    }

    private static WorkspaceProperties settings(Path root) {
        return new WorkspaceProperties(root.toString(), "output", "stage", "deploy", "shots", "source");
    }
}
