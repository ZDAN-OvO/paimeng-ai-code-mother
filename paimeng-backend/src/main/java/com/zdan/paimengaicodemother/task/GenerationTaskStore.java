package com.zdan.paimengaicodemother.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.mybatisflex.core.handler.JacksonTypeHandler;
import com.zdan.paimengaicodemother.agent.AgentMemory.Change;
import com.zdan.paimengaicodemother.agent.AgentMemory.Mode;
import com.zdan.paimengaicodemother.agent.AgentMemory.Region;
import com.zdan.paimengaicodemother.agent.AgentMemory.Snapshot;
import com.zdan.paimengaicodemother.agent.AgentMemory.Stage;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.mapper.UserImageAttachmentMapper;
import com.zdan.paimengaicodemother.model.entity.App;
import com.zdan.paimengaicodemother.model.entity.UserImageAttachment;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import com.zdan.paimengaicodemother.task.AgentMemoryRepository.Outcome;
import com.zdan.paimengaicodemother.utils.LongListJsonbTypeHandler;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Repository;

@Repository
public class GenerationTaskStore {
    private static final String ADMISSION = "admission:";
    private static final String DELIVERY = "delivery:";
    private static final String ACTIVE = "status IN ('RUNNING', 'COMMITTING')";
    private static final RowMapper<GenerationTask> TASK = (row, number) -> mapTask(row);
    private static final TypeReference<List<ChatImageVO>> IMAGES = new TypeReference<>() { };
    private static final TypeReference<List<ImageAssetReservation>> ASSETS = new TypeReference<>() { };

    private static final TypeReference<List<Stage>> MEMORY_STAGES = new TypeReference<>() { };
    private static final TypeReference<List<Change>> MEMORY_CHANGES = new TypeReference<>() { };

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final JdbcTemplate cancelPoll;

    public GenerationTaskStore(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.cancelPoll = new JdbcTemplate(dataSource);
        cancelPoll.setQueryTimeout(3);
    }

    <T> T admission(long appId, Function<Session, T> work) {
        return locked(ADMISSION + appId, true, work);
    }

    <T> T withDelivery(long appId, Function<Session, T> work) {
        return locked(DELIVERY + appId, false, work);
    }

    <T> T lockDelivery(long appId, Function<Session, T> work) {
        return locked(DELIVERY + appId, true, work);
    }

    <T> T admissionAndDelivery(long appId, boolean waitForDelivery, Function<Session, T> work) {
        return admission(appId, session -> session.withAdvisoryLock(DELIVERY + appId, waitForDelivery, false, work));
    }

    void ownDelivery(long appId, Consumer<Session> work) {
        lockDelivery(appId, session -> {
            work.accept(session);
            return null;
        });
    }

    <T> T withTaskWorkspace(UUID taskId, boolean wait, Function<Session, T> work) {
        return locked("task-workspace:" + taskId, wait, work);
    }

    void withTerminalDispatch(UUID taskId, Consumer<Session> work) {
        locked("task-terminal:" + taskId, false, session -> {
            work.accept(session);
            return null;
        });
    }

    boolean cancelRequested(UUID taskId) {
        return Boolean.TRUE.equals(cancelPoll.queryForObject("""
                SELECT cancel_requested_at IS NOT NULL FROM generation_task WHERE task_id = ?
                """, Boolean.class, taskId));
    }

    public <T> T snapshotDeliveredWorkspace(long appId, Supplier<T> read) {
        var result = locked(DELIVERY + appId, false, true, session -> {
            if (isCommitting(session.active(appId))) {
                throw new WorkspaceDeliveryInProgressException();
            }
            return java.util.Optional.ofNullable(read.get());
        });
        if (result == null) {
            throw new WorkspaceDeliveryInProgressException();
        }
        return result.orElse(null);
    }

    void awaitSuccessfulDelivery(GenerationTask task) {
        if (task.status() == GenerationTask.Status.SUCCEEDED) {
            afterDelivery(task.appId(), session -> null);
        }
    }

    private <T> T afterDelivery(long appId, Function<Session, T> read) {
        // 成功记录先提交到数据库，预览要等交付锁释放才可读取。
        return locked(DELIVERY + appId, true, true, read);
    }

