package com.zdan.paimengaicodemother.source.generation;

import com.fasterxml.jackson.databind.JsonNode;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

public interface VersionedArtifactReceiver {
    /** 按构建 ID 幂等接收 Java 候选目录。此阶段的产物不可对外访问。 */
    Receipt receive(BuildArtifact artifact, Ticket ticket) throws IOException;

    /** 素材结算完成后按同一收据使产物可访问，重复调用必须幂等。 */
    void markReady(BuildArtifact artifact, Receipt receipt, Ticket ticket) throws IOException;

    record BuildArtifact(long appId, UUID taskId, UUID buildId, String commitId, long revision,
                         String inputHash, String lockfileSha256, JsonNode environment,
                         boolean history, Path releaseRoot) {
    }

    record Receipt(UUID artifactId, String previewUrl) {
    }
}
