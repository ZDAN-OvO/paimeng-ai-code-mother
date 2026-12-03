package com.zdan.paimengaicodemother.source.generation;

import com.zdan.paimengaicodemother.source.SourceArtifacts;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.BuildStopProof;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.Loss;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.RecoveryIntegration;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class SourceGenerationRecovery implements RecoveryIntegration {
    private final SourceGenerationJournal journal;
    private final ObjectProvider<SourceArtifacts> artifacts;

    SourceGenerationRecovery(SourceGenerationJournal journal, ObjectProvider<SourceArtifacts> artifacts) {
        this.journal = journal;
        this.artifacts = artifacts;
    }

    @Override
    public boolean canReclaim(SourceWorkspaceState active) {
        return !journal.any("""
                SELECT EXISTS (
                    SELECT 1 FROM generation_task t
                    WHERE t.app_id=? AND t.source_repository_id=?
                      AND (NOT t.source_settled OR EXISTS (
                            SELECT 1 FROM generation_source_operation o WHERE o.task_id=t.task_id AND o.result IS NULL
                        ) OR EXISTS (
                            SELECT 1 FROM generation_source_build b WHERE b.task_id=t.task_id
                                AND b.status IN ('preparing','running','received')
                        ))
                )
                """, active.appId(), active.repositoryId());
    }

    @Override
    public void settleLoss(SourceWorkspaceState fenced, Loss recoveryPoint) {
        settleLostBuilds(fenced, recoveryPoint.buildStops());
        journal.update("""
                UPDATE generation_source_operation o
                SET result='{"errorCode":"SOURCE_VOLUME_LOST"}'::jsonb,payload=NULL
                FROM generation_task t WHERE o.task_id=t.task_id AND t.app_id=? AND t.source_repository_id=?
                    AND t.source_generation<? AND o.result IS NULL
                """, fenced.appId(), fenced.repositoryId(), fenced.generation());
        journal.update("""
                UPDATE generation_task
                SET source_settled=TRUE, memory_changes=NULL,
                    status=CASE WHEN cancel_requested_at IS NULL THEN 'COMMITTING' ELSE status END,
                    failure_code=CASE WHEN cancel_requested_at IS NULL THEN 'SOURCE_VOLUME_LOST' ELSE failure_code END,
                    failure_message=CASE WHEN cancel_requested_at IS NULL THEN '源码卷丢失，已按恢复点结算' ELSE failure_message END,
                    commit_payload=CASE WHEN cancel_requested_at IS NULL THEN
                        jsonb_build_object('taskId',task_id::text,'status','failed','content','源码卷丢失，已按恢复点结算',
                            'buildResult',null,'processRecord',null)
                        ELSE commit_payload END
                WHERE app_id=? AND source_repository_id=? AND source_generation<?
                    AND status IN ('RUNNING','COMMITTING') AND NOT source_settled
                """, fenced.appId(), fenced.repositoryId(), fenced.generation());
        journal.update("""
                DELETE FROM generation_source_revision WHERE app_id=? AND repository_id=? AND revision>?
                """, fenced.appId(), fenced.repositoryId(), recoveryPoint.restoredRevision());
        var lifecycle = artifacts.getIfAvailable();
        if (lifecycle != null) {
            lifecycle.invalidateAfterLoss(fenced, recoveryPoint.restoredRevision());
        }
    }

    @Override
    public void settleLostBuilds(SourceWorkspaceState fenced, List<BuildStopProof> buildStops) {
        if (!buildStops.isEmpty() && !TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("构建终止证据必须在整卷恢复事务内登记");
        }
        // 无终止证明的旧执行仍由生成恢复器确认。
        for (BuildStopProof proof : buildStops) {
            settleStoppedBuild(fenced, proof);
        }
    }

    private void settleStoppedBuild(SourceWorkspaceState fenced, BuildStopProof proof) {
        // 只兑现已落库的整卷恢复证明。恢复已接回后仍可补录，终态保留首次结果或证明。
        journal.update("""
                WITH proof AS (
                    SELECT CAST(? AS text) AS proof_id, CAST(? AS uuid) AS build_id, CAST(? AS bigint) AS generation,
                           CAST(? AS text) AS daemon_id, CAST(? AS text) AS evidence_sha256
                )
                UPDATE generation_source_build b
                SET status='cancelled',
                    result=jsonb_build_object('errorCode','SOURCE_VOLUME_LOST','pythonStopped',true,
                        'stopProof',jsonb_build_object('proofId',p.proof_id,'daemonId',p.daemon_id,
                            'evidenceSha256',p.evidence_sha256))
                FROM generation_task t JOIN app_source_workspace w ON w.app_id=t.app_id
                JOIN app_source_recovery r ON r.app_id=w.app_id AND r.repository_id=w.repository_id
                CROSS JOIN proof p
                WHERE t.task_id=b.task_id AND b.build_id=p.build_id AND t.app_id=? AND t.source_repository_id=?
                    AND t.source_generation=p.generation AND t.source_generation<r.reclaimed_generation
                    AND w.repository_id=t.source_repository_id AND w.workspace_generation>=r.reclaimed_generation
                    AND r.reclaimed_generation=? AND r.lost_after_revision IS NOT NULL
                    AND r.lost_through_revision IS NOT NULL
                    AND r.phase IN ('RECLAIMED','RESTORING','RESTORED','NO_BACKUP')
                    AND EXISTS (
                        SELECT 1 FROM jsonb_array_elements(r.build_stop_proofs) AS item(evidence)
                        WHERE evidence->>'proofId'=p.proof_id AND evidence->>'buildId'=CAST(p.build_id AS text)
                          AND evidence->>'sourceGeneration'=CAST(p.generation AS text)
                          AND evidence->>'daemonId'=p.daemon_id AND evidence->>'evidenceSha256'=p.evidence_sha256
                    )
                    AND b.status IN ('preparing','running','received')
                """, proof.proofId(), proof.buildId(), proof.sourceGeneration(), proof.daemonId(), proof.evidenceSha256(),
                fenced.appId(), fenced.repositoryId(), fenced.generation());
    }
}
