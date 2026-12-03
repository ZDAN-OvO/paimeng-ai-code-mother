package com.zdan.paimengaicodemother.source;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/** 由 Java 持有应用交付锁和产物锁时操作。代理只读挂载部署根。 */
@Component
public final class ReleaseVolume {
    private final Path root;

    public ReleaseVolume(WorkspaceProperties properties) {
        this.root = properties.getCodeDeployRootDir().resolve(".paimeng");
    }

    /** 放置独立发布目录，保留旧指针。重放必须匹配同一份文件内容。 */
    public Map<String, String> stage(String deployKey, UUID releaseId, Path artifact) throws IOException {
        return stageDirectory(managedDirectory("releases", deployKey), releaseId, artifact);
    }

    static Map<String, String> stageDirectory(Path releases, UUID releaseId, Path artifact) throws IOException {
        Path target = releases.resolve(releaseId.toString());
        SourcePaths.directory(artifact);
        SourcePaths.singleFile(artifact.resolve("index.html"));
        if (Files.size(artifact.resolve("index.html")) == 0) {
            throw new IOException("发布产物 index.html 为空");
        }

        Path candidate = Files.createTempDirectory(releases, ".candidate-");
        try {
            Map<String, String> expected = copyAndHash(artifact, candidate);
            if (SourcePaths.exists(target)) {
                if (!expected.equals(copyAndHash(target, null))) {
                    throw new IOException("同一发布 ID 的文件校验不一致");
                }
            } else {
                SourcePaths.syncDirectories(candidate);
                Files.move(candidate, target, ATOMIC_MOVE);
            }
            SourcePaths.syncDirectory(releases);
            return expected;
        } finally {
            SourceWorkspace.deleteTemporaryTree(candidate);
        }
    }

    public Path directory(String deployKey, UUID releaseId) throws IOException {
        Path release = root.resolve("releases").resolve(validKey(deployKey)).resolve(releaseId.toString());
        SourcePaths.checkedDirectories(root, release);
        return release;
    }

    public Optional<UUID> current(String deployKey) throws IOException {
        String key = validKey(deployKey);
        Path current = root.resolve("current").resolve(key);
        if (!SourcePaths.exists(current)) {
            return Optional.empty();
        }
        SourcePaths.checkedDirectories(root, current.getParent());
        Path link = Files.readSymbolicLink(current);
        if (link.getNameCount() != 4 || link.isAbsolute()
                || !link.getName(0).toString().equals("..") || !link.getName(1).toString().equals("releases")
                || !link.getName(2).toString().equals(key)) {
            throw new IOException("版本发布指针与部署标识不匹配");
        }
        try {
            UUID id = UUID.fromString(link.getFileName().toString());
            if (!id.toString().equals(link.getFileName().toString())) {
                throw new IllegalArgumentException("发布 ID 格式失效");
            }
            directory(deployKey, id);
            return Optional.of(id);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("版本发布指针无效", invalid);
        }
    }

    public void activate(String deployKey, UUID previousRelease, UUID releaseId) throws IOException {
        String key = validKey(deployKey);
        directory(key, releaseId);
        if (SourcePaths.exists(root.resolve("disabled").resolve(key))) {
            throw new IOException("应用站点已停用");
        }
        Path currentDirectory = managedDirectory("current", null);
        UUID observed = current(deployKey).orElse(null);
        if (!releaseId.equals(observed)) {
            if (!Objects.equals(previousRelease, observed)) {
                throw new IOException("本次发布的原站点版本已改变");
            }
            Path candidate = currentDirectory.resolve(".pending-" + UUID.randomUUID());
            try {
                Files.createSymbolicLink(candidate, Path.of("..", "releases", key, releaseId.toString()));
                Files.move(candidate, currentDirectory.resolve(key), ATOMIC_MOVE, REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(candidate);
            }
        }
        SourcePaths.syncDirectory(currentDirectory);
    }

    public void disable(String deployKey) throws IOException {
        SourcePaths.write(managedDirectory("disabled", null).resolve(validKey(deployKey)), new byte[0]);
    }

    void retire(String deployKey, UUID releaseId, boolean disabled) throws IOException {
        String key = validKey(deployKey);
        if (disabled && !SourcePaths.exists(root.resolve("disabled").resolve(key))) {
            throw new IOException("站点入口尚未停用");
        }
        if (!disabled && current(key).filter(releaseId::equals).isPresent()) {
            throw new IOException("不能回收仍在线的发布");
        }
        Path parent = root.resolve("releases").resolve(key);
        Path release = parent.resolve(releaseId.toString());
        if (SourcePaths.exists(release)) {
            SourcePaths.checkedDirectories(root, release);
            SourceWorkspace.deleteTemporaryTree(release);
            SourcePaths.syncDirectory(parent);
        }
    }

    private Path managedDirectory(String name, String deployKey) throws IOException {
        Path deploymentRoot = root.getParent();
        SourcePaths.directories(deploymentRoot.getParent());
        try {
            Files.createDirectory(deploymentRoot, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwxr-xr-x")));
            SourcePaths.syncDirectory(deploymentRoot.getParent());
        } catch (FileAlreadyExistsException exists) {
            SourcePaths.directory(deploymentRoot);
        }
        Path category = root.resolve(name);
        Path directory = deployKey == null ? category : category.resolve(validKey(deployKey));
        SourcePaths.directories(directory);
        Path cursor = directory;
        while (cursor.startsWith(root)) {
            Files.setPosixFilePermissions(cursor, PosixFilePermissions.fromString("rwxr-xr-x"));
            SourcePaths.syncDirectory(cursor);
            cursor = cursor.getParent();
        }
        return directory;
    }

    static Map<String, String> copyAndHash(Path source, Path destination) throws IOException {
        SourcePaths.directory(source);
        var hashes = new TreeMap<String, String>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (destination != null) {
                    Path result = destination.resolve(source.relativize(directory));
                    if (!result.equals(destination)) {
                        Files.createDirectory(result);
                    }
                    Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("rwxr-xr-x"));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                SourcePaths.singleFile(file);
                Path relative = source.relativize(file);
                Path result = file;
                if (destination != null) {
                    result = destination.resolve(relative);
                    try (var input = Files.newInputStream(file, NOFOLLOW_LINKS);
                         var channel = FileChannel.open(result, Set.of(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                                 PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                        input.transferTo(Channels.newOutputStream(channel));
                        SourcePaths.singleFile(result);
                        Files.setPosixFilePermissions(result, PosixFilePermissions.fromString("r--r--r--"));
                        channel.force(true);
                    }
                }
                hashes.put(relative.toString(), sha256(result));
                return FileVisitResult.CONTINUE;
            }
        });
        return Map.copyOf(hashes);
    }

    private static String sha256(Path file) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("缺少 SHA-256", unavailable);
        }
    }

    private static String validKey(String deployKey) {
        if (deployKey == null || !deployKey.matches("[A-Za-z0-9]{6}")) {
            throw new IllegalArgumentException("部署标识格式无效");
        }
        return deployKey;
    }
}
