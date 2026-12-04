package com.zdan.paimengaicodemother.source.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.guard.SourceContentGuard;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.Objects;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

/** 只读旧卷。所有正式路径由应用类型和 ID 或数据库已登记部署键推导。 */
final class LegacySourceFiles {
    private static final Set<String> VUE_GENERATED = Set.of("node_modules", "dist", ".cache", ".vite");
    private static final int MAX_MANIFEST_BYTES = 32 * 1024 * 1024;
    private static final int MAX_SOURCE_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ARTIFACT_FILE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_TREE_BYTES = 64L * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final int MAX_DEPTH = 32;
    private static final Pattern C1_CONTROL = Pattern.compile("[\\x80-\\x9f]");
    private static final Pattern NPM_CREDENTIAL = Pattern.compile("\\b_auth(?:Token)?\\s*=", Pattern.CASE_INSENSITIVE);
    private static final String LOCK = "package-lock.json";
    static final String NODE_IMAGE = "node:22.22.0-bookworm-slim@sha256:dd9d21971ec4395903fa6143c2b9267d048ae01ca6d3ea96f16cb30df6187d94";

    private final SourceContentGuard guard;
    private final ObjectMapper json;

    LegacySourceFiles(SourceContentGuard guard, ObjectMapper json) {
        this.guard = guard;
        this.json = json;
    }

    Tree readTree(Path path, TreeKind kind, boolean keepBytes) throws IOException {
        var hashes = new TreeMap<String, String>();
        var contents = new TreeMap<String, byte[]>();
        var budget = new Budget();
        if (directoryExists(path)) {
            collect(path, path, kind, hashes, keepBytes ? contents : null, budget, 0);
        }
        return new Tree(hashes, contents);
    }

