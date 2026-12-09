package com.zdan.paimengaicodemother.task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "PG_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
class WorkspaceMigrationTest {
    @Test
    void preservesCompletedLegacyTasksWithAllWorkspacePathsMissing() throws Exception {
        String schema = "workspace_migration_" + UUID.randomUUID().toString().replace("-", "");
        UUID id = UUID.randomUUID();
        try (var connection = DriverManager.getConnection(System.getenv("PG_TEST_JDBC_URL"),
                System.getenv("PG_TEST_USERNAME"), System.getenv("PG_TEST_PASSWORD"))) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.execute("CREATE SCHEMA " + schema);
            try {
                connection.setSchema(schema);
                jdbc.execute("CREATE TABLE generation_task (LIKE public.generation_task INCLUDING ALL)");
                jdbc.execute("""
                        ALTER TABLE generation_task DROP CONSTRAINT generation_task_workspace_mode_check,
                            ALTER COLUMN staging_path DROP NOT NULL,
                            ALTER COLUMN current_path DROP NOT NULL,
                            ALTER COLUMN backup_path DROP NOT NULL,
                            ADD COLUMN IF NOT EXISTS source_repository_id UUID,
                            ADD COLUMN IF NOT EXISTS source_generation BIGINT
                        """);
                jdbc.execute("""
                        ALTER TABLE generation_task ADD CONSTRAINT generation_task_source_location CHECK (
                            (source_repository_id IS NULL AND source_generation IS NULL
                                AND staging_path IS NOT NULL AND current_path IS NOT NULL AND backup_path IS NOT NULL)
                            OR (source_repository_id IS NOT NULL AND source_generation IS NOT NULL
                                AND source_generation > 0
                                AND staging_path IS NULL AND current_path IS NULL AND backup_path IS NULL)
                        )
                        """);
                jdbc.update("""
                        INSERT INTO generation_task(task_id, app_id, user_id, client_request_id, code_gen_type,
                            message, status, result_committed, commit_payload, finished_at, cleaned_at,
                            source_repository_id, source_generation)
                        VALUES (?, 1, 1, 'old-completed', 'html', '旧版本已完成任务', 'SUCCEEDED', TRUE,
                            '{}'::jsonb, clock_timestamp(), clock_timestamp(), ?, 1)
                        """, id, id);
                String migration = Files.readString(Path.of("../sql/pg/11_java_agent_local_git.sql"));
                jdbc.execute(migration);
                jdbc.execute(migration);

                var store = new GenerationTaskStore(new SingleConnectionDataSource(connection, true));
                var task = store.byId(id);
                assertThat(task.status()).isEqualTo(GenerationTask.Status.SUCCEEDED);
                assertThat(task.direct()).isFalse();
                assertThat(task.paths().staging()).isNull();
                assertThat(task.paths().current()).isNull();
                assertThat(task.paths().backup()).isNull();
                assertThat(task.resultCommitted()).isTrue();
                assertThat(jdbc.queryForObject(
                        "SELECT source_repository_id FROM generation_task WHERE task_id = ?", UUID.class, id))
                        .isEqualTo(id);
                UUID newId = UUID.randomUUID();
                var direct = GenerationTask.direct(newId, 2, 1, "init:2", "multi_file", "首轮生成",
                        new WorkspaceStagingManager.Paths(null, Path.of("/workspace/code_output/multi_file_2"), null));
                store.admission(2, session -> {
                    session.create(direct, List.of(), () -> { });
                    return null;
                });
                assertThat(store.byId(newId).direct()).isTrue();
                assertThat(store.byId(newId).paths()).isEqualTo(direct.paths());
                assertThat(store.pending()).noneMatch(recovery -> recovery.id().equals(id));
                assertThat(jdbc.queryForObject("SELECT event_id FROM generation_terminal_event WHERE task_id = ?",
                        UUID.class, id)).isEqualTo(id);
                assertThatThrownBy(() -> jdbc.update(
                        "UPDATE generation_task SET result_committed = FALSE WHERE task_id = ?", id))
                        .hasMessageContaining("generation_task_workspace_mode_check");
                assertThatThrownBy(() -> jdbc.update(
                        "UPDATE generation_task SET workspace_mode = 'direct' WHERE task_id = ?", id))
                        .hasMessageContaining("generation_task_workspace_mode_check");
            } finally {
                jdbc.execute("ROLLBACK");
                connection.setSchema("public");
                jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
