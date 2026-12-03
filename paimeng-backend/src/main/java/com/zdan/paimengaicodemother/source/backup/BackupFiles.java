package com.zdan.paimengaicodemother.source.backup;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.SourceWorkspace.BundleManifest;
import com.zdan.paimengaicodemother.source.backup.SourceWorkspaceRecovery.BuildStopProof;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

final class BackupFiles {

    static final long MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private final Path root;

    BackupFiles(Path root) {
        if (!root.isAbsolute()) {
            throw new IllegalArgumentException("备份暂存目录必须是绝对路径");
        }
        this.root = root.normalize();
    }

    Path spool(UUID attempt) throws IOException {
        return createDirectories(root.resolve("spool").resolve(attempt.toString()));
    }

    Temporary temporary(String type, long budget) throws IOException {
        Path parent = createDirectories(root.resolve(type));
        requireSpace(parent, budget);
        return new Temporary(Files.createTempDirectory(parent, "candidate-"));
    }

    static void requireSpace(Path directory, long budget) throws IOException {
        if (Files.getFileStore(directory).getUsableSpace() < budget) {
            throw new IOException("源码备份暂存空间不足");
        }
    }

    private static Path createDirectories(Path path) throws IOException {
        Path current = path.getRoot();
        for (Path relative : path) {
            current = current.resolve(relative);
            try {
                Files.createDirectory(current);
            } catch (java.nio.file.FileAlreadyExistsException existing) {
                if (!Files.isDirectory(current, NOFOLLOW_LINKS)) {
                    throw new IOException("备份路径必须是实际目录", existing);
                }
            }
        }
        return path;
    }

    static byte[] json(Object value) throws IOException {
        return JSON.writeValueAsBytes(value);
    }

    static String jsonText(Object value) throws IOException {
        return JSON.writeValueAsString(value);
    }

    static String buildStopsText(List<BuildStopProof> proofs) {
        try {
            return JSON.writeValueAsString(proofs);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法序列化构建停止证明", failure);
        }
    }

    static List<BuildStopProof> buildStops(String value) {
        try {
            return JSON.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("无法读取持久构建停止证明", failure);
        }
    }

    static Manifest manifest(byte[] contents) throws IOException {
        return JSON.readValue(contents, Manifest.class);
    }

    static BundleManifest gitManifest(String value) throws IOException {
        return JSON.readValue(value, BundleManifest.class);
    }

    static java.util.Map<UUID, String> retained(String value) throws IOException {
        return JSON.readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() { });
    }

    static Fingerprint fingerprint(Path path, long limit) throws IOException {
        try (InputStream input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            return transfer(input, null, limit);
        }
    }

    static void fetch(PrivateObjectStore objects, String key, Fingerprint expected, Path output, long limit)
            throws IOException {
        if (expected.bytes() > limit) {
            throw new IOException("源码备份对象超出暂存预算");
        }
        try (InputStream input = objects.open(key)) {
            Fingerprint actual = transfer(input, output, expected.bytes());
            if (!expected.equals(actual)) {
                throw new WrongObject();
            }
        }
    }

    private static Fingerprint transfer(InputStream input, Path output, long limit) throws IOException {
        var digest = sha256();
        var hashed = new DigestInputStream(input, digest);
        long size = 0;
        try (var destination = output == null ? java.io.OutputStream.nullOutputStream()
                : Files.newOutputStream(output, CREATE_NEW, WRITE)) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = hashed.read(buffer)) != -1; ) {
                size += count;
                if (size > limit) {
                    throw new WrongObject();
                }
                destination.write(buffer, 0, count);
            }
        }
        return new Fingerprint(size, HexFormat.of().formatHex(digest.digest()));
    }

    static Fingerprint fingerprint(byte[] content) {
        return new Fingerprint(content.length, HexFormat.of().formatHex(sha256().digest(content)));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void removeTree(Path path) throws IOException {
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(path)) {
            for (Path child : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(child);
            }
        }
    }

    record Fingerprint(long bytes, String sha256) {
    }

    record Manifest(int version, long appId, UUID repositoryId, long revision, long generation, String bundleKey,
                    Fingerprint bundle, BundleManifest git) {
    }

    record Tombstone(int version, long appId, UUID repositoryId, long generation, String deletionRequestedAt) {
    }

    record Temporary(Path path) implements AutoCloseable {
        SourceWorkspace workspace() {
            return new SourceWorkspace(path.resolve("workspace"));
        }

        @Override
        public void close() throws IOException {
            removeTree(path);
        }
    }

    static final class WrongObject extends IOException {
        WrongObject() {
            super("固定备份对象长度或 SHA-256 不一致");
        }
    }
}
