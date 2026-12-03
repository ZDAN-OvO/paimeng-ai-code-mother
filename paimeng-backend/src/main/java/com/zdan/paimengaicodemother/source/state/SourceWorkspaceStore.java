package com.zdan.paimengaicodemother.source.state;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Repository;

@Repository
public class SourceWorkspaceStore {

    private static final String SELECT_STATE = """
            SELECT a.id, a."userId", a."isDelete", a.source_versioned,
                   w.owner_id, w.repository_id, w.workspace_generation, w.workspace_status, w.deletion_requested_at
            FROM public.app a
            LEFT JOIN public.app_source_workspace w ON w.app_id = a.id
            """;

    private static final RowMapper<ApplicationState> STATE = (row, number) -> {
        long appId = row.getLong("id");
        long ownerId = row.getLong("userId");
        boolean deleted = row.getInt("isDelete") != 0;
        boolean versioned = row.getBoolean("source_versioned");
        UUID repositoryId = row.getObject("repository_id", UUID.class);
        if (versioned != (repositoryId != null) || (versioned && ownerId != row.getLong("owner_id"))) {
            throw new IllegalStateException("版本化源码记录与应用不一致，应用 ID " + appId);
        }
        SourceWorkspaceState workspace = null;
        if (versioned) {
            OffsetDateTime deletion = row.getObject("deletion_requested_at", OffsetDateTime.class);
            workspace = new SourceWorkspaceState(appId, ownerId, repositoryId, row.getLong("workspace_generation"),
                    Status.valueOf(row.getString("workspace_status")), deletion == null ? null : deletion.toInstant());
        }
        return new ApplicationState(deleted, workspace);
    };

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final WorkspaceProperties workspaceProperties;

