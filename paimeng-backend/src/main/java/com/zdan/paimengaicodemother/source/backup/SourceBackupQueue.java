package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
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
}
