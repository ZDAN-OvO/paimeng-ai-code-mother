package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
class SourceGenerationJournal {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    SourceGenerationJournal(DataSource source, ObjectMapper json) {
        this.jdbc = new JdbcTemplate(source);
        this.json = json;
    }

    <T> List<T> query(String sql, RowMapper<T> row, Object... parameters) {
        return jdbc.query(sql, row, parameters);
    }

    int update(String sql, Object... parameters) {
        return jdbc.update(sql, parameters);
    }

    boolean any(String sql, Object... parameters) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, parameters));
    }

    Operation find(UUID task, String kind, UUID id) {
        return operations("WHERE task_id = ? AND kind = ? AND operation_id = ?", task, kind, id)
                .stream().findFirst().orElse(null);
    }

    List<Operation> pending(UUID task) {
        return operations("WHERE task_id = ? AND result IS NULL ORDER BY kind, operation_id", task);
    }

    private List<Operation> operations(String where, Object... args) {
        return jdbc.query("""
                SELECT kind, operation_id, fingerprint, intent, result, payload FROM generation_source_operation
                """ + where, (row, index) -> new Operation(row.getString(1), row.getObject(2, UUID.class),
                row.getString(3), parse(row.getString(4)), parse(row.getString(5)), row.getBytes(6)), args);
    }

    Operation begin(UUID task, String kind, UUID id, String fingerprint, JsonNode intent, byte[] payload) {
        jdbc.update("""
                INSERT INTO generation_source_operation(task_id,kind,operation_id,fingerprint,intent,payload)
                VALUES (?,?,?,?,CAST(? AS jsonb),?)
                """, task, kind, id, fingerprint, encode(intent), payload);
        return new Operation(kind, id, fingerprint, intent, null, payload);
    }

    void block(UUID task, UUID id, JsonNode intent) {
        jdbc.update("""
                INSERT INTO generation_source_operation(task_id,kind,operation_id,fingerprint,intent)
                VALUES (?,'guard',?,'guard',CAST(? AS jsonb))
                ON CONFLICT (task_id,kind,operation_id) DO UPDATE SET intent=EXCLUDED.intent,result=NULL
                """, task, id, encode(intent));
    }

    void finish(UUID task, Operation operation, JsonNode result) {
        if (jdbc.update("""
                UPDATE generation_source_operation SET result=CAST(? AS jsonb),payload=NULL
                WHERE task_id=? AND kind=? AND operation_id=? AND result IS NULL
                """, encode(result), task, operation.kind(), operation.id()) != 1) {
            throw new IllegalStateException("源码操作日志不一致");
        }
    }

    Long revision(SourceWorkspaceState source, String commit) {
        return jdbc.query("""
                SELECT revision FROM generation_source_revision WHERE app_id=? AND repository_id=? AND commit_id=?
                """, (row, index) -> row.getLong(1), source.appId(), source.repositoryId(), commit)
                .stream().findFirst().orElse(null);
    }

    List<Revision> page(SourceWorkspaceState source, String before, int limit) {
        Long upper = before == null ? Long.MAX_VALUE : revision(source, before);
        if (upper == null) {
            throw VersionedSources.error(404, "SOURCE_COMMIT_NOT_FOUND");
        }
        return jdbc.query("""
                SELECT revision,commit_id,task_id,kind FROM generation_source_revision
                WHERE app_id=? AND repository_id=? AND revision<?
                ORDER BY revision DESC LIMIT ?
                """, (row, index) -> new Revision(row.getLong(1), row.getString(2), row.getObject(3, UUID.class),
                        row.getString(4)),
                source.appId(), source.repositoryId(), upper, limit);
    }

    long nextRevision(SourceWorkspaceState source) {
        return jdbc.queryForObject("""
                SELECT GREATEST(
                    COALESCE((SELECT MAX(revision) FROM generation_source_revision WHERE app_id=? AND repository_id=?),0),
                    COALESCE((SELECT MAX(revision) FROM app_source_backup_queue WHERE app_id=? AND repository_id=?),0)
                )+1
                """, Long.class, source.appId(), source.repositoryId(), source.appId(), source.repositoryId());
    }

    void recordRevision(SourceWorkspaceState source, UUID task, long revision, String commit) {
        jdbc.update("""
                INSERT INTO generation_source_revision(app_id,repository_id,revision,commit_id,task_id)
                VALUES (?,?,?,?,?) ON CONFLICT (app_id,repository_id,commit_id) DO NOTHING
                """, source.appId(), source.repositoryId(), revision, commit, task);
        if (!Long.valueOf(revision).equals(revision(source, commit))) {
            throw new IllegalStateException("源码修订号不一致");
        }
    }

    boolean changed(UUID task) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM generation_source_operation
                WHERE task_id=? AND COALESCE(result->>'changed','false')='true')
                """, Boolean.class, task));
    }

    JsonNode parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return json.readTree(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("源码操作日志无效");
        }
    }

    String encode(JsonNode value) {
        return value == null ? null : value.toString();
    }

    record Operation(String kind, UUID id, String fingerprint, JsonNode intent, JsonNode result, byte[] payload) {
    }

    record Revision(long revision, String commitId, UUID taskId, String kind) {
    }
}
