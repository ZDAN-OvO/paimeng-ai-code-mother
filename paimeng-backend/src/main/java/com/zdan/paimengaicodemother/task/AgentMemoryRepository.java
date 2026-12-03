package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.agent.AgentMemory.Change;
import com.zdan.paimengaicodemother.agent.AgentMemory.Document;
import com.zdan.paimengaicodemother.agent.AgentMemory.Snapshot;
import java.math.BigInteger;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;

final class AgentMemoryRepository {
    private static final String OWNED_APP = """
            FROM public.app a JOIN public."user" u ON u.id = a."userId"
            WHERE a.id = ? AND u.id = ? AND a."isDelete" = 0 AND u."isDelete" = 0
            """;

    private final JdbcTemplate jdbc;

    AgentMemoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Snapshot read(GenerationTask task) {
        var documents = jdbc.query("""
                SELECT a."agAppMemory", a."agAppMemoryVersion",
                       u."agUserPreference", u."agUserPreferenceVersion",
                       u."agUserPortrait", u."agUserPortraitVersion"
                """ + OWNED_APP, (row, number) -> new Snapshot(task.memoryMode(),
                new Document(row.getString(1), BigInteger.valueOf(row.getLong(2))),
                new Document(row.getString(3), BigInteger.valueOf(row.getLong(4))),
                new Document(row.getString(5), BigInteger.valueOf(row.getLong(6)))), task.appId(), task.userId());
        return documents.isEmpty() ? null : documents.getFirst();
    }

    boolean lockOwner(GenerationTask task) {
        return !jdbc.queryForList("SELECT a.id " + OWNED_APP + "FOR UPDATE OF a, u",
                Long.class, task.appId(), task.userId()).isEmpty();
    }

    boolean update(GenerationTask task, Change change) {
        String table;
        String column;
        long id;
        switch (change.region()) {
            case APP -> {
                table = "public.app";
                column = "agAppMemory";
                id = task.appId();
            }
            case USER_PREFERENCE -> {
                table = "public.\"user\"";
                column = "agUserPreference";
                id = task.userId();
            }
            case USER_PORTRAIT -> {
                table = "public.\"user\"";
                column = "agUserPortrait";
                id = task.userId();
            }
            default -> throw new IllegalArgumentException("未知的记忆区域");
        }
        return jdbc.update("""
                UPDATE %s SET "%s" = ?, "%sVersion" = "%sVersion" + 1
                WHERE id = ? AND "isDelete" = 0 AND "%sVersion" = ? AND "%sVersion" < 9223372036854775807
                """.formatted(table, column, column, column, column, column), change.text(), id, change.version().longValueExact()) == 1;
    }

    enum Outcome {
        SAVED, CONFLICT, DISCARDED;

        String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
