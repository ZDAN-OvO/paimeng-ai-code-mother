package com.zdan.paimengaicodemother.source.state;

import java.time.Instant;
import java.util.UUID;

public record SourceWorkspaceState(
        long appId, long ownerId, UUID repositoryId, long generation, Status status, Instant deletionRequestedAt) {

    public enum Status {
        NEW, ACTIVE, RECLAIMED, DELETING
    }
}
