package com.zdan.paimengaicodemother.source.generation;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.source.SourceWorkspace.LockedWorkspace;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;
import static com.zdan.paimengaicodemother.source.generation.VersionedSources.error;

@Component
class SourceBuildFiles {
    private static final int MAX_FILES = 10_000;
    private static final int MAX_ARTIFACT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private final Path exchange;
    private final Path candidates;

    SourceBuildFiles(WorkspaceProperties settings, @Value("${PAIMENG_SOURCE_BUILD_ROOT:}") String configured) {
        exchange = configured.isBlank() ? settings.getRoot().resolve("source_builds") : Path.of(configured).normalize();
        if (!exchange.isAbsolute() || exchange.startsWith(settings.getSourceRootDir())
                || settings.getSourceRootDir().startsWith(exchange)) {
            throw new IllegalArgumentException("独立构建根必须与源码卷路径隔离");
        }
        candidates = settings.getSourceRootDir().resolve(".paimeng-build-candidates");
    }

    void export(LockedWorkspace workspace, String commit, UUID id) throws IOException {
        Path job = exchange.resolve(id.toString());
        Path input = job.resolve("input");
        Path output = job.resolve("output");
        directory(job, "rwxr-x---", 0750);
        if (!Files.isDirectory(input, NOFOLLOW_LINKS)) {
            Path temporary = Files.createTempDirectory(job, ".input-");
            try {
                workspace.exportCommit(commit, temporary);
                try (var files = Files.walk(temporary)) {
                    for (Path path : files.toList()) {
                        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(
                                Files.isDirectory(path, NOFOLLOW_LINKS) ? "r-xr-x---" : "r--r-----"));
                    }
                }
                Files.move(temporary, input, ATOMIC_MOVE);
                syncDirectory(job);
            } finally {
                if (Files.exists(temporary, NOFOLLOW_LINKS)) {
                    removeTree(temporary);
                }
            }
        }
        directory(job.resolve("work"), "rwxrwx---", 0770);
        directory(output, "rwxrwx---", 0770);
    }

    byte[] readLockfile(UUID id) throws IOException {
        Path output = output(id);
        try (var files = Files.newDirectoryStream(output)) {
            var entries = files.iterator();
            if (!entries.hasNext() || !entries.next().getFileName().toString().equals("package-lock.json")
                    || entries.hasNext()) {
                throw error(422, "INVALID_LOCKFILE_OUTPUT");
            }
            return read(files, output.resolve("package-lock.json"), 4 * 1024 * 1024);
        }
    }

    Path accept(UUID id, VersionedSources sources) throws IOException {
        directory(candidates, "rwx------", 0700);
        Path candidate = candidates.resolve(id.toString());
        if (Files.isDirectory(candidate, NOFOLLOW_LINKS)) {
            return candidate;
        }
        Path output = output(id);
        Path temporary = Files.createTempDirectory(candidates, ".candidate-");
        try {
            try (var opened = Files.newDirectoryStream(output.getParent())) {
                try (var entries = openDirectory(opened, output)) {
                    new ArtifactCopy(sources).copy(entries, output, temporary, 0);
                }
            }
            Path index = temporary.resolve("index.html");
            if (!Files.isRegularFile(index, NOFOLLOW_LINKS) || Files.size(index) == 0) {
                throw error(422, "INVALID_ARTIFACT_INDEX");
            }
            try (var paths = Files.walk(temporary)) {
                for (Path path : paths.filter(value -> Files.isDirectory(value, NOFOLLOW_LINKS)).toList().reversed()) {
                    syncDirectory(path);
                }
            }
            Files.move(temporary, candidate, ATOMIC_MOVE);
            syncDirectory(candidates);
            return candidate;
        } finally {
            removeTree(temporary);
        }
    }

    Path candidate(UUID id) {
        return candidates.resolve(id.toString());
    }

    boolean hasWorkDirectory(UUID id) throws IOException {
        try {
            Files.readAttributes(exchange.resolve(id.toString()).resolve("work"), BasicFileAttributes.class,
                    NOFOLLOW_LINKS);
            return true;
        } catch (java.nio.file.NoSuchFileException missing) {
            return false;
        }
    }

    void clean(UUID id) throws IOException {
        removeTree(exchange.resolve(id.toString()));
        removeTree(candidate(id));
    }

    private Path output(UUID id) throws IOException {
        Path output = exchange.resolve(id.toString()).resolve("output");
        requireDirectories(output);
        return output;
    }

    private static byte[] read(DirectoryStream<Path> directory, Path file, int limit) throws IOException {
        var name = file.getFileName();
        var view = directory instanceof SecureDirectoryStream<Path> secure
                ? secure.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS)
                : Files.getFileAttributeView(file, BasicFileAttributeView.class, NOFOLLOW_LINKS);
        var attributes = view.readAttributes();
        if (!attributes.isRegularFile()
                || !validIdentity(file, attributes)) {
            throw error(422, "INVALID_ARTIFACT_FILE");
        }
        if (attributes.size() > limit) {
            throw error(422, "ARTIFACT_TOO_LARGE");
        }
        try (var channel = directory instanceof SecureDirectoryStream<Path> secure
                     ? secure.newByteChannel(name, Set.of(READ, NOFOLLOW_LINKS))
                     : Files.newByteChannel(file, Set.of(READ, NOFOLLOW_LINKS));
             InputStream input = Channels.newInputStream(channel)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw error(422, "ARTIFACT_TOO_LARGE");
            }
            if (!validIdentity(file, attributes) || !attributes.fileKey().equals(view.readAttributes().fileKey())) {
                throw error(422, "BUILD_OUTPUT_CHANGED");
            }
            return bytes;
        }
    }

    private static boolean validIdentity(Path path, BasicFileAttributes observed) throws IOException {
        var attrs = Files.readAttributes(path, "unix:fileKey,nlink", NOFOLLOW_LINKS);
        return observed.fileKey() != null && observed.fileKey().equals(attrs.get("fileKey"))
                && ((Number) attrs.get("nlink")).intValue() == 1;
    }

    private static DirectoryStream<Path> openDirectory(DirectoryStream<Path> parent, Path path) throws IOException {
        if (parent instanceof SecureDirectoryStream<Path> secure) {
            return secure.newDirectoryStream(path.getFileName(), NOFOLLOW_LINKS);
        }
        // 部分 Linux JDK 不支持相对目录句柄。可信构建端完成交接后，按完整路径逐层核对。
        requireDirectories(path);
        return Files.newDirectoryStream(path);
    }

    private static void requireDirectories(Path directory) throws IOException {
        for (Path path = directory; path != null; path = path.getParent()) {
            if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
                if (!Files.exists(path, NOFOLLOW_LINKS)) {
                    throw new java.nio.file.NoSuchFileException(path.toString());
                }
                throw error(422, "INVALID_ARTIFACT_PATH");
            }
        }
    }

    private static void directory(Path path, String permissions, int mode) throws IOException {
        Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)));
        requireDirectories(path);
        int current = (Integer) Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS);
        if ((current & 0777) != mode) {
            // 补齐 umask 去掉的组写权限，同时保留卷继承的 setgid。
            Files.setAttribute(path, "unix:mode", (current & 07000) | mode, NOFOLLOW_LINKS);
        }
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static void validateName(Path file) {
        String name = file.getFileName().toString();
        if (name.startsWith(".") || name.indexOf('\\') >= 0 || name.chars().anyMatch(Character::isISOControl)) {
            throw error(422, "INVALID_ARTIFACT_PATH");
        }
    }

    private static void removeTree(Path path) throws IOException {
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
        syncDirectory(path.getParent());
    }

    private static final class ArtifactCopy {
        private final VersionedSources sources;
        private int entries;
        private long totalBytes;

        ArtifactCopy(VersionedSources sources) {
            this.sources = sources;
        }

        void copy(DirectoryStream<Path> directory, Path source, Path target, int depth) throws IOException {
            var original = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!original.isDirectory() || original.fileKey() == null) {
                throw error(422, "INVALID_ARTIFACT_PATH");
            }
            for (Path entry : directory) {
                Path name = entry.getFileName();
                validateName(name);
                if (++entries > MAX_FILES || depth > 32) {
                    throw error(422, "ARTIFACT_TOO_LARGE");
                }
                Path from = source.resolve(name);
                Path to = target.resolve(name);
                var attributes = directory instanceof SecureDirectoryStream<Path> secure
                        ? secure.getFileAttributeView(name, BasicFileAttributeView.class, NOFOLLOW_LINKS).readAttributes()
                        : Files.readAttributes(from, BasicFileAttributes.class, NOFOLLOW_LINKS);
                if (attributes.isDirectory()) {
                    Files.createDirectory(to);
                    try (var child = openDirectory(directory, from)) {
                        copy(child, from, to, depth + 1);
                    }
                    continue;
                }
                byte[] bytes = read(directory, from, MAX_FILE_BYTES);
                totalBytes += bytes.length;
                if (totalBytes > MAX_ARTIFACT_BYTES) {
                    throw error(422, "ARTIFACT_TOO_LARGE");
                }
                sources.checkContent(bytes);
                Files.write(to, bytes);
                try (var channel = FileChannel.open(to, WRITE, NOFOLLOW_LINKS)) {
                    channel.force(true);
                }
            }
            requireDirectories(source);
            var verified = Files.readAttributes(source, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!original.fileKey().equals(verified.fileKey())
                    || !original.lastModifiedTime().equals(verified.lastModifiedTime())) {
                throw error(422, "BUILD_OUTPUT_CHANGED");
            }
        }
    }
}
