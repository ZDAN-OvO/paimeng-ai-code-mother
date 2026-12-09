package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.model.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "PG_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
class WorkspacePublicationTest {
    private final long app = ThreadLocalRandom.current().nextLong(1_000_000L, Long.MAX_VALUE - 2);
    private final User owner = User.builder().id(app + 1).userRole("user").build();
    private final WorkspaceFiles files = new WorkspaceFiles(new ChatImageProperties("fixture-private", 900));
    @TempDir
    Path root;
    private JdbcTemplate jdbc;
    private GenerationTaskStore store;
    private WorkspaceProperties workspace;

    @BeforeEach
    void prepare() {
        var dataSource = new DriverManagerDataSource(System.getenv("PG_TEST_JDBC_URL"),
                System.getenv("PG_TEST_USERNAME"), System.getenv("PG_TEST_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        store = new GenerationTaskStore(dataSource);
        workspace = new WorkspaceProperties(root.toString(), "code_output", "code_staging", "code_deploy", "screenshots");
    }

    @AfterEach
    void clearFixtures() {
        jdbc.update("DELETE FROM workspace_publication WHERE app_id = ?", app);
        jdbc.update("DELETE FROM generation_task WHERE app_id = ?", app);
        jdbc.update("DELETE FROM app WHERE id = ?", app);
    }

    @Test
    void recoversFirstMoveWithTheOriginalKeyAndExcludesIgnoredAndGitFiles() throws IOException {
        Path project = project("html");
        Files.writeString(project.resolve(".gitignore"), "ignored.txt\n");
        Files.writeString(project.resolve("index.html"), "<p>已验证</p>");
        WorkspaceGitFixture.commit(project, "首次发布");
        Files.writeString(project.resolve("ignored.txt"), "不发布");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "html", project, null);
        var crashed = new WorkspacePublicationService(store, workspace, files, null) {
            @Override
            void afterFirstPublicationMoveToTarget(GenerationTaskStore.Publication journal) {
                throw new IllegalStateException("模拟移动后进程停止");
            }
        };
        assertThat(crashed.status(app, owner).deployable()).isTrue();
        assertThatThrownBy(() -> crashed.publish(app, owner)).hasMessage("模拟移动后进程停止");
        assertThat(store.pendingPublications()).contains(app);
        assertThat(crashed.status(app, owner).reasonCode()).isEqualTo("PUBLICATION_PENDING");
        String key = jdbc.queryForObject("SELECT deploy_key FROM workspace_publication WHERE app_id = ?", String.class, app);
        assertThat(store.app(app).getDeployKey()).isNull();

        var restarted = service();
        restarted.recover(app);
        restarted.recover(app);
        assertThat(store.app(app).getDeployKey()).isEqualTo(key);
        assertThat(store.pendingPublications()).doesNotContain(app);
        Path published = workspace.getCodeDeployRootDir().resolve(key);
        assertThat(published.resolve("index.html")).hasContent("<p>已验证</p>");
        assertThat(published.resolve("ignored.txt")).doesNotExist();
        assertThat(published.resolve(".git")).doesNotExist();
        assertThat(workspace.getCodeDeployRootDir().resolve(".code_deploy-prepare")).doesNotExist();
    }

    @Test
    void preservesOldPublishOnCopyFailureAndRecoversBetweenMoves() throws IOException {
        Path project = project("html");
        Files.writeString(project.resolve("index.html"), "<p>旧版本</p>");
        Files.writeString(project.resolve("old.css"), "body{}");
        WorkspaceGitFixture.commit(project, "旧版本");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "html", project, null);
        String key = service().publish(app, owner);
        Path target = workspace.getCodeDeployRootDir().resolve(key);

        Files.writeString(project.resolve("index.html"), "<p>新版本</p>");
        Files.delete(project.resolve("old.css"));
        WorkspaceGitFixture.commit(project, "新版本");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "html", project, null);
        var copyFailure = new WorkspacePublicationService(store, workspace, files, null) {
            @Override
            void prepareFiles(Path destination, java.util.List<WorkspaceFiles.Entry> artifacts) throws IOException {
                Files.createDirectory(destination);
                Files.writeString(destination.resolve("index.html"), "不完整");
                throw new IOException("模拟复制失败");
            }
        };
        assertThatThrownBy(() -> copyFailure.publish(app, owner)).hasMessage("发布工作区失败");
        assertThat(target.resolve("index.html")).hasContent("<p>旧版本</p>");
        assertThat(store.pendingPublications()).doesNotContain(app);