    private static boolean isCommitting(GenerationTask task) {
        return task != null && task.status() == GenerationTask.Status.COMMITTING;
    }

    private <T> T locked(String name, boolean wait, Function<Session, T> work) {
        return locked(name, wait, false, work);
    }

    private <T> T locked(String name, boolean wait, boolean shared, Function<Session, T> work) {
        // 会话锁跨越多次自动提交，目录交换之前写入的阶段必须立即持久化。
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            var session = new Session(new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
            try {
                return session.withAdvisoryLock(name, wait, shared, work);
            } catch (AdvisoryUnlockFailure error) {
                connection.abort(Runnable::run);
                throw error;
            }
        } catch (SQLException error) {
            throw new IllegalStateException("任务数据库会话失败", error);
        }
    }

    private static class AdvisoryUnlockFailure extends IllegalStateException {
        AdvisoryUnlockFailure(RuntimeException cause) {
            super("任务数据库锁已丢失", cause);
        }
    }

    App app(long appId) {
        return new Session(jdbc).app(appId);
    }

    GenerationTask byId(UUID taskId) {
        return first(jdbc.query("SELECT * FROM generation_task WHERE task_id = ?", TASK, taskId));
    }

    GenerationTask activeOrRecent(long appId) {
        var task = new Session(jdbc).activeOrRecent(appId);
        if (task != null && task.status() == GenerationTask.Status.SUCCEEDED) {
            return afterDelivery(appId, session -> session.activeOrRecent(appId));
        }
        return task;
    }

    List<RecoveryTask> pending() {
        return jdbc.query("""
                SELECT task_id, app_id FROM generation_task
                WHERE cleaned_at IS NULL OR writer_pending ORDER BY created_at
                """, (row, number) -> new RecoveryTask(row.getObject("task_id", UUID.class), row.getLong("app_id")));
    }

    List<Long> pendingHistoryDeletions() {
        return jdbc.queryForList("SELECT app_id FROM generation_history_deletion", Long.class);
    }

    List<Long> pendingPublications() {
        return jdbc.queryForList("""
                SELECT app_id FROM workspace_publication WHERE finished_at IS NULL ORDER BY created_at
                """, Long.class);
    }

    static final class Session {
        private final JdbcTemplate jdbc;
        private final AgentMemoryRepository memory;

        Session(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
            this.memory = new AgentMemoryRepository(jdbc);
        }

        private <T> T withAdvisoryLock(String name, boolean wait, boolean shared, Function<Session, T> work) {
            String suffix = shared ? "_shared" : "";
            if (wait) {
                jdbc.query("SELECT pg_advisory_lock" + suffix + "(hashtextextended(?, 0))", row -> { }, name);
            } else if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT pg_try_advisory_lock" + suffix + "(hashtextextended(?, 0))", Boolean.class, name))) {
                return null;
            }
            try {
                return work.apply(this);
            } finally {
                try {
                    Boolean released = jdbc.queryForObject(
                            "SELECT pg_advisory_unlock" + suffix + "(hashtextextended(?, 0))", Boolean.class, name);
                    if (!Boolean.TRUE.equals(released)) {
                        throw new IllegalStateException("会话锁未持有");
                    }
                } catch (RuntimeException error) {
                    throw new AdvisoryUnlockFailure(error);
                }
            }
        }

        App app(long appId) {
            return first(jdbc.query("""
                    SELECT id, "userId", "codeGenType", "initPrompt", init_image_ids, "deployKey"
                    FROM app WHERE id = ? AND "isDelete" = 0
                    """, (row, number) -> {
                var app = new App();
                app.setId(row.getLong("id"));
                app.setUserId(row.getLong("userId"));
                app.setCodeGenType(row.getString("codeGenType"));
                app.setInitPrompt(row.getString("initPrompt"));
                app.setInitImageIds(LongListJsonbTypeHandler.read(row.getString("init_image_ids")));
                app.setDeployKey(row.getString("deployKey"));
                return app;
            }, appId));
        }

        GenerationTask byId(UUID taskId) {
            return first(jdbc.query("SELECT * FROM generation_task WHERE task_id = ?", TASK, taskId));
        }

