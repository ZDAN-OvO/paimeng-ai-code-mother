package com.zdan.paimengaicodemother.task;

import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.zdan.paimengaicodemother.config.ChatImageProperties;
import com.zdan.paimengaicodemother.utils.SensitiveImageReferences;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class WorkspaceFiles {
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final Set<String> PRIVATE_NAMES = Set.of(
            ".git", ".npmrc", ".netrc", ".git-credentials", ".ssh", ".aws", ".envrc", ".env");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "html", "htm", "css", "js", "mjs", "cjs", "ts", "jsx", "tsx", "vue", "svelte",
            "json", "map", "svg", "xml", "txt", "md", "yaml", "yml", "webmanifest");
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]|CONIN\\$|CONOUT\\$)(?:\\..*)?");
    private static final HexFormat HEX = HexFormat.of();
    private final SensitiveImageReferences sensitiveImages;

    public WorkspaceFiles(ChatImageProperties properties) {
        sensitiveImages = new SensitiveImageReferences(properties.privateBucket());
    }

    public static boolean privateName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return PRIVATE_NAMES.contains(lower) || lower.startsWith(".env.");
    }

    public static boolean canonicalName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && !name.endsWith(" ") && !name.endsWith(".")
                && Normalizer.isNormalized(name, Normalizer.Form.NFC)
                && StandardCharsets.UTF_8.newEncoder().canEncode(name)
                && !RESERVED.matcher(name).matches()
                && name.codePoints().noneMatch(c -> c < 32 || c == 127 || "<>:\"/\\|?*".indexOf(c) >= 0);
    }

    public static boolean allowed(Path relative) {
        if (relative.isAbsolute() || relative.getRoot() != null) {
            return false;
        }
        for (Path name : relative) {
            if (!canonicalName(name.toString()) || privateName(name.toString())) {
                return false;
            }
        }
        return true;
    }

    public static Path directory(Path path) throws IOException {
        if (!Files.isDirectory(path, NO_LINKS) || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
            throw new IOException("工作区目录不存在或发生重定向");
        }
        return path;
    }

    public static Path regularFile(Path root, Path relative) throws IOException {
        if (!allowed(relative)) {
            throw new IOException("工作区路径包含私密或非规范名称");
        }
        Path path = directory(root);
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            path = directory(path.resolve(relative.getName(i)));
        }
        path = path.resolve(relative.getFileName());
        if (!Files.isRegularFile(path, NO_LINKS) || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
            throw new IOException("工作区包含链接或非普通文件");
        }
        requireSingleLink(path);
        return path;
    }

    static void requireSingleLink(Path path) throws IOException {
        long links;
        if (Platform.isWindows()) {
            links = WindowsLinks.count(path);
        } else if (Files.getFileStore(path).supportsFileAttributeView("unix")) {
            links = ((Number) Files.getAttribute(path, "unix:nlink", NO_LINKS)).longValue();
        } else {
            throw new IOException("文件系统无法确认链接数量");
        }
        if (links != 1) {
            throw new IOException("工作区包含硬链接");
        }
    }

    private static final class WindowsLinks {
        static int count(Path path) throws IOException {
            var kernel = Kernel32.INSTANCE;
            String absolute = path.toAbsolutePath().toString();
            if (absolute.length() >= 260) {
                absolute = absolute.startsWith("\\\\") ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
            }
            var handle = kernel.CreateFile(absolute, WinNT.FILE_READ_ATTRIBUTES,
                    WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE,
                    null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
            if (WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
                throw new IOException("无法查询工作区文件属性");
            }
            try {
                var attributes = new WinBase.FILE_STANDARD_INFO();
                if (!kernel.GetFileInformationByHandleEx(handle, WinBase.FileStandardInfo,
                        attributes.getPointer(), new DWORD(attributes.size()))) {
                    throw new IOException("无法确认工作区文件链接数量");
                }
                attributes.read();
                return attributes.NumberOfLinks;
            } finally {
                kernel.CloseHandle(handle);
            }
        }
    }
    public void verifyContent(Path file) throws IOException {
        if (textual(file)) {
            verifiedPreview(file);
        }
    }

    public byte[] verifiedPreview(Path file) throws IOException {
        byte[] content;
        try (var input = Files.newInputStream(file, NO_LINKS)) {
            content = input.readNBytes(16 * 1024 * 1024 + 1);
        }
        verifyText(content);
        return content;
    }

    void verifyText(byte[] content) throws IOException {
        if (content.length > 16 * 1024 * 1024 || sensitiveImages.contains(new String(content, StandardCharsets.UTF_8))) {
            throw new IOException("工作区内容暂不可预览");
        }
    }

    public static boolean textual(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot >= 0 && TEXT_EXTENSIONS.contains(name.substring(dot + 1));
    }

    String redactText(String value) {
        return sensitiveImages.redact(value);
    }

    List<Entry> entries(Path root, boolean source, boolean vue) throws IOException {
        directory(root);
        List<Entry> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                if (!path.equals(root)) {
                    if (omitted(path)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    checkName(path);
                    directory(path);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                if (!omitted(path)) {
                    String name = checkName(path);
                    Path file = regularFile(root, root.relativize(path));
                    entries.add(new Entry(name, file));
                }
                return FileVisitResult.CONTINUE;
            }

            private boolean omitted(Path path) {
                String name = path.getFileName().toString();
                if (source && name.equals(".git") && path.getParent().equals(root)) {
                    return true;
                }
                return source && ((privateName(name) && !name.equalsIgnoreCase(".git"))
                        || vue && path.getParent().equals(root) && Set.of("dist", "node_modules").contains(name));
            }

            private String checkName(Path path) throws IOException {
                Path relative = root.relativize(path);
                String name = relative.toString().replace(java.io.File.separatorChar, '/');
                if (!allowed(relative) || !names.add(name.toLowerCase(Locale.ROOT))) {
                    throw new IOException("工作区包含私密路径、非规范路径或大小写冲突");
                }
                return name;
            }
        });
        entries.sort((a, b) -> Arrays.compareUnsigned(a.name().getBytes(StandardCharsets.UTF_8),
                b.name().getBytes(StandardCharsets.UTF_8)));
        return List.copyOf(entries);
    }

    List<Entry> verifiedFiles(Path root, boolean source, boolean vue) throws IOException {
        List<Entry> files = entries(root, source, vue);
        for (Entry entry : files) {
            verifyContent(entry.file());
        }
        return files;
    }

    static void requireIndex(List<Entry> files) throws IOException {
        for (Entry entry : files) {
            if (entry.name().equals("index.html") && entry.size() > 0) {
                return;
            }
        }
        throw new IOException("工作区缺少非空的 index.html");
    }

    static String digest(List<Entry> files) throws IOException {
        MessageDigest digest = algorithm("SHA-256");
        for (Entry entry : files) {
            byte[] hash = entry.snapshot() == null
                    ? hashFile(entry.file(), algorithm("SHA-256")) : algorithm("SHA-256").digest(entry.snapshot());
            digest.update((HEX.formatHex(hash) + "\t" + entry.name() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HEX.formatHex(digest.digest());
    }

    static String blob(Path file, String expected) throws IOException {
        MessageDigest digest = algorithm(expected.length() == 40 ? "SHA-1" : "SHA-256");
        digest.update(("blob " + Files.size(file) + "\0").getBytes(StandardCharsets.US_ASCII));
        return HEX.formatHex(hashFile(file, digest));
    }

    private static byte[] hashFile(Path path, MessageDigest digest) throws IOException {
        try (InputStream in = Files.newInputStream(path, NO_LINKS)) {
            byte[] buffer = new byte[16 * 1024];
            for (int read; (read = in.read(buffer)) != -1;) {
                digest.update(buffer, 0, read);
            }
        }
        return digest.digest();
    }

    private static MessageDigest algorithm(String name) {
        try {
            return MessageDigest.getInstance(name);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    record Entry(String name, Path file, byte[] snapshot) {
        Entry(String name, Path file) {
            this(name, file, null);
        }

        long size() throws IOException {
            return snapshot == null ? Files.size(file) : snapshot.length;
        }

        String readText() throws IOException {
            return snapshot == null ? Files.readString(file) : StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(snapshot)).toString();
        }
    }
}
