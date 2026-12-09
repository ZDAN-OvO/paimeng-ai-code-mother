package com.zdan.paimengaicodemother.task;

public class WorkspaceConflict extends RuntimeException {
    private final String reasonCode;

    public WorkspaceConflict(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