        var interrupted = new WorkspacePublicationService(store, workspace, files, null) {
            @Override
            void move(Path from, Path to) throws IOException {
                if (to.equals(target)) {
                    throw new IOException("模拟旧版移开后进程停止");
                }
                super.move(from, to);
            }
        };
        assertThatThrownBy(() -> interrupted.publish(app, owner)).isInstanceOfSatisfying(WorkspaceConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo("PUBLICATION_PENDING"));
        assertThat(target).doesNotExist();
        assertThat(store.pendingPublications()).contains(app);
        service().recover(app);
        assertThat(store.app(app).getDeployKey()).isEqualTo(key);
        assertThat(target.resolve("index.html")).hasContent("<p>新版本</p>");
        assertThat(target.resolve("old.css")).doesNotExist();
        assertThat(store.pendingPublications()).doesNotContain(app);
    }

    @Test
    void blocksVueIgnoredSourcesAndAnInvalidatedOrMismatchedArtifact() throws IOException {
        Path project = project("vue_project");
        Path dist = Files.createDirectory(project.resolve("dist"));
        Files.writeString(project.resolve(".gitignore"), "dist/\nnode_modules/\nhidden.vue\n");
        Files.writeString(project.resolve("index.html"), "<div id=app></div>");
        Files.writeString(dist.resolve("index.html"), "<p>已验证</p>");
        WorkspaceGitFixture.commit(project, "Vue 源码");
        String digest = WorkspaceFiles.digest(files.entries(dist, false, true));
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "vue_project", project, digest);
        assertThat(service().status(app, owner).deployable()).isTrue();

        Files.writeString(project.resolve("hidden.vue"), "参与构建的源码");
        assertThat(service().status(app, owner).reasonCode()).isEqualTo("WORKSPACE_DIRTY");
        assertThat(service().status(app, owner).hasUncommitted()).isTrue();
        Files.delete(project.resolve("hidden.vue"));
        Files.writeString(dist.resolve("index.html"), "<p>部分构建</p>");
        assertThat(service().status(app, owner).reasonCode()).isEqualTo("BUILD_UNVERIFIED");
        Files.writeString(dist.resolve("index.html"), "<p>已验证</p>");

        jdbc.update("UPDATE generation_task SET validation_tree_oid = NULL WHERE app_id = ?", app);
        assertThat(service().status(app, owner).reasonCode()).isEqualTo("BUILD_UNVERIFIED");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "vue_project", project, digest);
        assertThat(service().status(app, owner).deployable()).isTrue();
    }

    @Test
    void comparesRawSourceWhenAttributesNormalizeLineEndings() throws IOException {
        Path project = project("html");
        String original = "<p>已验证</p>\r\n";
        Files.writeString(project.resolve(".gitattributes"), "*.html text eol=lf\n");
        Files.writeString(project.resolve("index.html"), original);
        WorkspaceGitFixture.run(project, "init", "--initial-branch=main", "--template=");
        for (String name : java.util.List.of(".gitattributes", "index.html")) {
            String blob = WorkspaceGitFixture.run(project, "hash-object", "--no-filters", "-w", name);
            WorkspaceGitFixture.run(project, "update-index", "--add", "--cacheinfo", "100644", blob, name);
        }
        WorkspaceGitFixture.run(project, "commit", "-m", "保留源码原始换行");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "html", project, null);
        assertThat(WorkspaceGitFixture.run(project, "status", "--porcelain")).contains("M index.html");
        assertThat(service().status(app, owner).hasUncommitted()).isFalse();
        assertThat(service().status(app, owner).deployable()).isTrue();
        String key = service().publish(app, owner);
        assertThat(Files.readString(workspace.getCodeDeployRootDir().resolve(key).resolve("index.html")))
                .isEqualTo(original);

        Files.writeString(project.resolve("index.html"), "<p>真实改动</p>\r\n");
        assertThat(service().status(app, owner).reasonCode()).isEqualTo("WORKSPACE_DIRTY");
        Files.writeString(project.resolve("index.html"), original);
        Files.writeString(project.resolve("new.css"), "body{}");
        assertThat(service().status(app, owner).reasonCode()).isEqualTo("WORKSPACE_DIRTY");
    }

    @Test
    void distinguishesUninitializedUnbornAndStashedVersionsFromPendingWriters() throws IOException {
        Path project = project("html");
        var service = service();
        assertThat(service.status(app, owner).reasonCode()).isEqualTo("WORKSPACE_UNINITIALIZED");
        WorkspaceGitFixture.run(project, "init", "--initial-branch=main", "--template=");
        assertThat(service.status(app, owner).repositoryState()).isEqualTo("ready");
        assertThat(service.status(app, owner).headCommit()).isNull();
        assertThat(service.status(app, owner).reasonCode()).isEqualTo("NO_COMMIT");
        Files.writeString(project.resolve("index.html"), "<p>已有版本</p>");
        WorkspaceGitFixture.commit(project, "已有版本");
        WorkspaceGitFixture.receipt(jdbc, app, owner.getId(), "html", project, null);
        WorkspaceGitFixture.run(project, "update-ref", "refs/paimeng/stashes/" + UUID.randomUUID(), "HEAD");
        assertThat(service.status(app, owner).stashCount()).isEqualTo(1);
        assertThat(service.status(app, owner).deployable()).isTrue();

        jdbc.update("UPDATE generation_task SET writer_pending = true WHERE app_id = ?", app);
        assertThat(service.status(app, owner).hasActiveTask()).isFalse();
        assertThat(service.status(app, owner).writerPending()).isTrue();
        assertThat(service.status(app, owner).reasonCode()).isEqualTo("WRITER_PENDING");
        assertThatThrownBy(() -> service.publish(app, owner)).isInstanceOfSatisfying(WorkspaceConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo("WRITER_PENDING"));
    }

    private WorkspacePublicationService service() {
        return new WorkspacePublicationService(store, workspace, files, null);
    }

    private Path project(String type) throws IOException {
        jdbc.update("INSERT INTO app(id, \"userId\", \"codeGenType\") VALUES (?, ?, ?)", app, owner.getId(), type);
        return Files.createDirectories(workspace.getCodeOutputRootDir().resolve(type + "_" + app));
    }
}
