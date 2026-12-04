package com.zdan.paimengaicodemother.source.state;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.Submission;
import com.zdan.paimengaicodemother.task.GenerationTaskCoordinator.SubmitRequest;

import java.time.Instant;
import java.util.UUID;

/** 应用入口和源码、备份、产物处理器之间的契约。所有应用 ID 在公开响应中使用字符串。 */
public final class VersionedAppHandlers {

    private VersionedAppHandlers() {
    }

    public interface Generation {
        /** 准入锁内复核持久标记和墓碑。返回前登记可恢复的任务，或为在途操作分配子票据。 */
        Submission submit(SourceWorkspaceState workspace, SubmitRequest request, Ticket ticket);
    }

    public interface Restore {
        /** 用原仓库身份恢复，持卷锁复核代次后再接回并标记为可用。 */
        void restore(SourceWorkspaceState reclaimedWorkspace, Ticket ticket);
    }

    public interface Deletion {
        /**
         * 根据同一墓碑幂等办理，在相应锁内结算。
         * 独立墓碑校验、站点停用和持久删除完成后，才可设置 app 的逻辑删除标记。
         */
        void continueDeletion(SourceWorkspaceState tombstone, Ticket ticket);
    }

    public interface Delivery {
        /** 读取服务端登记的预览和发布记录。 */
        DeliveryState status(SourceWorkspaceState workspace);

        /** 确认凭证绑定当前应用、指定产物和有效期。 */
        Confirmation confirm(SourceWorkspaceState workspace, UUID artifactId, Ticket ticket);

        /** 持所需的锁复核墓碑和固定发布目标，并等待可核验的源码备份。 */
        Publication publish(SourceWorkspaceState workspace, String confirmationToken, Ticket ticket);

        default DraftStatus draftStatus(SourceWorkspaceState workspace) {
            return new DraftStatus(null, null, null);
        }
    }

    public record DeliveryState(Preview preview, Publication publication,
                                @JsonInclude(JsonInclude.Include.NON_NULL) LegacyPreview legacyPreview,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String legacyPublicationUrl) {
        public DeliveryState(Preview preview, Publication publication) {
            this(preview, publication, null, null);
        }
    }

    /** 旧预览没有固定构建产物标识，因此不能直接用于发布确认。 */
    public record LegacyPreview(String url, Instant expiresAt) {
    }

    public record Preview(UUID artifactId, String commitId, String url, Instant expiresAt, boolean stale) {
    }

    public record Confirmation(UUID artifactId, String commitId, String token, Instant expiresAt) {
    }

    public enum PublicationStatus {
        PUBLISHED, BACKUP_PENDING, BACKUP_UNVERIFIED, CONFIRMATION_EXPIRED
    }

    public record Publication(PublicationStatus status, UUID artifactId, String commitId, String url) {
    }

    public record DraftStatus(String commitId, Boolean dirty, BuildStatus latestBuild) {
    }

    public record BuildStatus(UUID buildId, String commitId, String status, UUID artifactId, String errorCode) {
    }

    public record AppStatus(String appId, boolean versioned, SourceWorkspaceState.Status workspaceStatus,
                            DeliveryState delivery,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String draftCommitId,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean draftDirty,
                            @JsonInclude(JsonInclude.Include.NON_NULL) BuildStatus latestBuild) {
        public AppStatus(String appId, boolean versioned, SourceWorkspaceState.Status workspaceStatus,
                         DeliveryState delivery) {
            this(appId, versioned, workspaceStatus, delivery, null, null, null);
        }
    }

    public record RevokeLegacyPreviewRequest(String appId) {
    }

    public record ConfirmRequest(String appId, UUID artifactId) {
    }

    public record PublishRequest(String appId, String confirmationToken) {
    }
}