    public SourceWorkspaceStore(DataSource dataSource, WorkspaceProperties workspaceProperties) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.workspaceProperties = workspaceProperties;
    }

    public Optional<SourceWorkspaceState> findVersioned(long appId) {
        return read(jdbc, appId).filter(state -> !state.deleted()).map(ApplicationState::workspace);
    }

    public boolean isVersioned(long appId) {
        return read(jdbc, appId).map(ApplicationState::workspace).isPresent();
    }

    public SourceWorkspaceState requireLive(long appId) {
        SourceWorkspaceState state = findVersioned(appId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用没有版本化源码"));
        if (state.status() == Status.DELETING) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "应用正在删除");
        }
        return state;
    }

    public Optional<SourceWorkspaceState> findDeletion(long appId) {
        return read(jdbc, appId).map(ApplicationState::workspace).filter(state -> state.status() == Status.DELETING);
    }

    /** 恢复任务只领取应用尚未完成逻辑删除的持久删除意图。 */
    public List<SourceWorkspaceState> pendingDeletions(int limit) {
        return jdbc.query(SELECT_STATE + """
                WHERE a."isDelete" = 0 AND w.workspace_status = 'DELETING'
                ORDER BY w.deletion_requested_at, a.id
                LIMIT ?
                """, STATE, limit).stream().map(ApplicationState::workspace).toList();
    }

    public void noteAccess(SourceWorkspaceState state, Ticket ticket) {
        Objects.requireNonNull(ticket);
        jdbc.update("""
                UPDATE public.app_source_workspace SET last_access_at = clock_timestamp()
                WHERE app_id = ? AND repository_id = ? AND workspace_generation = ? AND workspace_status = 'ACTIVE'
                """, state.appId(), state.repositoryId(), state.generation());
    }

    /** 获取卷锁后调用，检查绑定、代次和可读写状态。 */
    public SourceWorkspaceState requireActive(SourceWorkspaceState expected) {
        if (expected.status() != Status.ACTIVE) {
            throw changed();
        }
        return requireCurrent(expected);
    }

    /** 锁内复核 PG 状态与卷上的仓库标识后，才允许访问当前草稿。 */
    public <T> T withActiveWorkspace(SourceWorkspaceState expected, SourceWorkspace.LockedOperation<T> operation)
            throws IOException {
        return new SourceWorkspace(workspaceProperties.getSourceRootDir())
                .withLock(Long.toString(expected.appId()), locked -> {
                    requireActive(expected);
                    locked.requireRepository(expected.repositoryId());
                    return operation.run(locked);
                });
    }

    /** 获取卷锁后调用，检查首次初始化或恢复所依据的持久记录。 */
    public SourceWorkspaceState requireCurrent(SourceWorkspaceState expected) {
        SourceWorkspaceState actual = requireLive(expected.appId());
        if (!actual.equals(expected)) {
            throw changed();
        }
        return actual;
    }

    /** 首次生成时初始化。目录落盘后才标记可用，失败后可以按原仓库身份重试。 */
    public SourceWorkspaceState initialize(SourceWorkspaceState expected, Ticket ticket) {
        Objects.requireNonNull(ticket, "源码工作区初始化需要停写票据");
        if (expected.status() != Status.NEW) {
            throw changed();
        }
        var workspace = new SourceWorkspace(workspaceProperties.getSourceRootDir());
        try {
            return workspace.withLock(Long.toString(expected.appId()), locked -> {
                requireCurrent(expected);
                locked.initialize(expected.repositoryId());
                return transition(expected, Status.NEW, Status.ACTIVE, 0, ticket);
            });
        } catch (IOException error) {
            throw new UncheckedIOException("无法初始化版本化源码工作区", error);
        }
    }

    /** 仅在卷锁和已登记的停写票据内调用。 */
    public SourceWorkspaceState markReclaimed(SourceWorkspaceState expected, Ticket ticket) {
        return transition(expected, Status.ACTIVE, Status.RECLAIMED, 1, ticket);
    }

    /** 仅在卷锁内、恢复候选核验并接回后调用。 */
    public SourceWorkspaceState markRestored(SourceWorkspaceState expected, Ticket ticket) {
        return transition(expected, Status.RECLAIMED, Status.ACTIVE, 1, ticket);
    }

    /** 仅在卷锁内隔离旧写者后调用。 */
    public SourceWorkspaceState advanceGeneration(SourceWorkspaceState expected, Ticket ticket) {
        return transition(expected, Status.ACTIVE, Status.ACTIVE, 1, ticket);
    }

    private SourceWorkspaceState transition(SourceWorkspaceState expected, Status from, Status to,
                                            int generationIncrement, Ticket ticket) {
        Objects.requireNonNull(ticket, "源码状态变更需要停写票据");
        if (expected.status() != from) {
            throw changed();
        }
        int updated = jdbc.update("""
                UPDATE public.app_source_workspace w
                SET workspace_status = ?, workspace_generation = workspace_generation + ?, last_access_at = clock_timestamp()
                FROM public.app a
                WHERE w.app_id = ? AND w.repository_id = ? AND w.owner_id = ?
                  AND w.workspace_generation = ? AND w.workspace_status = ?
                  AND a.id = w.app_id AND a."userId" = w.owner_id AND a.source_versioned AND a."isDelete" = 0
                """, to.name(), generationIncrement, expected.appId(), expected.repositoryId(), expected.ownerId(),
                expected.generation(), from.name());
        if (updated != 1) {
            throw changed();
        }
        return new SourceWorkspaceState(expected.appId(), expected.ownerId(), expected.repositoryId(),
                expected.generation() + generationIncrement, to, null);
    }

    /** 应用准入锁与生成任务共用，数据库会话在卷锁内提交删除意图。 */
    public SourceWorkspaceState registerDeletion(long appId, Ticket ticket) {
        Objects.requireNonNull(ticket, "源码删除需要停写票据");
        String lockName = "admission:" + appId;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            var session = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            session.query("SELECT pg_advisory_lock(hashtextextended(?, 0))", row -> { }, lockName);
            try {
                var workspace = new SourceWorkspace(workspaceProperties.getSourceRootDir());
                return workspace.withLock(Long.toString(appId), locked -> registerDeletion(session, appId));
            } finally {
                try {
                    if (!Boolean.TRUE.equals(session.queryForObject(
                            "SELECT pg_advisory_unlock(hashtextextended(?, 0))", Boolean.class, lockName))) {
                        throw new IllegalStateException("应用准入锁已丢失");
                    }
                } catch (RuntimeException error) {
                    connection.abort(Runnable::run);
                    throw error;
                }
            }
        } catch (IOException error) {
            throw new UncheckedIOException("无法锁定待删除的源码工作区", error);
        } catch (SQLException error) {
            throw new IllegalStateException("无法取得应用准入数据库会话", error);
        }
    }

    private SourceWorkspaceState registerDeletion(JdbcTemplate session, long appId) {
        ApplicationState application = read(session, appId)
                .filter(state -> state.workspace() != null)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND_ERROR, "应用没有版本化源码"));
        SourceWorkspaceState current = application.workspace();
        if (current.status() == Status.DELETING) {
            return current;
        }
        if (application.deleted()) {
            throw changed();
        }
        boolean generating = Boolean.TRUE.equals(session.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM public.generation_task WHERE app_id = ? AND status IN ('RUNNING', 'COMMITTING')
                )
                """, Boolean.class, appId));
        if (generating) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "应用正在生成，请稍后删除");
        }
        return session.query("""
                UPDATE public.app_source_workspace w
                SET workspace_status = 'DELETING', workspace_generation = workspace_generation + 1,
                    deletion_requested_at = clock_timestamp()
                FROM public.app a
                WHERE w.app_id = ? AND w.workspace_generation = ? AND w.repository_id = ?
                  AND w.owner_id = ? AND w.deletion_requested_at IS NULL
                  AND a.id = w.app_id AND a."userId" = w.owner_id AND a.source_versioned AND a."isDelete" = 0
                RETURNING w.workspace_generation, w.deletion_requested_at
                """, (row, number) -> new SourceWorkspaceState(appId, current.ownerId(), current.repositoryId(),
                        row.getLong("workspace_generation"), Status.DELETING,
                        row.getObject("deletion_requested_at", OffsetDateTime.class).toInstant()),
                appId, current.generation(), current.repositoryId(), current.ownerId())
                .stream().findFirst().orElseThrow(SourceWorkspaceStore::changed);
    }

    public boolean deletionCompleted(SourceWorkspaceState tombstone) {
        return tombstone.status() == Status.DELETING && read(jdbc, tombstone.appId()).filter(ApplicationState::deleted)
                .map(ApplicationState::workspace).filter(tombstone::equals).isPresent();
    }

    private static Optional<ApplicationState> read(JdbcTemplate jdbc, long appId) {
        return jdbc.query(SELECT_STATE + "WHERE a.id = ?", STATE, appId).stream().findFirst();
    }

    private static BusinessException changed() {
        return new BusinessException(ErrorCode.OPERATION_ERROR, "源码工作区状态或代次已变更，请重试");
    }

    private record ApplicationState(boolean deleted, SourceWorkspaceState workspace) {
    }
}