        boolean writerPending(long appId) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM generation_task WHERE app_id = ? AND writer_pending)
                    """, Boolean.class, appId));
        }

        boolean publicationPending(long appId) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM workspace_publication WHERE app_id = ? AND finished_at IS NULL)
                    """, Boolean.class, appId));
        }

        Publication pendingPublication(long appId) {
            return first(jdbc.query("""
                    SELECT publication_id, app_id, deploy_key, prepare_path, previous_path, artifact_digest, phase
                    FROM workspace_publication WHERE app_id = ? AND finished_at IS NULL
                    """, (row, number) -> new Publication(row.getObject("publication_id", UUID.class),
                    row.getLong("app_id"), row.getString("deploy_key"), Path.of(row.getString("prepare_path")),
                    nullablePath(row.getString("previous_path")), row.getString("artifact_digest"),
                    row.getString("phase")), appId));
        }

        boolean registerPublication(Publication publication) {
            String key = publication.key().toLowerCase(java.util.Locale.ROOT);
            return withAdvisoryLock("publication-key:" + key, true, false, ignored -> jdbc.update("""
                    INSERT INTO workspace_publication
                        (publication_id, app_id, deploy_key, prepare_path, previous_path, artifact_digest, phase)
                    SELECT ?, ?, ?, ?, ?, ?, ?
                    WHERE NOT EXISTS (SELECT 1 FROM app WHERE id <> ? AND LOWER(RTRIM("deployKey")) = LOWER(?))
                    ON CONFLICT DO NOTHING
                    """, publication.id(), publication.appId(), publication.key(), publication.prepared().toString(),
                    stringify(publication.previous()), publication.digest(), publication.phase(),
                    publication.appId(), publication.key()) == 1);
        }

        void publicationPhase(UUID id, String phase) {
            if (jdbc.update("""
                    UPDATE workspace_publication SET phase = ? WHERE publication_id = ? AND finished_at IS NULL
                    """, phase, id) != 1) {
                throw new IllegalStateException("待恢复发布记录已丢失");
            }
        }

        void completePublication(Publication publication, boolean success) {
            withinTransaction(() -> {
                if (success && jdbc.update("""
                        UPDATE app SET "deployKey" = ?, "deployedTime" = LOCALTIMESTAMP
                        WHERE id = ? AND "isDelete" = 0
                          AND (NULLIF(BTRIM("deployKey"), '') IS NULL OR "deployKey" = ?)
                        """, publication.key(), publication.appId(), publication.key()) != 1) {
                    throw new IllegalStateException("无法登记应用发布结果");
                }
                if (jdbc.update("""
                        UPDATE workspace_publication SET phase = ?, finished_at = clock_timestamp()
                        WHERE publication_id = ? AND finished_at IS NULL
                        """, success ? "COMPLETED" : "ROLLED_BACK", publication.id()) != 1) {
                    throw new IllegalStateException("待恢复发布记录已丢失");
                }
            });
        }

        boolean startValidation(UUID taskId, String token, String buildId) {
            return jdbc.update("""
                    WITH attempt AS (
                        INSERT INTO workspace_validation_attempt(task_id, build_id)
                        SELECT task_id, ? FROM generation_task WHERE task_id = ? AND writer_pending
                            AND writer_token_hash = ?
                        ON CONFLICT DO NOTHING RETURNING task_id, build_id
                    )
                    UPDATE generation_task AS task SET validation_build_id = attempt.build_id, validation_tree_oid = NULL,
                        validation_artifact_digest = NULL, validation_checked_at = clock_timestamp()
                    FROM attempt WHERE task.task_id = attempt.task_id
                    """, buildId, taskId, hashToken(token)) == 1;
        }

        boolean completeValidation(UUID taskId, String token, String buildId, String treeOid, String artifactDigest) {
            return jdbc.update("""
                    UPDATE generation_task SET validation_tree_oid = ?, validation_artifact_digest = ?
                    WHERE task_id = ? AND writer_pending AND writer_token_hash = ?
                      AND validation_build_id = ? AND validation_tree_oid IS NULL
                    """, treeOid, artifactDigest, taskId, hashToken(token), buildId) == 1;
        }

        GenerationTask latestValidation(long appId) {
            return first(jdbc.query("""
                    SELECT * FROM generation_task WHERE app_id = ? AND validation_checked_at IS NOT NULL
                    ORDER BY validation_checked_at DESC, created_at DESC LIMIT 1
                    """, TASK, appId));
        }

        List<UnpublishedImage> unpublishedImages() {
            return jdbc.query("""
                    SELECT id, app_id, user_id, public_url FROM user_image_attachment
                    WHERE public_url IS NOT NULL AND published_at IS NULL
                    """, (row, number) -> new UnpublishedImage(row.getLong("id"), row.getLong("app_id"),
                    row.getLong("user_id"), row.getString("public_url")));
        }

        void startDirectWriter(UUID id, String executionToken) {
            if (jdbc.update("""
                    UPDATE generation_task SET started_at = clock_timestamp(), writer_pending = TRUE,
                        writer_token_hash = ?
                    WHERE task_id = ? AND workspace_mode = 'direct' AND status = 'RUNNING'
                      AND started_at IS NULL AND cancel_requested_at IS NULL
                    """, hashToken(executionToken), id) != 1) {
                throw new IllegalStateException("无法登记工作区写入方");
            }
        }

        boolean currentDirectWriter(UUID id, String executionToken) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM generation_task WHERE task_id = ? AND writer_pending
                        AND writer_token_hash = ?)
                    """, Boolean.class, id, hashToken(executionToken)));
        }

        void releaseDirectWriter(UUID id) {
            jdbc.update("""
                    UPDATE generation_task SET writer_pending = FALSE, writer_token_hash = NULL
                    WHERE task_id = ? AND workspace_mode = 'direct' AND status IN ('FAILED', 'SUCCEEDED', 'CANCELLED')
                    """, id);
        }

        void cleanDirect(UUID id) {
            jdbc.update("""
                    UPDATE generation_task AS task SET cleaned_at = clock_timestamp()
                    WHERE task_id = ? AND workspace_mode = 'direct' AND NOT writer_pending AND result_committed
                      AND cleaned_at IS NULL AND EXISTS (
                          SELECT 1 FROM generation_terminal_event AS event
                          WHERE event.task_id = task.task_id AND event.delivered_at IS NOT NULL
                      )
                    """, id);
        }

        boolean terminalDelivered(UUID taskId) {
            return Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM generation_terminal_event WHERE task_id = ? AND delivered_at IS NOT NULL)
                    """, Boolean.class, taskId));
        }

        void terminalDeliveredNow(UUID taskId) {
            jdbc.update("""
                    UPDATE generation_terminal_event SET delivered_at = clock_timestamp()
                    WHERE task_id = ? AND delivered_at IS NULL
                    """, taskId);
        }

        void finishDirectWriter(GenerationTask task) {
            withAdvisoryLock(ADMISSION + task.appId(), true, false, session -> {
                releaseDirectWriter(task.id());
                cleanDirect(task.id());
                return null;
            });
        }

        GenerationTask byRequest(long appId, String clientRequestId) {
            return first(jdbc.query("SELECT * FROM generation_task WHERE app_id = ? AND client_request_id = ?",
                    TASK, appId, clientRequestId));
        }

        GenerationTask active(long appId) {
            return first(jdbc.query("SELECT * FROM generation_task WHERE app_id = ? AND " + ACTIVE, TASK, appId));
        }

        GenerationTask activeOrRecent(long appId) {
            return first(jdbc.query("""
                    SELECT * FROM generation_task
                    WHERE app_id = ? AND (%s OR finished_at >= clock_timestamp() - interval '30 minutes')
                    ORDER BY (%s) DESC, finished_at DESC LIMIT 1
                    """.formatted(ACTIVE, ACTIVE), TASK, appId));
        }

        boolean hasTask(long appId) {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM generation_task WHERE app_id = ?)", Boolean.class, appId));
        }

        void checkBindableImages(List<Long> imageIds, long userId, long appId) {
            UserImageAttachmentMapper.checkBindable(jdbc, imageIds, userId, appId);
        }

        void create(GenerationTask task, List<Long> imageIds, Runnable acquireQuota) {
            create(task, imageIds, acquireQuota, Mode.LEGACY);
        }

        void create(GenerationTask task, List<Long> imageIds, Runnable acquireQuota, Mode mode) {
            withinTransaction(() -> {
                var attachments = UserImageAttachmentMapper.bind(jdbc, imageIds, task.userId(), task.appId())
                        .stream().map(ChatImageVO::of).toList();
                insertTask(task, attachments, mode);
                acquireQuota.run();
            });
        }

        private void withinTransaction(Runnable work) {
            jdbc.execute((ConnectionCallback<Void>) connection -> {
                connection.setAutoCommit(false);
                try {
                    work.run();
                    connection.commit();
                } catch (SQLException | RuntimeException | Error error) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackError) {
                        error.addSuppressed(rollbackError);
                        connection.abort(Runnable::run);
                        throw error;
                    }
                    connection.setAutoCommit(true);
                    throw error;
                }
                connection.setAutoCommit(true);
                return null;
            });
        }

        private void insertTask(GenerationTask task, List<ChatImageVO> attachments, Mode mode) {
            jdbc.update("""
                    INSERT INTO generation_task (task_id, app_id, user_id, client_request_id, code_gen_type,
                        message, status, staging_path, current_path, backup_path, image_attachments, memory_mode,
                        workspace_mode)
                    VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', ?, ?, ?, CAST(? AS jsonb), ?, ?)
                    """, task.id(), task.appId(), task.userId(), task.clientRequestId(), task.codeGenType(),
                    task.message(), stringify(task.paths().staging()), task.paths().current().toString(),
                    stringify(task.paths().backup()), attachments.isEmpty() ? null : encode(attachments),
                    mode.wireValue(), task.workspaceMode());
        }

        boolean requestCancel(UUID id) {
            return jdbc.update("""
                    UPDATE generation_task SET cancel_requested_at = clock_timestamp() AT TIME ZONE 'UTC'
                    WHERE task_id = ? AND status = 'RUNNING' AND cancel_requested_at IS NULL
                    """, id) == 1;
        }

        Snapshot readMemory(GenerationTask task) {
            return memory.read(task);
        }

        int appendMemoryStage(UUID id, Stage stage) {
            return jdbc.queryForObject("""
                    UPDATE generation_task
                    SET memory_stages = memory_stages || CAST(? AS jsonb)
                    WHERE task_id = ? AND status = 'RUNNING' AND cancel_requested_at IS NULL
                      AND memory_mode = 'enabled'
                    RETURNING jsonb_array_length(memory_stages)
                    """, Integer.class, encode(List.of(stage)), id);
        }

        Map<Region, Outcome> discardedMemory(GenerationTask task) {
            var outcomes = new EnumMap<Region, Outcome>(Region.class);
            task.memoryStages().forEach(stage -> outcomes.put(stage.region(), Outcome.DISCARDED));
            return outcomes;
        }

        void prepareCancel(UUID id, String payload, Map<Region, Outcome> outcomes) {
            if (jdbc.update("""
                    UPDATE generation_task SET commit_payload = CAST(? AS jsonb), memory_changes = NULL,
                        memory_outcomes = CAST(? AS jsonb)
                    WHERE task_id = ? AND status = 'RUNNING' AND cancel_requested_at IS NOT NULL
                      AND commit_payload IS NULL
                    """, payload, encodeOutcomes(outcomes), id) != 1) {
                throw new IllegalStateException("无法持久化取消结果");
            }
        }

        void updateRecoveredPayload(UUID id, String payload) {
            if (jdbc.update("""
                    UPDATE generation_task SET commit_payload = CAST(? AS jsonb)
                    WHERE task_id = ? AND commit_payload IS NOT NULL AND NOT result_committed
                      AND (status = 'COMMITTING' OR (status = 'RUNNING' AND cancel_requested_at IS NOT NULL))
                    """, payload, id) != 1) {
                throw new IllegalStateException("无法保存恢复后的结果载荷");
            }
        }

        void finishCancel(UUID id) {
            if (jdbc.update("""
                    WITH finished AS (
                        UPDATE generation_task SET status = 'CANCELLED', finished_at = clock_timestamp(),
                            result_committed = TRUE,
                            commit_payload = CASE WHEN workspace_mode = 'direct'
                                THEN commit_payload || jsonb_build_object('eventId', task_id::text)
                                ELSE commit_payload END
                        WHERE task_id = ? AND status = 'RUNNING' AND cancel_requested_at IS NOT NULL
                          AND commit_payload IS NOT NULL
                        RETURNING task_id
                    )
                    INSERT INTO generation_terminal_event(task_id, event_id)
                    SELECT task_id, task_id FROM finished
                    """, id) != 1) {
                throw new IllegalStateException("无法写入取消终态");
            }
        }

        UserImageAttachment boundImage(GenerationTask task, long imageId) {
            return UserImageAttachmentMapper.bound(jdbc, imageId, task.userId(), task.appId());
        }

        void reserveImage(GenerationTask task, ImageAssetReservation reservation) {
            UserImageAttachmentMapper.reserve(jdbc, reservation.imageId(), reservation.objectKey(),
                    reservation.publicUrl());
            jdbc.update("""
                    UPDATE generation_task
                    SET image_asset_reservations = COALESCE(image_asset_reservations, '[]'::jsonb) || CAST(? AS jsonb)
                    WHERE task_id = ?
                    """, encode(List.of(reservation)), task.id());
        }

        void imagePublished(long imageId) {
            UserImageAttachmentMapper.published(jdbc, imageId);
        }

        void start(UUID id) {
            jdbc.update("UPDATE generation_task SET started_at = clock_timestamp() WHERE task_id = ?", id);
        }

        Instant startedAt(UUID id) {
            return jdbc.queryForObject("SELECT started_at FROM generation_task WHERE task_id = ?",
                    (row, number) -> row.getObject(1, OffsetDateTime.class).toInstant(), id);
        }

        void prepareCommit(UUID id, String payload, String code, String message, Boolean hadCurrent,
                           List<ImageAssetReservation> manifest, boolean chatOnly, List<Change> changes) {
            jdbc.update("""
                    UPDATE generation_task SET status = 'COMMITTING', workspace_phase = 'STAGED',
                        commit_payload = CAST(? AS jsonb), failure_code = ?, failure_message = ?, had_current = ?,
                        asset_publish_manifest = CAST(? AS jsonb), chat_only = ?, memory_changes = CAST(? AS jsonb)
                    WHERE task_id = ?
                    """, payload, code, message, hadCurrent, encode(manifest), chatOnly,
                    changes.isEmpty() ? null : encode(changes), id);
        }

        void settleMemory(GenerationTask task, boolean success, Function<Map<Region, Outcome>, String> finalizePayload) {
            withinTransaction(() -> {
                var outcomes = discardedMemory(task);
                if (success && task.memoryMode() == Mode.ENABLED) {
                    List<Change> changes = jdbc.queryForObject("""
                            SELECT memory_changes FROM generation_task WHERE task_id = ?
                            """, (row, number) -> decode(row.getString(1), MEMORY_CHANGES), task.id());
                    if (!changes.isEmpty() && memory.lockOwner(task)) {
                        for (Change change : changes) {
                            outcomes.put(change.region(), memory.update(task, change) ? Outcome.SAVED : Outcome.CONFLICT);
                        }
                    }
                }
                if (jdbc.update("""
                        UPDATE generation_task SET commit_payload = CAST(? AS jsonb), memory_changes = NULL,
                            memory_outcomes = CAST(? AS jsonb)
                        WHERE task_id = ? AND status = 'COMMITTING' AND memory_outcomes IS NULL
                        """, finalizePayload.apply(outcomes), encodeOutcomes(outcomes), task.id()) != 1) {
                    throw new IllegalStateException("无法持久化记忆结算结果");
                }
            });
        }

        void phase(UUID id, GenerationTask.Phase phase) {
            jdbc.update("UPDATE generation_task SET workspace_phase = ? WHERE task_id = ?", phase.name(), id);
        }

        void restore(UUID id, String payload, String code, String message) {
            jdbc.update("""
                    UPDATE generation_task SET workspace_phase = 'RESTORING', commit_payload = CAST(? AS jsonb),
                        failure_code = ?, failure_message = ?, memory_changes = NULL WHERE task_id = ?
                    """, payload, code, message, id);
        }

        void recordCommit(UUID id) {
            jdbc.update("UPDATE generation_task SET result_committed = TRUE WHERE task_id = ?", id);
        }

        void finish(UUID id, GenerationTask.Status status) {
            if (jdbc.update("""
                    WITH finished AS (
                        UPDATE generation_task SET status = ?, finished_at = clock_timestamp(),
                            commit_payload = CASE WHEN workspace_mode = 'direct'
                                THEN commit_payload || jsonb_build_object('eventId', task_id::text)
                                ELSE commit_payload END
                        WHERE task_id = ? AND status = 'COMMITTING' AND result_committed
                        RETURNING task_id
                    )
                    INSERT INTO generation_terminal_event(task_id, event_id)
                    SELECT task_id, task_id FROM finished
                    """, status.name(), id) != 1) {
                throw new IllegalStateException("无法写入任务终态");
            }
        }

        void cleaned(UUID id) {
            jdbc.update("UPDATE generation_task SET cleaned_at = clock_timestamp() WHERE task_id = ? AND cleaned_at IS NULL", id);
        }

        boolean historyDeletionPending(long appId) {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM generation_history_deletion WHERE app_id = ?)", Boolean.class, appId));
        }

        void historyDeleted(long appId) {
            jdbc.update("DELETE FROM generation_history_deletion WHERE app_id = ?", appId);
        }

        boolean deleteApp(long appId) {
            return jdbc.update("""
                    WITH removed AS (
                        UPDATE app SET "isDelete" = 1 WHERE id = ? AND "isDelete" = 0 RETURNING id
                    )
                    INSERT INTO generation_history_deletion(app_id) SELECT id FROM removed
                    """, appId) == 1;
        }
    }

    boolean terminalDelivered(UUID taskId) {
        return new Session(jdbc).terminalDelivered(taskId);
    }

    record UnpublishedImage(long id, long appId, long userId, String url) { }

    record Publication(UUID id, long appId, String key, Path prepared, Path previous, String digest, String phase) { }

    record RecoveryTask(UUID id, long appId) {
    }

    private static <T> T first(List<T> records) {
        return records.isEmpty() ? null : records.getFirst();
    }

    private static String encodeOutcomes(Map<Region, Outcome> outcomes) {
        var wire = new LinkedHashMap<String, String>();
        outcomes.forEach((region, outcome) -> wire.put(region.wireValue(), outcome.wireValue()));
        return encode(wire);
    }

    private static String encode(Object value) {
        try {
            return JacksonTypeHandler.getObjectMapper().writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("任务元数据无法保存");
        }
    }

    private static <T> List<T> decode(String json, TypeReference<List<T>> type) throws SQLException {
        if (json == null) {
            return List.of();
        }
        try {
            return List.copyOf(JacksonTypeHandler.getObjectMapper().readValue(json, type));
        } catch (JsonProcessingException error) {
            throw new SQLException("任务元数据无效");
        }
    }

    private static GenerationTask mapTask(ResultSet row) throws SQLException {
        var phase = row.getString("workspace_phase");
        var cancelRequestedAt = row.getObject("cancel_requested_at", LocalDateTime.class);
        return new GenerationTask(row.getObject("task_id", UUID.class), row.getLong("app_id"), row.getLong("user_id"),
                row.getString("client_request_id"), row.getString("code_gen_type"), row.getString("message"),
                GenerationTask.Status.valueOf(row.getString("status")),
                phase == null ? null : GenerationTask.Phase.valueOf(phase), row.getString("commit_payload"),
                row.getString("failure_code"), row.getString("failure_message"), new WorkspaceStagingManager.Paths(
                nullablePath(row.getString("staging_path")), nullablePath(row.getString("current_path")),
                nullablePath(row.getString("backup_path"))), row.getObject("had_current", Boolean.class),
                row.getTimestamp("started_at") != null, row.getBoolean("result_committed"),
                cancelRequestedAt == null ? null : cancelRequestedAt.toInstant(ZoneOffset.UTC),
                decode(row.getString("image_attachments"), IMAGES),
                decode(row.getString("image_asset_reservations"), ASSETS),
                decode(row.getString("asset_publish_manifest"), ASSETS),
                Mode.fromWire(row.getString("memory_mode")), decode(row.getString("memory_stages"), MEMORY_STAGES),
                row.getString("memory_outcomes") != null, row.getBoolean("chat_only"),
                row.getString("workspace_mode"), row.getBoolean("writer_pending"),
                row.getString("validation_build_id"), row.getString("validation_tree_oid"),
                row.getString("validation_artifact_digest"));
    }

    private static Path nullablePath(String value) {
        return value == null ? null : Path.of(value);
    }

    private static String stringify(Path path) {
        return path == null ? null : path.toString();
    }

    private static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
