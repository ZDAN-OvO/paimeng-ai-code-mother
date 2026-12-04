package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 持久登记本地提交。外部对象存储由独立工作线程消费此队列。 */
@Component
public final class SourceBackupQueue {
    private final SourceBackupRepository db;
    private final SourceWorkspaceStore states;

    @Autowired
    public SourceBackupQueue(DataSource source, SourceWorkspaceStore states) {
        this(new SourceBackupRepository(source), states);
    }

    SourceBackupQueue(SourceBackupRepository db, SourceWorkspaceStore states) {
        this.db = db;
        this.states = states;
    }

    public void enqueueCommittedLocked(SourceWorkspaceState state, long revision, String commit,
                                       LockedWorkspace workspace, Ticket ticket) throws IOException {
        Objects.requireNonNull(ticket);
        SourceBackupService.requireCommit(commit);
        if (revision <= 0) {
            throw new IllegalArgumentException("源码修订必须为正整数");
        }
        states.requireActive(state);
        workspace.requireRepository(state.repositoryId());
        if (!workspace.containsCommit(commit)) {
            throw new IOException("待登记提交不可从本应用受管引用访问");
        }
        db.enqueue(state, revision, commit);
    }

    /** 仅供离线首个 IMPORT 使用。必须使用登记 ACTIVE 的同一 PG 事务和持有的卷锁。 */
    public static void enqueueInitialImport(JdbcTemplate transaction, SourceWorkspaceState state, String commit,
                                            LockedWorkspace workspace) throws IOException {
        SourceBackupService.requireCommit(commit);
        workspace.requireRepository(state.repositoryId());
        if (!commit.equals(workspace.head())) {
            throw new IOException("待备份的 IMPORT 提交不是持久源码卷的当前提交");
        }
        int inserted = transaction.update("""
                INSERT INTO public.app_source_backup_queue(app_id, repository_id, revision, generation, commit_id)
                SELECT w.app_id, w.repository_id, 1, w.workspace_generation, ?
                FROM public.app_source_workspace w JOIN public.app a ON a.id = w.app_id
                WHERE w.app_id = ? AND w.repository_id = ? AND w.owner_id = ? AND w.workspace_generation = 1
                  AND w.workspace_status = 'ACTIVE' AND a.source_versioned AND a."isDelete" = 0
                """, commit, state.appId(), state.repositoryId(), state.ownerId());
        if (inserted != 1) {
            throw new IllegalStateException("未在当前迁移事务中找到待登记备份的 ACTIVE 工作区");
        }
    }
}
