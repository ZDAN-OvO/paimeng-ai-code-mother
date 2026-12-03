package com.zdan.paimengaicodemother.source;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

final class SourcePaths {

    private static final Set<String> EXCLUDED = Set.of(".git", ".gitmodules", ".svn", ".hg",
            "node_modules", "dist", "target", "build", ".cache", ".vite", ".next", ".nuxt", ".output",
            "coverage", "__pycache__", ".ds_store", "thumbs.db", ".gitconfig", ".git-credentials",
            ".netrc", ".pypirc", ".aws", ".ssh", ".docker", "credentials.json", "id_rsa", "id_ed25519");
    private static final Pattern INVALID_COMPONENT = Pattern.compile(
            "[\\p{Cntrl}<>:\"|?*\\\\]|^(?i:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\.|$)");

    private SourcePaths() {
    }

    static Path relative(String name) {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("源码文件路径为空");
        }
        for (String part : name.split("/", -1)) {
            if (excluded(part) || part.isEmpty() || part.endsWith(".") || part.endsWith(" ")
                    || INVALID_COMPONENT.matcher(part).find()) {
                throw new IllegalArgumentException("源码文件路径非法或受平台保护");
            }
        }
        return Path.of(name);
    }

    private static boolean excluded(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return EXCLUDED.contains(lower) || lower.startsWith(".env") || lower.startsWith(".paimeng-")
                || lower.startsWith(".git~") || lower.endsWith(".pem") || lower.endsWith(".key")
                || lower.endsWith(".p12") || lower.endsWith(".pfx") || lower.endsWith(".jks");
    }

    static boolean exists(Path path) throws IOException {
        try {
            Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static void directories(Path path) throws IOException {
        Path current = path.getRoot();
        if (current == null || !path.equals(path.normalize())) {
            throw new IllegalArgumentException("需要规范的绝对工作目录");
        }
        for (Path component : path) {
            current = current.resolve(component);
            try {
                directory(current);
            } catch (NoSuchFileException missing) {
                try {
                    Files.createDirectory(current, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rwx------")));
                    syncDirectory(current.getParent());
                } catch (java.nio.file.FileAlreadyExistsException concurrentCreate) {
                    directory(current);
                    syncDirectory(current.getParent());
                }
            }
        }
    }

    static void checkedDirectories(Path base, Path end) throws IOException {
        directory(base);
        Path current = base;
        for (Path component : base.relativize(end)) {
            if (!component.toString().isEmpty()) {
                current = current.resolve(component);
                directory(current);
            }
        }
    }

    static void directory(Path path) throws IOException {
        if (path == null || !Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
            throw new IOException("源码目录类型不安全");
        }
    }

    static void singleFile(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || ((Number) Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS)).intValue() != 1) {
            throw new IOException("源码只允许单链接普通文件");
        }
    }

    static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    static void syncFile(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, WRITE, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    static void syncDirectories(Path base) throws IOException {
        try (var paths = Files.walk(base)) {
            for (Path path : paths.filter(candidate -> Files.isDirectory(candidate, NOFOLLOW_LINKS))
                    .sorted((left, right) -> right.getNameCount() - left.getNameCount()).toList()) {
                syncDirectory(path);
            }
        }
    }

    static List<String> files(Path draft) throws IOException {
        List<String> results = new ArrayList<>();
        collect(draft, draft, results);
        results.sort(String::compareTo);
        return List.copyOf(results);
    }

    private static void collect(Path draft, Path directory, List<String> results) throws IOException {
        directory(directory);
        try (var children = Files.newDirectoryStream(directory)) {
            for (Path child : children) {
                if (excluded(child.getFileName().toString())) {
                    continue;
                }
                String name = draft.relativize(child).toString().replace(java.io.File.separatorChar, '/');
                if (!draft.resolve(relative(name)).equals(child)) {
                    throw new IOException("源码路径无法无损读取");
                }
                if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                    collect(draft, child, results);
                } else {
                    singleFile(child);
                    results.add(name);
                }
            }
        }
    }

    static void write(Path file, byte[] contents) throws IOException {
        if (exists(file)) {
            singleFile(file);
        }
        Path temporary = Files.createTempFile(file.getParent(), ".paimeng-write-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(contents);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING);
            syncDirectory(file.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static void emptyDirectory(Path directory) throws IOException {
        checkedDirectories(directory.getRoot(), directory);
        try (var entries = Files.newDirectoryStream(directory)) {
            if (entries.iterator().hasNext()) {
                throw new IOException("源码导出或恢复目标必须是空目录");
            }
        }
    }
}
