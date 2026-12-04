package com.zdan.paimengaicodemother.source.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static com.zdan.paimengaicodemother.source.migration.LegacySourceMigration.Stage.BEFORE_REGISTRATION_COMMIT;
import static com.zdan.paimengaicodemother.source.migration.LegacySourceMigration.Stage.CANDIDATE_READY;
import static com.zdan.paimengaicodemother.source.migration.LegacySourceMigration.Stage.REPOSITORY_PREPARED;
import static com.zdan.paimengaicodemother.source.migration.LegacySourceMigration.Stage.WORKSPACE_READY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@EnabledOnOs(OS.LINUX)
class LegacySourceMigrationTest {
    private static final String EPOCH = "migration-test";
    private static final Path SCHEMAS = Path.of("..", "sql", "pg");
    private static final long OWNER = 776L;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final WriteBarrier barrier = mock(WriteBarrier.class);
    @TempDir Path temp;
    private WorkspaceProperties paths;
    private Path evidence;
    private JdbcTemplate admin;
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private String database;
    private List<String> schema;

    @BeforeEach
    void createsIsolatedDatabaseAndVolumes() throws Exception {
        String url = System.getenv("PG_TEST_JDBC_URL");
        assumeTrue(url != null && url.startsWith("jdbc:postgresql://"), "需要隔离的 PostgreSQL CI 服务");
        String user = System.getenv("PG_TEST_USERNAME");
        String password = System.getenv("PG_TEST_PASSWORD");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        String dbName = "source_import_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE DATABASE " + dbName);
        database = dbName;
        int queryIndex = url.indexOf('?');
        String location = queryIndex < 0 ? url : url.substring(0, queryIndex);
        String query = queryIndex < 0 ? "" : url.substring(queryIndex);
        var isolatedUrl = location.substring(0, location.lastIndexOf('/') + 1) + database + query;
        source = new DriverManagerDataSource(isolatedUrl, user, password);
        db = new JdbcTemplate(source);
        for (String script : List.of("01_init_java_db.sql", "03_generation_task.sql", "05_java_task_cancel.sql",
                "10_java_source_history.sql", "11_java_source_backup.sql", "12_java_source_generation.sql",
                "13_java_source_delivery.sql")) {
            db.execute(Files.readString(SCHEMAS.resolve(script)));
        }
        schema = List.of(Files.readString(SCHEMAS.resolve("14_java_source_migration.sql")),
                Files.readString(SCHEMAS.resolve("15_java_source_legacy_preview.sql")));
        paths = new WorkspaceProperties(temp.toRealPath().toString(), "code_output", "code_staging", "code_deploy",
                "screenshots", "source");
        Files.createDirectory(paths.getCodeOutputRootDir());
        Files.createDirectory(paths.getCodeStagingRootDir());
        Files.createDirectory(paths.getCodeDeployRootDir());
        evidence = Files.createDirectory(temp.toRealPath().resolve("evidence"));
    }

    @AfterEach
    void dropsOnlyFixtureDatabase() {
        if (database != null) {
            admin.execute("DROP DATABASE " + database);
        }
    }

    @Test
    void importsSuccessfulLegacyDeliveryWithoutTaskRevision() throws Exception {
        app(101, "html", false, null);
        staticProject(101);
        deployment(101, "Live01");
        db.update("INSERT INTO chat_history(id, message, \"messageType\", \"appId\", \"userId\") VALUES (1, '原聊天', 'ai', 101, ?)", OWNER);
        var migration = migration();
        var inventory = migration.inventory();
        assertThat(inventory.apps().getFirst().pending()).isEmpty();
        assertThat(inventory.apps().getFirst().delivery())
                .isEqualTo(new LegacySourceMigration.Delivery("html_101", "html_101", "Live01"));
        assertThat(schemaInstalled()).isFalse();
        assertThat(paths.getSourceRootDir()).doesNotExist();

        assertThat(migration.apply(EPOCH, inventory, evidence, schema))
                .isEqualTo(new LegacySourceMigration.Result(1, 1, 0, 0));
        var head = head(101);
        assertThat(head).matches("[0-9a-f]{40}");
        assertThat(db.queryForMap("SELECT kind, task_id, commit_id FROM generation_source_revision WHERE app_id = 101"))
                .containsEntry("kind", "IMPORT").containsEntry("task_id", null).containsEntry("commit_id", head);
        assertThat(db.queryForMap("SELECT phase, commit_id FROM app_source_backup_queue WHERE app_id = 101"))
                .containsEntry("phase", "QUEUED").containsEntry("commit_id", head);
        assertThat(db.queryForObject("SELECT count(*) FROM generation_task", Long.class)).isZero();
        assertThat(db.queryForObject("SELECT message FROM chat_history WHERE id = 1", String.class)).isEqualTo("原聊天");
        assertThat(paths.getCodeOutputRootDir().resolve("html_101/index.html")).hasContent("<h1>old 101</h1>");
        assertThat(paths.getCodeDeployRootDir().resolve("Live01/main.js")).hasContent("console.log('old');");
    }

    @Test
    void replaysRepositoryCreationAndCandidateWithIdenticalCommit() throws Exception {
        app(102, "html", false, null);
        staticProject(102);
        var inventory = migration().inventory();
        assertThatThrownBy(() -> migration((stage, id) -> {
            if (stage == REPOSITORY_PREPARED) {
                throw new IOException("仓库新建后模拟中止");
            }
        }).apply(EPOCH, inventory, evidence, schema)).isInstanceOf(IOException.class);
        var repository = repository(102);
        assertThat(versioned(102)).isFalse();
        assertThat(active(102)).doesNotExist();
        var candidateHead = new String[1];
        assertThatThrownBy(() -> migration((stage, id) -> {
            if (stage == CANDIDATE_READY) {
                candidateHead[0] = Files.readString(active(id).getParent()
                        .resolve(".migration-candidate-" + repository + "/git/refs/heads/main")).strip();
                throw new IOException("候选提交后模拟中止");
            }
        }).apply(EPOCH, inventory, evidence, schema)).isInstanceOf(IOException.class);
        assertThat(candidateHead[0]).matches("[0-9a-f]{40}");
        assertThat(active(102)).doesNotExist();
        migration().apply(EPOCH, inventory, evidence, schema);
        assertThat(repository(102)).isEqualTo(repository);
        assertThat(head(102)).isEqualTo(candidateHead[0]);
    }

    @Test
    void replaysCommittedWorkspaceAndRollsBackAllRegistrationRows() throws Exception {
        app(103, "html", false, null);
        staticProject(103);
        var original = migration().inventory();
        assertThatThrownBy(() -> migration((stage, id) -> {
            if (stage == WORKSPACE_READY) {
                throw new IOException("工作区已安装、PG 未登记时模拟中止");
            }
        }).apply(EPOCH, original, evidence, schema)).isInstanceOf(IOException.class);
        String head = head(103);
        var repository = repository(103);
        assertThat(versioned(103)).isFalse();
        assertThatThrownBy(() -> migration((stage, id) -> {
            if (stage == BEFORE_REGISTRATION_COMMIT) {
                assertThat(versioned(103)).isFalse();
                assertThat(eachRegistrationCount(103)).containsExactly(0L, 0L, 0L, 0L);
                throw new IOException("PG 登记事务提交前模拟中止");
            }
        }).apply(EPOCH, original, evidence, schema)).isInstanceOf(IOException.class);
        assertThat(eachRegistrationCount(103)).containsExactly(0L, 0L, 0L, 0L);
        migration().apply(EPOCH, original, evidence, schema);
        migration().apply(EPOCH, original, evidence, schema);
        assertThat(repository(103)).isEqualTo(repository);
        assertThat(head(103)).isEqualTo(head);
        assertThat(eachRegistrationCount(103)).containsExactly(1L, 1L, 1L, 1L);
    }

    @Test
    void refusesLinkedPathAndDoesNotFlipVersionFlag() throws Exception {
        app(104, "vue_project", false, null);
        var formal = Files.createDirectory(paths.getCodeOutputRootDir().resolve("vue_project_104"));
        Files.writeString(formal.resolve("package.json"), "{}");
        Files.createSymbolicLink(formal.resolve("node_modules"), evidence);
        var inventory = migration().inventory();
        assertThat(inventory.apps().getFirst().blocked()).contains("存在链接");
        assertThatThrownBy(() -> migration().apply(EPOCH, inventory, evidence, schema)).hasMessageContaining("存在链接");
        assertThat(versioned(104)).isFalse();
        assertThat(schemaInstalled()).isFalse();
        assertThat(paths.getSourceRootDir()).doesNotExist();
    }

    @Test
    void refusesSuccessfulMissingSourceAndUnsettledTask() throws Exception {
        app(105, "html", false, null);
        app(106, "html", false, null);
        task(105, "SUCCEEDED", true);
        task(106, "RUNNING", false);
        var inventory = migration().inventory();
        assertThat(inventory.apps().getFirst().blocked()).contains("缺可信源码");
        assertThat(inventory.apps().getLast().pending()).singleElement().satisfies(task -> {
            assertThat(task.status()).isEqualTo("RUNNING");
            assertThat(task.stagingRelative()).startsWith("html_106/");
            assertThat(task.backupRelative()).endsWith(".bak");
        });
        assertThatThrownBy(() -> migration().apply(EPOCH, inventory, evidence, schema)).hasMessageContaining("缺可信源码");
        assertThat(versioned(105)).isFalse();
        assertThat(versioned(106)).isFalse();
        assertThat(schemaInstalled()).isFalse();
    }

    @Test
    void leavesEmptyAndFailedWithoutHistorySkipsVersionedAndDisablesDeletedSite() throws Exception {
        app(107, "html", false, null);
        app(108, "html", false, null);
        task(108, "FAILED", true);
        app(109, "html", false, null);
        UUID existing = UUID.randomUUID();
        db.update("UPDATE app SET source_versioned = TRUE WHERE id = 109");
        db.update("INSERT INTO app_source_workspace(app_id, owner_id, repository_id) VALUES (109, ?, ?)", OWNER, existing);
        var oldTask = task(109, "SUCCEEDED", true);
        db.update("""
                INSERT INTO generation_source_revision(app_id, repository_id, revision, commit_id, task_id)
                VALUES (109, ?, 1, ?, ?)
                """, existing, "1".repeat(40), oldTask);
        app(110, "html", true, null);
        var oldSite = deployment(110, "Dead01");
        var deletedSource = Files.createDirectory(paths.getCodeOutputRootDir().resolve("html_110"));
        Files.createSymbolicLink(deletedSource.resolve("index.html"), oldSite.resolve("index.html"));

        var original = migration().inventory();
        assertThat(migration().apply(EPOCH, original, evidence, schema))
                .isEqualTo(new LegacySourceMigration.Result(4, 2, 1, 1));
        migration().apply(EPOCH, original, evidence, schema);
        for (long id : List.of(107L, 108L)) {
            assertThat(versioned(id)).isTrue();
            assertThat(head(id)).isNull();
            assertThat(eachRegistrationCount(id)).containsExactly(1L, 0L, 0L, 1L);
        }
        assertThat(db.queryForObject("SELECT repository_id FROM app_source_workspace WHERE app_id = 109", UUID.class))
                .isEqualTo(existing);
        assertThat(eachRegistrationCount(109)).containsExactly(1L, 1L, 0L, 0L);
        assertThat(db.queryForMap("SELECT kind, task_id FROM generation_source_revision WHERE app_id = 109"))
                .containsEntry("kind", "GENERATION").containsEntry("task_id", oldTask);
        assertThat(versioned(110)).isFalse();
        assertThat(active(110)).doesNotExist();
        assertThat(eachRegistrationCount(110)).containsExactly(0L, 0L, 0L, 0L);
        assertThat(paths.getCodeDeployRootDir().resolve(".paimeng/disabled/Dead01")).isRegularFile().isEmptyFile();
        assertThat(oldSite.resolve("main.js")).exists();
    }

    @Test
    void requiresMatchingVueEvidenceAndKeepsOriginalVueDeliveryUntouched() throws Exception {
        app(111, "vue_project", false, null);
        Path project = Files.createDirectory(paths.getCodeOutputRootDir().resolve("vue_project_111"));
        Files.writeString(project.resolve("package.json"), "{\"name\":\"sample\"}");
        Files.writeString(project.resolve("index.html"), "<div id=app></div>");
        Files.writeString(project.resolve("package-lock.json"), "{}");
        Files.createDirectory(project.resolve("dist"));
        Files.writeString(project.resolve("dist/index.html"), "<h1>旧预览</h1>");
        Files.createDirectory(project.resolve("node_modules"));
        Files.writeString(project.resolve("node_modules/ignored.js"), "// ignored");
        var original = migration().inventory();
        assertThat(original.apps().getFirst().delivery()).isEqualTo(new LegacySourceMigration.Delivery(
                "vue_project_111/dist", "vue_project_111", null));
        assertThatThrownBy(() -> migration().apply(EPOCH, original, evidence, schema)).hasMessageContaining("验收目录");
        assertThat(schemaInstalled()).isFalse();
        var vueEvidence = Files.createDirectory(evidence.resolve("111"));
        byte[] lock = "{\"lockfileVersion\":3,\"packages\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(vueEvidence.resolve("package-lock.json"), lock);
        String lockSha = LegacySourceFiles.sha256(lock);
        var sourceMap = original.apps().getFirst().sourceFiles();
        assertThat(sourceMap.keySet()).containsExactly("index.html", "package-lock.json", "package.json");
        var inputs = new TreeMap<>(sourceMap);
        inputs.put("package-lock.json", lockSha);
        var manifest = json.createObjectNode().put("version", 1).put("appId", "999")
                .put("image", LegacySourceFiles.NODE_IMAGE).put("lockSha256", lockSha);
        manifest.set("sourceFiles", json.valueToTree(sourceMap));
        manifest.set("buildInputFiles", json.valueToTree(inputs));
        manifest.set("buildArtifactFiles", json.valueToTree(Map.of("index.html", LegacySourceFiles.sha256("dist".getBytes()))));
        json.writeValue(vueEvidence.resolve("manifest.json").toFile(), manifest);
        assertThatThrownBy(() -> migration().apply(EPOCH, original, evidence, schema)).hasMessageContaining("应用或固定镜像不匹配");
        manifest.put("appId", "111");
        json.writeValue(vueEvidence.resolve("manifest.json").toFile(), manifest);
        migration().apply(EPOCH, original, evidence, schema);
        var draft = active(111).resolve("draft");
        assertThat(draft.resolve("package-lock.json")).hasBinaryContent(lock);
        assertThat(draft.resolve("dist")).doesNotExist();
        assertThat(draft.resolve("node_modules")).doesNotExist();
        assertThat(project.resolve("package-lock.json")).hasContent("{}");
        assertThat(project.resolve("dist/index.html")).hasContent("<h1>旧预览</h1>");
    }

    @Test
    void exclusiveMigrationLockAndBatchChecksProtectBothDdlFiles() throws Exception {
        var original = migration().inventory();
        try (var other = source.getConnection(); var statement = other.prepareStatement("SELECT pg_advisory_lock(?)")) {
            statement.setLong(1, LegacySourceMigration.LOCK_KEY);
            statement.execute();
            assertThatThrownBy(() -> migration().apply(EPOCH, original, evidence, schema)).hasMessageContaining("专用锁");
        }
        verifyNoInteractions(barrier);
        assertThat(schemaInstalled()).isFalse();
        // 第一次是进入迁移，第二次在 SQL 14 之前，第三次在 SQL 15 之前。
        doNothing().doNothing().doThrow(new IllegalStateException("批次无效"))
                .when(barrier).requireSourceMigration(EPOCH);
        assertThatThrownBy(() -> migration().apply(EPOCH, original, evidence, schema)).hasMessageContaining("批次无效");
        assertThat(schemaInstalled()).isFalse();
    }

    private LegacySourceMigration migration() {
        return migration((stage, id) -> { });
    }

    private LegacySourceMigration migration(LegacySourceMigration.MigrationCheckpoint checkpoint) {
        return new LegacySourceMigration(source, paths, barrier, json,
                new SourceContentGuard(new ChatImageProperties("", 900)), checkpoint);
    }

    private void app(long id, String type, boolean deleted, String deploy) {
        db.update("INSERT INTO app(id, \"userId\", \"codeGenType\", \"isDelete\", \"deployKey\") VALUES (?, ?, ?, ?, ?)",
                id, OWNER, type, deleted ? 1 : 0, deploy);
    }

    private UUID task(long id, String status, boolean cleaned) {
        UUID task = UUID.randomUUID();
        db.update("""
                INSERT INTO generation_task(task_id, app_id, user_id, client_request_id, code_gen_type, message,
                                            status, staging_path, current_path, backup_path, cleaned_at, result_committed)
                VALUES (?, ?, ?, ?, 'html', 'test', ?, ?, ?, ?, CASE WHEN ? THEN clock_timestamp() END, ?)
                """, task, id, OWNER, task.toString(), status, "staging", "current", "backup", cleaned,
                "SUCCEEDED".equals(status));
        return task;
    }

    private void staticProject(long id) throws IOException {
        var formal = Files.createDirectory(paths.getCodeOutputRootDir().resolve("html_" + id));
        Files.writeString(formal.resolve("index.html"), "<h1>old " + id + "</h1>");
        Files.writeString(formal.resolve("style.css"), "body { color: black; }");
    }

    private Path deployment(long id, String key) throws IOException {
        db.update("UPDATE app SET \"deployKey\"=?, \"deployedTime\"=clock_timestamp() WHERE id=?", key, id);
        var formal = Files.createDirectory(paths.getCodeDeployRootDir().resolve(key));
        Files.writeString(formal.resolve("index.html"), "<script src=\"main.js\"></script>");
        Files.writeString(formal.resolve("main.js"), "console.log('old');");
        return formal;
    }

    private boolean versioned(long id) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT source_versioned FROM app WHERE id=?", Boolean.class, id));
    }

    private UUID repository(long id) {
        return db.queryForObject("SELECT repository_id FROM app_source_migration WHERE app_id=?", UUID.class, id);
    }

    private boolean schemaInstalled() {
        return Boolean.TRUE.equals(db.queryForObject("SELECT to_regclass('public.app_source_migration') IS NOT NULL", Boolean.class));
    }

    private Path active(long id) {
        return paths.getSourceRootDir().resolve("apps/" + id + "/active");
    }

    private String head(long id) throws IOException {
        return new SourceWorkspace(paths.getSourceRootDir()).withLock(Long.toString(id), SourceWorkspace.LockedWorkspace::head);
    }

    private List<Long> eachRegistrationCount(long id) {
        return List.of("app_source_workspace", "generation_source_revision", "app_source_backup_queue", "app_source_legacy_delivery")
                .stream().map(table -> db.queryForObject("SELECT count(*) FROM " + table + " WHERE app_id=?", Long.class, id)).toList();
    }
}
