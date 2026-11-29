package com.zdan.paimengaicodemother.task;

import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

public record WorkspaceResponseSnapshot(Path path) implements AutoCloseable {
    @FunctionalInterface
    public interface Writer {
        void write(OutputStream output) throws IOException;
    }

    public static WorkspaceResponseSnapshot create(Writer writer) {
        try {
            Path path = Files.createTempFile("paimeng-workspace-", ".snapshot");
            try (var output = Files.newOutputStream(path)) {
                writer.write(output);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
            return new WorkspaceResponseSnapshot(path);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public void send(HttpServletResponse response) throws IOException {
        response.setContentLengthLong(Files.size(path));
        Files.copy(path, response.getOutputStream());
    }

    @Override
    public void close() throws IOException {
        Files.deleteIfExists(path);
    }
}
