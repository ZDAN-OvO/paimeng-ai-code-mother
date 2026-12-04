package com.zdan.paimengaicodemother.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.config.DeployProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.service.ScreenshotService;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import com.zdan.paimengaicodemother.source.state.VersionedAppHandlers.DeliveryState;
import com.zdan.paimengaicodemother.task.GenerationTaskStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@EnabledOnOs(OS.LINUX)
@EnabledIfEnvironmentVariable(named = "PAIMENG_BACKUP_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
class LegacySourceDeliveryDatabaseTest {
    @TempDir
    Path fixture;

    private final long appId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private final String deployKey = UUID.randomUUID().toString().substring(0, 6);
    private final WriteBarrier.Ticket ticket = mock(WriteBarrier.Ticket.class);
    private final DeployProperties deploy = new DeployProperties("https://sites.example.test", "https://studio.example.test");
    private PGSimpleDataSource dataSource;
    private JdbcTemplate db;
    private WorkspaceProperties paths;
    private SourceWorkspaceStore states;
    private SourceWorkspaceState live;
    private LegacySourceDelivery delivery;
    private Path oldProject;

    @BeforeEach
    void setUp() throws IOException {
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(System.getenv("PAIMENG_BACKUP_TEST_JDBC_URL"));
        db = new JdbcTemplate(dataSource);
        paths = new WorkspaceProperties(fixture.toString(), "output", "stage", "deploy", "shots");
        states = new SourceWorkspaceStore(dataSource, paths);
        delivery = new LegacySourceDelivery(dataSource, paths, deploy);
        db.update("""
                INSERT INTO public.app (id, "userId", source_versioned, "codeGenType", "deployKey")
                VALUES (?, 71, true, 'vue_project', ?)
                """, appId, deployKey);
        db.update("INSERT INTO public.app_source_workspace(app_id, owner_id, repository_id) VALUES (?, 71, ?)",
                appId, UUID.randomUUID());
        live = states.initialize(states.requireLive(appId), ticket);
        String project = "vue_project_" + appId;
        db.update("""
                INSERT INTO public.app_source_legacy_delivery(app_id, preview_relative, download_relative, deploy_key)
                VALUES (?, ?, ?, ?)
                """, appId, project + "/dist", project, deployKey);
        oldProject = paths.getCodeOutputRootDir().resolve(project);
        Files.createDirectories(oldProject.resolve("dist/assets"));
        Files.writeString(oldProject.resolve("dist/index.html"), "旧正式页");
        Files.writeString(oldProject.resolve("dist/assets/site.js"), "旧资源");
        Files.writeString(oldProject.resolve("package.json"), "{}");
    }

    @Test
    void databaseRevocationAndFirstReadyBuildFenceLegacyReadsButKeepThePriorPublicUrl() throws Exception {
        String initial = token();
        assertResource(initial, "index.html", "旧正式页");
        assertResource(initial, "assets/site.js", "旧资源");
        assertThat(delivery.revoke(live, ticket)).isTrue();
        assertDenied(initial);
        String current = token();
        assertThat(current).isNotEqualTo(initial);
        recordArtifact(true, true);
        UUID currentBuild = recordArtifact(false, false);
        assertResource(current, "assets/site.js", "旧资源");
        assertThat(delivery.download(live, new MockHttpServletResponse())).isTrue();
        db.update("UPDATE public.app_source_artifact SET ready = true WHERE artifact_id = ?", currentBuild);
        assertDenied(current);
        var status = delivery.status(live, new DeliveryState(null, null));
        assertThat(status.legacyPreview()).isNull();
        assertThat(status.legacyPublicationUrl()).isEqualTo(deploy.getDeployUrl(deployKey));
        assertThat(delivery.download(live, new MockHttpServletResponse())).isFalse();
        db.update("UPDATE public.app_source_artifact SET invalidated = true, retired = true WHERE artifact_id = ?",
                currentBuild);
        assertDenied(current);
        assertThat(delivery.status(live, new DeliveryState(null, null)).legacyPreview()).isNull();
    }

    @Test
    void rejectsSymlinksAndTombstoneImmediatelyKeepsTheExistingDeploymentDisablePath() throws Exception {
        String token = token();
        Files.createSymbolicLink(oldProject.resolve("dist/assets/disallowed.js"), Path.of("..", "index.html"));
        assertThat(delivery.preview(appId, token, "assets/disallowed.js")).isNull();
        Files.createSymbolicLink(oldProject.resolve("source-alias.json"), Path.of("package.json"));
        assertThatThrownBy(() -> delivery.download(live, new MockHttpServletResponse()))
                .isInstanceOf(BusinessException.class);
        assertResource(token, "assets/site.js", "旧资源");

        Path publicSite = Files.createDirectories(paths.getCodeDeployRootDir().resolve(deployKey));
        Files.writeString(publicSite.resolve("index.html"), "旧上线页");
        var tombstone = states.registerDeletion(appId, ticket);
        assertThat(states.deletionCompleted(tombstone)).isFalse();
        assertDenied(token);
        assertThat(delivery.status(live, new DeliveryState(null, null)).legacyPublicationUrl()).isNull();

        var beans = new DefaultListableBeanFactory();
        var artifacts = new SourceArtifacts(dataSource, new ObjectMapper(), paths, states, Duration.ofHours(24));
        var publication = new SourcePublication(dataSource, states, new GenerationTaskStore(dataSource), paths,
                new ReleaseVolume(paths), artifacts, beans.getBeanProvider(SourceBackupService.class), deploy,
                mock(ScreenshotService.class), mock(WriteBarrier.class), Duration.ofMinutes(30));
        assertThat(publication.quiesceAndDisable(tombstone, ticket)).isTrue();
        assertThat(paths.getCodeDeployRootDir().resolve(".paimeng/disabled").resolve(deployKey)).isRegularFile();
        assertThat(Files.readString(publicSite.resolve("index.html"))).isEqualTo("旧上线页");
    }

    private UUID recordArtifact(boolean history, boolean ready) {
        UUID artifactId = UUID.randomUUID();
        db.update("""
                INSERT INTO public.app_source_artifact(artifact_id, app_id, repository_id, generation, commit_id,
                    revision, history, capability, hashes, ready)
                VALUES (?, ?, ?, ?, ?, 1, ?, ?, '{}'::jsonb, ?)
                """, artifactId, appId, live.repositoryId(), live.generation(), "a".repeat(40), history,
                UUID.randomUUID(), ready);
        return artifactId;
    }

    private String token() {
        return delivery.status(live, new DeliveryState(null, null)).legacyPreview().url().split("/")[5];
    }

    private void assertResource(String token, String resource, String expected) throws IOException {
        try (var snapshot = delivery.preview(appId, token, resource)) {
            assertThat(snapshot).isNotNull();
            assertThat(Files.readString(snapshot.path())).isEqualTo(expected);
        }
    }

    private void assertDenied(String token) throws IOException {
        assertThat(delivery.preview(appId, token, "index.html")).isNull();
        assertThat(delivery.preview(appId, token, "assets/site.js")).isNull();
    }
}
