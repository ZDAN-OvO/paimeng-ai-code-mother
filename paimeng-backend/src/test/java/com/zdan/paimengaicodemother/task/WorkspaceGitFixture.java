package com.zdan.paimengaicodemother.task;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

final class WorkspaceGitFixture {
    private WorkspaceGitFixture() { }

    static String commit(Path root, String message) throws IOException {
        if (!Files.isDirectory(root.resolve(".git"))) {
            run(root, "init", "--initial-branch=main", "--template=");
        }
        run(root, "add", "--all");
        run(root, "commit", "-m", message);
        return run(root, "rev-parse", "HEAD^{tree}");
    }

    static String run(Path root, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=Fixture",
                "-c", "user.email=fixture@example.invalid", "-c", "core.autocrlf=false"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true).start();
        String result = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            assertThat(process.waitFor()).withFailMessage(result).isZero();
            return result.strip();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException(error);
        }
    }

    static void receipt(JdbcTemplate jdbc, long appId, long userId, String type, Path root, String digest)
            throws IOException {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO generation_task(task_id, app_id, user_id, client_request_id, code_gen_type,
                    message, status, current_path, workspace_mode, validation_build_id, validation_tree_oid,
                    validation_artifact_digest, validation_checked_at, result_committed, finished_at, cleaned_at)
                VALUES (?, ?, ?, ?, ?, 'fixture', 'SUCCEEDED', ?, 'direct', 'fixture', ?, ?, clock_timestamp(),
                    true, clock_timestamp(), clock_timestamp())
                """, id, appId, userId, id.toString(), type, root.toString(), run(root, "rev-parse", "HEAD^{tree}"), digest);
    }
}
