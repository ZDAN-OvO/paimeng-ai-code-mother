package com.zdan.paimengaicodemother.source;

import java.io.IOException;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class ManagedGit {

    static final String MAIN = "refs/heads/main";
    static final String RETAINED = "refs/paimeng/retained/";
    static final String PINS = "refs/paimeng/backups/";
    private static final Pattern OBJECT_ID = Pattern.compile("[0-9a-f]{40}");
    private static final String NO_PARENT = "0".repeat(40);
    private static final long COMMAND_TIMEOUT_SECONDS = 120;
    private static final List<Path> EXECUTABLE_PATH = Arrays.stream(
                    System.getenv().getOrDefault("PATH", "/usr/bin:/bin").split(Pattern.quote(File.pathSeparator)))
            .map(Path::of)
            .filter(Path::isAbsolute)
            .toList();

    private final Path git;
    private final Path draft;
    private final Path scratch;
    private final Path hooks;

    ManagedGit(Path workspace) {
        git = workspace.resolve("git");
        draft = workspace.resolve("draft");
        scratch = workspace.resolve("scratch");
        hooks = workspace.resolve("empty-hooks");
    }

    void initialize() throws IOException {
        SourcePaths.directories(git);
        SourcePaths.directories(draft);
        SourcePaths.directories(scratch);
        SourcePaths.directories(hooks);
        run(null, null, null, "init", "--bare", "--template=", "--initial-branch=main", "--object-format=sha1");
        SourcePaths.syncDirectories(git);
    }

    String head() throws IOException {
        Map<String, String> branches = refs("refs/heads/");
        if (!branches.isEmpty() && !branches.keySet().equals(java.util.Set.of(MAIN))) {
            throw new IOException("受管 Git 仓库包含额外分支");
        }
        return branches.get(MAIN);
    }

    Map<String, String> refs(String prefix) throws IOException {
        Map<String, String> result = new TreeMap<>();
        String output = output("for-each-ref", "--format=%(refname) %(objectname)", prefix);
        for (String line : output.lines().toList()) {
            String[] fields = line.split(" ", 2);
            result.put(fields[0], objectId(fields[1]));
        }
        return result;
    }

    SourceWorkspace.PreparedCommit prepareCommit() throws IOException {
        String parent = head();
        Path index = Files.createTempDirectory(scratch, "stage-");
        try {
            List<String> files = SourcePaths.files(draft);
            if (!files.isEmpty()) {
                byte[] paths = String.join("\n", files).concat("\n").getBytes(StandardCharsets.UTF_8);
                Path input = index.resolve("inputs");
                Files.write(input, paths);
                String hashes = run(input, null, null, "hash-object", "-w", "--no-filters", "--stdin-paths");
                List<String> blobs = hashes.lines().toList();
                if (blobs.size() != files.size()) {
                    throw new IOException("Git 返回的文件内容对象数不一致");
                }
                StringBuilder entries = new StringBuilder();
                for (int i = 0; i < files.size(); i++) {
                    entries.append("100644 ").append(objectId(blobs.get(i))).append('\t').append(files.get(i)).append('\0');
                }
                Files.writeString(input, entries);
                run(input, null, index.resolve("index"), "update-index", "-z", "--index-info");
            }
            String tree = objectId(run(null, null, index.resolve("index"), "write-tree").strip());
            return new SourceWorkspace.PreparedCommit(parent, tree);
        } finally {
            SourceWorkspace.deleteTemporaryTree(index);
        }
    }

    String commit(SourceWorkspace.PreparedCommit prepared, String message) throws IOException {
        return commit(prepared, message, false);
    }

    String commit(SourceWorkspace.PreparedCommit prepared, String message, boolean allowEmpty) throws IOException {
        return commit(prepared, message, allowEmpty, null);
    }

    String commitInitialImport(SourceWorkspace.PreparedCommit prepared, String message, Instant importedAt) throws IOException {
        if (prepared.parent() != null) {
            throw new IOException("导入提交不能包含父提交");
        }
        return commit(prepared, message, false, Objects.requireNonNull(importedAt));
    }

    private String commit(SourceWorkspace.PreparedCommit prepared, String message, boolean allowEmpty,
                          Instant timestamp) throws IOException {
        String parent = head();
        if (!Objects.equals(parent, prepared.parent())) {
            throw new IOException("受管 Git 分支已变化");
        }
        if (!allowEmpty && parent != null && tree(parent).equals(prepared.tree())) {
            return parent;
        }
        if (message == null || message.isBlank() || message.indexOf('\0') >= 0
                || message.getBytes(StandardCharsets.UTF_8).length > 8192) {
            throw new IllegalArgumentException("提交说明必须是非空且不超过 8192 字节的文本");
        }
        Path input = Files.createTempFile(scratch, "message-", ".txt");
        try {
            Files.writeString(input, message);
            List<String> arguments = new ArrayList<>(List.of("commit-tree", objectId(prepared.tree())));
            if (parent != null) {
                arguments.addAll(List.of("-p", parent));
            }
            String commit = objectId(runCommand(input, null, null, 0, timestamp,
                    arguments.toArray(String[]::new)).output().strip());
            syncObjectDirectories();
            output("update-ref", MAIN, commit, parent == null ? NO_PARENT : parent);
            syncRefDirectories();
            return commit;
        } finally {
            Files.deleteIfExists(input);
        }
    }

    private void syncObjectDirectories() throws IOException {
        // 先落盘对象目录，再移动公开分支，避免断电后分支指向丢失的对象。
        Path objects = git.resolve("objects");
        try (var children = Files.newDirectoryStream(objects)) {
            for (Path child : children) {
                if (Files.isDirectory(child, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    SourcePaths.syncDirectory(child);
                }
            }
        }
        SourcePaths.syncDirectory(objects);
    }

    private void syncRefDirectories() throws IOException {
        SourcePaths.syncDirectories(git.resolve("refs"));
        SourcePaths.syncDirectory(git);
    }

    List<SourceWorkspace.Revision> history(int limit) throws IOException {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("历史条数必须在 1 到 1000 之间");
        }
        if (head() == null) {
            return List.of();
        }
        String[] fields = output("log", "-z", "--format=%H%x00%T%x00%P%x00%ct%x00%B", "-n" + limit, MAIN, "--")
                .split("\0", -1);
        if ((fields.length - 1) % 5 != 0 || !fields[fields.length - 1].isEmpty()) {
            throw new IOException("Git 提交历史格式非法");
        }
        List<SourceWorkspace.Revision> revisions = new ArrayList<>();
        for (int i = 0; i < fields.length - 1; i += 5) {
            List<String> parents = fields[i + 2].isEmpty() ? List.of() : List.of(fields[i + 2].split(" "));
            revisions.add(new SourceWorkspace.Revision(objectId(fields[i]), objectId(fields[i + 1]), parents,
                    Instant.ofEpochSecond(Long.parseLong(fields[i + 3])), fields[i + 4]));
        }
        return List.copyOf(revisions);
    }

    SourceWorkspace.Revision commitInfo(String commit) throws IOException {
        String[] parts = output("show", "--no-patch", "--format=%H%x00%T%x00%P%x00%ct%x00%B",
                objectId(commit), "--").split("\0", 5);
        if (parts.length != 5) {
            throw new IOException("Git 提交格式非法");
        }
        return new SourceWorkspace.Revision(objectId(parts[0]), objectId(parts[1]),
                parts[2].isEmpty() ? List.of() : List.of(parts[2].split(" ")),
                Instant.ofEpochSecond(Long.parseLong(parts[3])), parts[4]);
    }

    String diff(String from, String to, String file, int maxBytes) throws IOException {
        if (file != null) {
            SourcePaths.relative(file);
        }
        Path candidate = Files.createTempFile(scratch, "diff-", ".tmp");
        try {
            String[] paths = file == null ? new String[0] : new String[]{file};
            var args = new ArrayList<>(List.of("--literal-pathspecs", "diff", "--no-ext-diff", "--no-textconv",
                    "--no-renames", objectId(from), objectId(to), "--"));
            args.addAll(Arrays.asList(paths));
            run(null, candidate, null, args.toArray(String[]::new));
            return Files.size(candidate) > maxBytes ? null : Files.readString(candidate);
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    String diffDraft(SourceWorkspace.PreparedCommit prepared, int maxBytes) throws IOException {
        // Git SHA-1 空树用于尚无首个提交的草稿。
        String from = prepared.parent() == null ? "4b825dc642cb6eb9a060e54bf8d69288fbee4904" : prepared.parent();
        return diff(from, prepared.tree(), null, maxBytes);
    }

    String tree(String commit) throws IOException {
        return objectId(output("rev-parse", "--verify", objectId(commit) + "^{tree}").strip());
    }

    boolean reachable(String commit) throws IOException {
        objectId(commit);
        if (!"commit".equals(outputAllowMissing("cat-file", "-t", commit).strip())) {
            return false;
        }
        String head = head();
        if (head != null && ancestor(commit, head)) {
            return true;
        }
        for (String retained : refs(RETAINED).values()) {
            if (ancestor(commit, retained)) {
                return true;
            }
        }
        return false;
    }

    private boolean ancestor(String commit, String tip) throws IOException {
        return runCommand(null, null, null, 1, "merge-base", "--is-ancestor", commit, tip).exitCode() == 0;
    }

    List<String> files(String commit) throws IOException {
        return entries(commit).stream().map(Entry::name).toList();
    }

    boolean draftMatches(String head) throws IOException {
        var paths = new HashSet<>(SourcePaths.files(draft));
        if (head == null) {
            return paths.isEmpty();
        }
        var committed = entries(head);
        if (paths.size() != committed.size()) {
            return false;
        }
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM 缺少 Git 对象摘要算法", error);
        }
        var buffer = java.nio.ByteBuffer.allocate(16 * 1024);
        for (Entry entry : committed) {
            if (!paths.contains(entry.name())) {
                return false;
            }
            Path file = draft.resolve(SourcePaths.relative(entry.name()));
            try (var channel = Files.newByteChannel(file, java.nio.file.StandardOpenOption.READ,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                // Git blob 的标识覆盖原始字节，前缀为 blob、空格、十进制字节数和 NUL。
                hash.update(("blob " + channel.size() + "\0").getBytes(StandardCharsets.US_ASCII));
                buffer.clear();
                while (channel.read(buffer) != -1) {
                    hash.update(buffer.flip());
                    buffer.clear();
                }
            }
            if (!entry.blob().equals(HexFormat.of().formatHex(hash.digest()))) {
                return false;
            }
        }
        return true;
    }

    byte[] read(String commit, String path, int maxBytes) throws IOException {
        SourcePaths.relative(path);
        String blob = entries(commit, path).stream().filter(entry -> path.equals(entry.name()))
                .map(Entry::blob).findFirst().orElseThrow(() -> new java.nio.file.NoSuchFileException(path));
        long bytes = Long.parseLong(output("cat-file", "-s", blob).strip());
        if (bytes > maxBytes) {
            throw new IOException("历史源码文件超出读取限制");
        }
        Path candidate = Files.createTempFile(scratch, "blob-", ".tmp");
        try {
            run(null, candidate, null, "cat-file", "blob", blob);
            return Files.readAllBytes(candidate);
        } finally {
            Files.deleteIfExists(candidate);
        }
    }

    void export(String commit, Path destination) throws IOException {
        SourcePaths.emptyDirectory(destination);
        List<Entry> entries = entries(commit);
        for (Entry entry : entries) {
            Path file = destination.resolve(SourcePaths.relative(entry.name()));
            SourcePaths.directories(file.getParent());
            Files.createFile(file);
            run(null, file, null, "cat-file", "blob", entry.blob());
            SourcePaths.syncFile(file);
        }
        SourcePaths.syncDirectories(destination);
    }

    private List<Entry> entries(String commit) throws IOException {
        return entries(commit, null);
    }

    private List<Entry> entries(String commit, String path) throws IOException {
        var arguments = new ArrayList<>(List.of("--literal-pathspecs", "ls-tree", "-r", "-z", "--full-tree",
                objectId(commit), "--"));
        if (path != null) {
            arguments.add(path);
        }
        String output = output(arguments.toArray(String[]::new));
        List<Entry> entries = new ArrayList<>();
        for (String row : output.split("\0")) {
            if (row.isEmpty()) {
                continue;
            }
            int separator = row.indexOf('\t');
            String[] metadata = row.substring(0, separator).split(" ");
            if (metadata.length != 3 || !"100644".equals(metadata[0]) || !"blob".equals(metadata[1])) {
                throw new IOException("Git 树包含非受管文件");
            }
            String name = row.substring(separator + 1);
            SourcePaths.relative(name);
            entries.add(new Entry(name, objectId(metadata[2])));
        }
        return entries;
    }

    void pin(Map<String, String> refs) throws IOException {
        Path input = Files.createTempFile(scratch, "refs-", ".txt");
        try {
            StringBuilder updates = new StringBuilder("start\n");
            for (var ref : refs.entrySet()) {
                updates.append("create ").append(ref.getKey()).append(' ').append(ref.getValue()).append('\n');
            }
            Files.writeString(input, updates.append("prepare\ncommit\n"));
            run(input, null, null, "update-ref", "--stdin");
            syncRefDirectories();
        } finally {
            Files.deleteIfExists(input);
        }
    }

    void release(Map<String, String> refs) throws IOException {
        Path input = Files.createTempFile(scratch, "refs-", ".txt");
        try {
            StringBuilder updates = new StringBuilder("start\n");
            for (var ref : refs.entrySet()) {
                updates.append("delete ").append(ref.getKey()).append(' ').append(ref.getValue()).append('\n');
            }
            Files.writeString(input, updates.append("prepare\ncommit\n"));
            run(input, null, null, "update-ref", "--stdin");
            syncRefDirectories();
        } finally {
            Files.deleteIfExists(input);
        }
    }

    void bundle(SourceWorkspace.BundleManifest manifest, Path output) throws IOException {
        if (!refs(manifest.prefix()).equals(manifest.refs())) {
            throw new IOException("Git 备份引用不匹配");
        }
        Path temporary = Files.createTempFile(output.getParent(), ".paimeng-bundle-", ".tmp");
        try {
            List<String> arguments = new ArrayList<>(List.of("bundle", "create", "--version=2", temporary.toString()));
            arguments.addAll(manifest.refs().keySet());
            run(null, null, null, arguments.toArray(String[]::new));
            if (!bundleHeads(temporary).equals(manifest.refs())) {
                throw new IOException("Git bundle 中的引用不匹配");
            }
            SourcePaths.syncFile(temporary);
            // 同目录原子发布成品，目标已存在时拒绝覆盖。
            Files.createLink(output, temporary);
            Files.delete(temporary);
            SourcePaths.syncDirectory(output.getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void restore(Path bundle, SourceWorkspace.BundleManifest manifest) throws IOException {
        SourcePaths.singleFile(bundle);
        if (!bundleHeads(bundle).equals(manifest.refs())) {
            throw new IOException("Git bundle 引用与恢复清单不一致");
        }
        output("bundle", "verify", bundle.toString());
        Map<String, String> imported = parseBundleHeads(output("bundle", "unbundle", bundle.toString()));
        if (!imported.equals(manifest.refs())) {
            throw new IOException("Git bundle 导入引用与恢复清单不一致");
        }
        Map<String, String> restoredRefs = new TreeMap<>();
        restoredRefs.put(MAIN, manifest.head());
        manifest.refs().forEach((ref, commit) -> {
            if (!ref.equals(manifest.prefix() + "head")) {
                UUID releaseId = UUID.fromString(ref.substring((manifest.prefix() + "retained/").length()));
                restoredRefs.put(RETAINED + releaseId, commit);
            }
        });
        for (String commit : restoredRefs.values()) {
            if (!"commit".equals(output("cat-file", "-t", commit).strip())) {
                throw new IOException("Git bundle 引用必须指向提交");
            }
        }
        syncObjectDirectories();
        pin(restoredRefs);
        output("fsck", "--full", "--strict");
        if (!tree(manifest.head()).equals(manifest.tree())) {
            throw new IOException("Git bundle 恢复树与恢复清单不一致");
        }
        export(manifest.head(), draft);
    }

    private Map<String, String> bundleHeads(Path bundle) throws IOException {
        return parseBundleHeads(output("bundle", "list-heads", bundle.toString()));
    }

    private static Map<String, String> parseBundleHeads(String heads) throws IOException {
        Map<String, String> refs = new TreeMap<>();
        for (String row : heads.lines().toList()) {
            String[] entry = row.split(" ", 2);
            if (entry.length != 2 || refs.put(entry[1], objectId(entry[0])) != null) {
                throw new IOException("Git bundle 引用无效或重复");
            }
        }
        return refs;
    }

    static String objectId(String value) {
        if (value == null || !OBJECT_ID.matcher(value).matches()) {
            throw new IllegalArgumentException("需要完整的 Git SHA-1 对象 ID");
        }
        return value;
    }

    private String output(String... arguments) throws IOException {
        return run(null, null, null, arguments);
    }

    private String outputAllowMissing(String... arguments) throws IOException {
        return runCommand(null, null, null, 128, arguments).output();
    }

    private String run(Path stdin, Path stdout, Path index, String... arguments) throws IOException {
        return runCommand(stdin, stdout, index, 0, arguments).output();
    }

    private CommandResult runCommand(Path stdin, Path stdout, Path index, int allowedFailure, String... arguments)
            throws IOException {
        return runCommand(stdin, stdout, index, allowedFailure, null, arguments);
    }

    private CommandResult runCommand(Path stdin, Path stdout, Path index, int allowedFailure, Instant timestamp,
                                     String... arguments) throws IOException {
        Path captured = stdout == null ? Files.createTempFile(scratch, "stdout-", ".tmp") : stdout;
        try {
            List<String> command = new ArrayList<>(List.of(gitExecutable(), "--no-pager", "--no-replace-objects",
                    "--git-dir=" + git, "-c", "core.hooksPath=" + hooks, "-c", "core.fsync=all",
                    "-c", "core.fsyncMethod=fsync", "-c", "gc.auto=0", "-c", "maintenance.auto=false",
                    "-c", "core.attributesFile=/dev/null", "-c", "core.fsmonitor=false",
                    "-c", "commit.gpgsign=false", "-c", "protocol.allow=never"));
            command.addAll(Arrays.asList(arguments));
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(draft.toFile())
                    .redirectInput((stdin == null ? Path.of("/dev/null") : stdin).toFile())
                    .redirectOutput(captured.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            Map<String, String> environment = builder.environment();
            environment.clear();
            environment.put("PATH", String.join(File.pathSeparator, EXECUTABLE_PATH.stream().map(Path::toString).toList()));
            environment.put("HOME", hooks.toString());
            environment.put("XDG_CONFIG_HOME", hooks.toString());
            environment.putAll(Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_SYSTEM", "/dev/null",
                    "GIT_CONFIG_GLOBAL", "/dev/null", "GIT_TERMINAL_PROMPT", "0", "GIT_ATTR_NOSYSTEM", "1",
                    "GIT_AUTHOR_NAME", "Paimeng", "GIT_AUTHOR_EMAIL", "source@paimeng.invalid",
                    "GIT_COMMITTER_NAME", "Paimeng", "GIT_COMMITTER_EMAIL", "source@paimeng.invalid",
                    "LC_ALL", "C.UTF-8"));
            if (timestamp != null) {
                String date = "@" + timestamp.getEpochSecond() + " +0000";
                environment.put("GIT_AUTHOR_DATE", date);
                environment.put("GIT_COMMITTER_DATE", date);
            }
            if (index != null) {
                environment.put("GIT_INDEX_FILE", index.toString());
            }
            int code = waitFor(builder.start(), arguments[0]);
            if (code != 0 && code != allowedFailure) {
                throw new IOException("受管 Git " + arguments[0] + " 失败，退出码 " + code);
            }
            return new CommandResult(code, stdout == null ? Files.readString(captured) : "");
        } finally {
            if (stdout == null) {
                Files.deleteIfExists(captured);
            }
        }
    }

    private static String gitExecutable() throws IOException {
        return EXECUTABLE_PATH.stream().map(directory -> directory.resolve("git"))
                .filter(file -> Files.isRegularFile(file) && Files.isExecutable(file))
                .findFirst()
                .orElseThrow(() -> new IOException("系统可执行路径中未找到 Git"))
                .toString();
    }

    private static int waitFor(Process process, String operation) throws IOException {
        try {
            if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("受管 Git " + operation + " 超时");
            }
            return process.exitValue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("受管 Git 操作被中断", interrupted);
        } finally {
            if (process.isAlive()) {
                List<ProcessHandle> descendants = process.descendants().toList();
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.onExit().join();
                descendants.forEach(descendant -> descendant.onExit().join());
            }
        }
    }

    private record Entry(String name, String blob) {
    }

    private record CommandResult(int exitCode, String output) {
    }
}
