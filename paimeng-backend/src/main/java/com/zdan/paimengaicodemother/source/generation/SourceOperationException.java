package com.zdan.paimengaicodemother.source.generation;

public final class SourceOperationException extends RuntimeException {
    private final int status;
    private final String code;

    SourceOperationException(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
