package com.zdan.paimengaicodemother.task;

import com.zdan.paimengaicodemother.agent.AgentMemory.Mode;
import com.zdan.paimengaicodemother.agent.AgentMemory.Stage;
import com.zdan.paimengaicodemother.model.vo.ChatImageVO;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

record GenerationTask(UUID id, long appId, long userId, String clientRequestId, String codeGenType,
                      String message, Status status, Phase phase, String commitPayload, String failureCode,
                      String failureMessage, WorkspaceStagingManager.Paths paths, Boolean hadCurrent,
                      boolean started, boolean resultCommitted, Instant cancelRequestedAt,
                      List<ChatImageVO> imageAttachments,
                      List<ImageAssetReservation> imageAssetReservations, List<ImageAssetReservation> assetPublishManifest,
                      Mode memoryMode, List<Stage> memoryStages, boolean memorySettled, boolean chatOnly,
                      String workspaceMode, boolean writerPending, String validationBuildId,
                      String validationTreeOid, String validationArtifactDigest) {
    GenerationTask(UUID id, long appId, long userId, String clientRequestId, String codeGenType, String message,
                   Status status, Phase phase, String commitPayload, String failureCode, String failureMessage,
                   WorkspaceStagingManager.Paths paths, Boolean hadCurrent, boolean started, boolean resultCommitted) {
        this(id, appId, userId, clientRequestId, codeGenType, message, status, phase, commitPayload, failureCode,
                failureMessage, paths, hadCurrent, started, resultCommitted, null, List.of(), List.of(), List.of(),
                Mode.LEGACY, List.of(), false, false, "legacy", false, null, null, null);
    }

    static GenerationTask direct(UUID id, long appId, long userId, String requestId, String type, String message,
                                 WorkspaceStagingManager.Paths paths) {
        return new GenerationTask(id, appId, userId, requestId, type, message, Status.RUNNING, null, null, null, null,
                paths, null, false, false, null, List.of(), List.of(), List.of(),
                Mode.LEGACY, List.of(), false, false, "direct", false, null, null, null);
    }

    boolean direct() {
        return "direct".equals(workspaceMode);
    }

    enum Status {
        RUNNING, COMMITTING, SUCCEEDED, FAILED, CANCELLED;

        String apiValue() {
            return name().toLowerCase(Locale.ROOT);
        }

        boolean terminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    enum Phase {
        STAGED, CURRENT_TO_BACKUP, STAGING_TO_CURRENT, DELIVERED, RESTORING
    }
}