    private void collect(Path root, Path directory, TreeKind kind, Map<String, String> hashes,
                         Map<String, byte[]> contents, Budget budget, int depth) throws IOException {
        require(depth <= MAX_DEPTH, "旧目录层数超限");
        try (var entries = Files.newDirectoryStream(directory)) {
            for (Path child : entries) {
                var attributes = Files.readAttributes(child, BasicFileAttributes.class, NOFOLLOW_LINKS);
                require(!attributes.isSymbolicLink(), "旧目录存在链接");
                if (attributes.isDirectory()) {
                    require(child.toRealPath().equals(child), "旧目录存在重定向");
                    if (kind == TreeKind.VUE_SOURCE && VUE_GENERATED.contains(child.getFileName().toString().toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                }
                require(++budget.entries <= MAX_ENTRIES, "旧目录文件数超限");
                String name = root.relativize(child).toString().replace(java.io.File.separatorChar, '/');
                checkPath(name);
                require(root.resolve(name).equals(child), "旧目录路径不能无损读取");
                if (attributes.isDirectory()) {
                    collect(root, child, kind, hashes, contents, budget, depth + 1);
                } else {
                    int limit = kind == TreeKind.DELIVERY ? MAX_ARTIFACT_FILE_BYTES : MAX_SOURCE_FILE_BYTES;
                    byte[] bytes = readSingle(child, limit);
                    require((budget.bytes += bytes.length) <= MAX_TREE_BYTES, "旧目录总字节数超限");
                    checkContent(bytes);
                    hashes.put(name, sha256(bytes));
                    if (contents != null) {
                        contents.put(name, bytes);
                    }
                }
            }
        }
    }

    Input verifiedVue(Path evidenceRoot, long appId, Tree source) throws IOException {
        Path evidence = evidenceRoot.resolve(Long.toString(appId));
        require(directoryExists(evidence), "缺少 Vue 固定构建验收目录");
        JsonNode manifest = json.readTree(readSingle(evidence.resolve("manifest.json")));
        require(manifest != null && manifest.isObject() && manifest.path("version").isIntegralNumber()
                && manifest.path("version").intValue() == 1 && manifest.path("version").canConvertToInt()
                && manifest.path("appId").isTextual() && Long.toString(appId).equals(manifest.path("appId").textValue())
                && NODE_IMAGE.equals(manifest.path("image").textValue()), "Vue 验收清单的版本、应用或固定镜像不匹配");
        require(source.hashes().equals(readHashes(manifest.path("sourceFiles"))), "Vue 原源码已变更，需重新验收");
        require(source.hashes().containsKey("package.json"), "Vue 正式源码缺少 package.json");
        byte[] lock = readSingle(evidence.resolve(LOCK), MAX_SOURCE_FILE_BYTES);
        checkContent(lock);
        String lockSha = sha256(lock);
        require(lockSha.equals(manifest.path("lockSha256").textValue()), "Vue 验收锁文件摘要不符");
        JsonNode lockJson = json.readTree(lock);
        require(lockJson != null && lockJson.isObject() && lockJson.path("lockfileVersion").isIntegralNumber()
                && lockJson.path("packages").isObject(), "Vue 验收锁文件格式无效");
        var expectedInput = new TreeMap<>(source.hashes());
        expectedInput.put(LOCK, lockSha);
        require(expectedInput.equals(readHashes(manifest.path("buildInputFiles"))), "Vue 固定构建输入不是原源码和派生锁文件");
        String index = readHashes(manifest.path("buildArtifactFiles")).get("index.html");
        require(index != null && !sha256(new byte[0]).equals(index), "Vue 验收缺少可用构建记录");
        var contents = new TreeMap<>(source.contents());
        contents.put(LOCK, lock);
        return new Input(expectedInput, contents, sha256(json.writeValueAsBytes(manifest)));
    }

    private Map<String, String> readHashes(JsonNode map) throws IOException {
        require(map.isObject() && map.size() <= MAX_ENTRIES, "Vue 文件清单无效");
        var result = new TreeMap<String, String>();
        var entries = map.fields();
        while (entries.hasNext()) {
            var entry = entries.next();
            checkPath(entry.getKey());
            String hash = entry.getValue().textValue();
            require(hash != null && hash.matches("[0-9a-f]{64}"), "Vue 文件摘要无效");
            result.put(entry.getKey(), hash);
        }
        return result;
    }

    void checkPath(String relative) throws IOException {
        try {
            SourceWorkspace.validateImportPath(relative);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("旧目录含非法或受平台保护的路径");
        }
        require(!C1_CONTROL.matcher(relative).find(), "旧目录含非法或受平台保护的路径");
        checkContent(relative.getBytes(StandardCharsets.UTF_8));
    }

    private void checkContent(byte[] bytes) throws IOException {
        require(guard.check(bytes).isEmpty() && !NPM_CREDENTIAL.matcher(new String(bytes, StandardCharsets.UTF_8)).find(),
                "旧源码或交付包含凭据或私有签名");
    }

    static boolean hasStagingEntries(Path directory) throws IOException {
        if (!directoryExists(directory)) {
            return false;
        }
        try (var entries = Files.newDirectoryStream(directory)) {
            return entries.iterator().hasNext();
        }
    }

    static boolean directoryExists(Path path) throws IOException {
        require(path.isAbsolute() && path.equals(path.normalize()), "迁移需要规范的绝对路径");
        Path current = path.getRoot();
        try {
            for (Path segment : path) {
                current = current.resolve(segment);
                require(Files.readAttributes(current, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory(),
                        "旧工作区目录不是直接目录或存在链接");
            }
            require(path.toRealPath().equals(path), "旧工作区目录存在重定向");
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    static byte[] readSingle(Path file) throws IOException {
        return readSingle(file, MAX_MANIFEST_BYTES);
    }

    private static byte[] readSingle(Path file, int maxBytes) throws IOException {
        require(directoryExists(file.getParent()), "缺少输入文件所在目录");
        var attributes = singleFileAttributes(file);
        require(attributes.size() <= maxBytes, "迁移文件字节数超限");
        try (var input = Files.newInputStream(file, READ, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maxBytes + 1);
            var after = singleFileAttributes(file);
            require(bytes.length <= maxBytes && bytes.length == attributes.size()
                    && attributes.size() == after.size() && Objects.equals(attributes.fileKey(), after.fileKey())
                    && attributes.lastModifiedTime().equals(after.lastModifiedTime()), "迁移文件读取期间变更");
            return bytes;
        }
    }

    private static BasicFileAttributes singleFileAttributes(Path file) throws IOException {
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        require(attributes.isRegularFile() && ((Number) Files.getAttribute(file, "unix:nlink", NOFOLLOW_LINKS)).intValue() == 1
                && file.toRealPath().equals(file), "迁移只读取单链接普通文件");
        return attributes;
    }

    static boolean usableIndex(Tree tree) {
        String index = tree.hashes().get("index.html");
        return index != null && !index.equals(sha256(new byte[0]));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
        }
    }

    static void require(boolean condition, String detail) throws IOException {
        if (!condition) {
            throw new IOException(detail);
        }
    }

    enum TreeKind { STATIC_SOURCE, VUE_SOURCE, DELIVERY }

    record Tree(Map<String, String> hashes, Map<String, byte[]> contents) { }

    record Input(Map<String, String> hashes, Map<String, byte[]> contents, String evidenceFingerprint) { }

    private static final class Budget {
        long bytes;
        int entries;
    }
}
