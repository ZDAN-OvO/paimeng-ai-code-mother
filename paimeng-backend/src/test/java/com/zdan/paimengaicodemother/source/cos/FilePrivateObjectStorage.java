package com.zdan.paimengaicodemother.source.cos;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.OptionalLong;

/** 使用测试专用目录，目录所在的文件系统须支持硬链接。 */
public final class FilePrivateObjectStorage {

    private final Path directory;
    private final PrivateObjectKeys keys;

    public FilePrivateObjectStorage(Path directory, String prefix) throws IOException {
        this.directory = Files.createDirectories(directory);
        this.keys = new PrivateObjectKeys(prefix);
    }

    public PrivateObjectStore backup() {
        return new PrivateObjectStore() {
            @Override
            public Creation create(String key, Path source) throws IOException {
                Path target = objectPath(keys.forBackup(key));
                TencentCosObjects.requireUploadFile(source);
                Path staging = Files.createTempFile(directory, "upload-", ".tmp");
                try {
                    Files.copy(source, staging, StandardCopyOption.REPLACE_EXISTING);
                    // 一次性公开完整文件。即使多个实例共用目录，已有对象也不会被替换。
                    Files.createLink(target, staging);
                    return Creation.CREATED;
                } catch (FileAlreadyExistsException e) {
                    return Creation.ALREADY_EXISTS;
                } finally {
                    Files.deleteIfExists(staging);
                }
            }

            @Override
            public InputStream open(String key) throws IOException {
                return Files.newInputStream(objectPath(keys.forBackup(key)));
            }

            @Override
            public OptionalLong size(String key) throws IOException {
                return length(objectPath(keys.forBackup(key)));
            }
        };
    }

    public PrivateObjectCleanup cleanup() {
        return new PrivateObjectCleanup() {
            @Override
            public void delete(String key) throws IOException {
                Files.deleteIfExists(objectPath(keys.forCleanup(key)));
            }

            @Override
            public OptionalLong size(String key) throws IOException {
                return length(objectPath(keys.forCleanup(key)));
            }
        };
    }

    private Path objectPath(String key) {
        // COS 区分大小写，也容许本机文件系统的保留名称。用键的哈希消除本机路径别名。
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
            return directory.resolve(HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OptionalLong length(Path object) throws IOException {
        try {
            return OptionalLong.of(Files.size(object));
        } catch (NoSuchFileException e) {
            return OptionalLong.empty();
        }
    }
}
