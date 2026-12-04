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
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.task.AgentMemoryRepository.Outcome;
import com.zdan.paimengaicodemother.utils.LongListJsonbTypeHandler;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    public <T> T withVersionedDelivery(long appId, Supplier<T> work) {
        return lockDelivery(appId, session -> work.get());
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

    boolean cancelRequested(UUID taskId) {
        return Boolean.TRUE.equals(cancelPoll.queryForObject("""
                SELECT cancel_requested_at IS NOT NULL FROM generation_task WHERE task_id = ?
                """, Boolean.class, taskId));
    }

    public <T> T readDeliveredWorkspace(long appId, Supplier<T> read) {
        return lockDelivery(appId, session -> {
            if (isCommitting(session.active(appId))) {
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "生成结果正在交付，请稍后部署");
            }
            return read.get();
        });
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
        String suffix = shared ? "_shared" : "";
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            var locked = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            if (wait) {
                locked.query("SELECT pg_advisory_lock" + suffix + "(hashtextextended(?, 0))", row -> { }, name);
            } else if (!Boolean.TRUE.equals(locked.queryForObject(
                    "SELECT pg_try_advisory_lock" + suffix + "(hashtextextended(?, 0))", Boolean.class, name))) {
                return null;
            }
            try {
                return work.apply(new Session(locked));
            } finally {
                try {
                    if (!Boolean.TRUE.equals(locked.queryForObject(
                            "SELECT pg_advisory_unlock" + suffix + "(hashtextextended(?, 0))", Boolean.class, name))) {
                        throw new IllegalStateException("任务数据库锁已丢失");
                    }
                } catch (RuntimeException error) {
                    connection.abort(Runnable::run);
                    throw error;
                }
            }
        } catch (SQLException error) {
            throw new IllegalStateException("任务数据库会话失败", error);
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
                SELECT task_id, app_id FROM generation_task WHERE cleaned_at IS NULL ORDER BY created_at
                """, (row, number) -> new RecoveryTask(row.getObject("task_id", UUID.class), row.getLong("app_id")));
    }

    List<Long> pendingHistoryDeletions() {
        return jdbc.queryForList("SELECT app_id FROM generation_history_deletion", Long.class);
    }

    static final class Session {
        private final JdbcTemplate jdbc;
        private final AgentMemoryRepository memory;

        Session(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
            this.memory = new AgentMemoryRepository(jdbc);
        }

        App app(long appId) {
            return first(jdbc.query("""
                    SELECT id, "userId", "codeGenType", "initPrompt", init_image_ids
                    FROM app WHERE id = ? AND "isDelete" = 0
                    """, (row, number) -> {
                var app = new App();
                app.setId(row.getLong("id"));
                app.setUserId(row.getLong("userId"));
                app.setCodeGenType(row.getString("codeGenType"));
                app.setInitPrompt(row.getString("initPrompt"));
                app.setInitImageIds(LongListJsonbTypeHandler.read(row.getString("init_image_ids")));
                return app;
            }, appId));
        }

        GenerationTask byId(UUID taskId) {
            return first(jdbc.query("SELECT * FROM generation_task WHERE task_id = ?", TASK, taskId));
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

        void withinTransaction(Runnable work) {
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
            if (task.source() != null) {
                jdbc.update("""
                        INSERT INTO generation_task (task_id, app_id, user_id, client_request_id, code_gen_type,
                            message, status, image_attachments, memory_mode, source_repository_id, source_generation)
                        VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', CAST(? AS jsonb), ?, ?, ?)
                        """, task.id(), task.appId(), task.userId(), task.clientRequestId(), task.codeGenType(),
                        task.message(), attachments.isEmpty() ? null : encode(attachments), mode.wireValue(),
                        task.source().repositoryId(), task.source().generation());
                return;
            }
            jdbc.update("""
                    INSERT INTO generation_task (task_id, app_id, user_id, client_request_id, code_gen_type,
                        message, status, staging_path, current_path, backup_path, image_attachments, memory_mode)
                    VALUES (?, ?, ?, ?, ?, ?, 'RUNNING', ?, ?, ?, CAST(? AS jsonb), ?)
                    """, task.id(), task.appId(), task.userId(), task.clientRequestId(), task.codeGenType(),
                    task.message(), task.paths().staging().toString(), task.paths().current().toString(),
                    task.paths().backup().toString(), attachments.isEmpty() ? null : encode(attachments), mode.wireValue());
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

        void finishCancel(UUID id) {
            if (jdbc.update("""
                    UPDATE generation_task SET status = 'CANCELLED', finished_at = clock_timestamp(),
                        result_committed = TRUE
                    WHERE task_id = ? AND status = 'RUNNING' AND cancel_requested_at IS NOT NULL
                      AND commit_payload IS NOT NULL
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

        Set<String> versionedImageUrls(GenerationTask task) {
            return Set.copyOf(jdbc.queryForList("""
                    SELECT public_url FROM user_image_attachment
                    WHERE app_id = ? AND user_id = ? AND public_url IS NOT NULL
                    UNION
                    SELECT r->>'publicUrl' FROM generation_task t
                    CROSS JOIN LATERAL jsonb_array_elements(COALESCE(t.image_asset_reservations, '[]'::jsonb)) r
                    WHERE t.app_id = ? AND t.user_id = ? AND r->>'publicUrl' IS NOT NULL
                    """, String.class, task.appId(), task.userId(), task.appId(), task.userId()));
        }

        VersionedImage versionedImage(GenerationTask task, String url) {
            var images = jdbc.query("""
                    SELECT a.id, a.object_key, a.public_object_key, a.published_at, reservation.task_id
                    FROM user_image_attachment a
                    LEFT JOIN LATERAL (
                        SELECT t.task_id FROM generation_task t
                        CROSS JOIN LATERAL jsonb_array_elements(COALESCE(t.image_asset_reservations, '[]'::jsonb)) r
                        WHERE t.app_id = a.app_id AND t.user_id = a.user_id
                          AND (t.task_id = ? OR t.status IN ('FAILED', 'CANCELLED', 'SUCCEEDED'))
                          AND r->>'taskId' = t.task_id::text AND r->>'imageId' = a.id::text
                          AND r->>'publicUrl' = a.public_url AND r->>'objectKey' = a.public_object_key
                        ORDER BY t.created_at DESC LIMIT 1
                    ) reservation ON TRUE
                    WHERE a.app_id = ? AND a.user_id = ? AND a.public_url = ?
                      AND (a.published_at IS NOT NULL OR reservation.task_id IS NOT NULL)
                    FOR UPDATE OF a
                    """, (row, index) -> {
                UUID origin = row.getObject("task_id", UUID.class);
                var asset = new ImageAssetReservation(origin == null ? task.id() : origin, row.getLong("id"),
                        row.getString("public_object_key"), url);
                return new VersionedImage(asset, row.getString("object_key"), row.getObject("published_at") != null);
            }, task.id(), task.appId(), task.userId(), url);
            return images.size() == 1 ? images.getFirst() : null;
        }

        void versionedImageManifest(UUID task, List<ImageAssetReservation> manifest) {
            int updated = jdbc.update("""
                    UPDATE generation_task SET asset_publish_manifest = CAST(? AS jsonb)
                    WHERE task_id = ? AND source_repository_id IS NOT NULL AND status = 'COMMITTING'
                    """, encode(manifest), task);
            if (updated != 1) {
                throw new IllegalStateException("无法记录版本化图片交付清单");
            }
        }

        record VersionedImage(ImageAssetReservation asset, String privateKey, boolean published) {
        }

        void imagePublished(long imageId) {
            UserImageAttachmentMapper.published(jdbc, imageId);
        }

        void start(UUID id) {
            jdbc.update("UPDATE generation_task SET started_at = clock_timestamp() WHERE task_id = ?", id);
        }

        void sourceSettled(UUID id) {
            if (jdbc.update("""
                    UPDATE generation_task SET source_settled = TRUE
                    WHERE task_id = ? AND source_repository_id IS NOT NULL
                    """, id) != 1) {
                throw new IllegalStateException("无法结算生成源码");
            }
        }

        void rejectVersioned(UUID id, String payload, String code, String message) {
            if (jdbc.update("""
                    UPDATE generation_task SET commit_payload=CAST(? AS jsonb), failure_code=?, failure_message=?,
                        memory_changes=NULL
                    WHERE task_id=? AND source_repository_id IS NOT NULL AND status='COMMITTING'
                      AND NOT source_settled AND NOT result_committed
                    """, payload, code, message, id) != 1) {
                throw new IllegalStateException("无法记录版本化生成失败");
            }
        }

        void updateVersionedResult(UUID id, String payload) {
            if (jdbc.update("""
                    UPDATE generation_task SET commit_payload=CAST(? AS jsonb)
                    WHERE task_id=? AND source_repository_id IS NOT NULL AND status='COMMITTING'
                      AND NOT source_settled AND NOT result_committed
                    """, payload, id) != 1) {
                throw new IllegalStateException("无法记录已接收的版本化产物");
            }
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
            jdbc.update("UPDATE generation_task SET status = ?, finished_at = clock_timestamp() WHERE task_id = ?",
                    status.name(), id);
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
        String staging = row.getString("staging_path");
        var source = staging == null ? new SourceWorkspaceState(row.getLong("app_id"), row.getLong("user_id"),
                row.getObject("source_repository_id", UUID.class), row.getLong("source_generation"),
                SourceWorkspaceState.Status.ACTIVE, null) : null;
        return new GenerationTask(row.getObject("task_id", UUID.class), row.getLong("app_id"), row.getLong("user_id"),
                row.getString("client_request_id"), row.getString("code_gen_type"), row.getString("message"),
                GenerationTask.Status.valueOf(row.getString("status")),
                phase == null ? null : GenerationTask.Phase.valueOf(phase), row.getString("commit_payload"),
                row.getString("failure_code"), row.getString("failure_message"), staging == null ? null :
                new WorkspaceStagingManager.Paths(Path.of(staging), Path.of(row.getString("current_path")),
                        Path.of(row.getString("backup_path"))), row.getObject("had_current", Boolean.class),
                row.getTimestamp("started_at") != null, row.getBoolean("result_committed"),
                cancelRequestedAt == null ? null : cancelRequestedAt.toInstant(ZoneOffset.UTC),
                decode(row.getString("image_attachments"), IMAGES),
                decode(row.getString("image_asset_reservations"), ASSETS),
                decode(row.getString("asset_publish_manifest"), ASSETS),
                Mode.fromWire(row.getString("memory_mode")), decode(row.getString("memory_stages"), MEMORY_STAGES),
                row.getString("memory_outcomes") != null, row.getBoolean("chat_only"), source,
                source != null && row.getBoolean("source_settled"));
    }
}
