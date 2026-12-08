package com.zdan.paimengaicodemother.task;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

final class WorkspaceGit {
    private static final LinkOption NO_LINKS = LinkOption.NOFOLLOW_LINKS;
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");
    private static final Set<String> REPO_CONFIG = Set.of("core.repositoryformatversion", "core.filemode",
            "core.bare", "core.logallrefupdates", "core.symlinks", "core.ignorecase", "core.autocrlf",
            "core.eol", "core.safecrlf", "core.hookspath", "core.fsmonitor", "core.untrackedcache",
            "user.name", "user.email", "extensions.objectformat");

    private WorkspaceGit() { }

    static State inspect(Path root, boolean status) throws IOException {
        if (Files.notExists(root, NO_LINKS)) {
            return State.uninitialized();
        }
        WorkspaceFiles.directory(root);
        Path git = root.resolve(".git");
        if (Files.notExists(git, NO_LINKS)) {
            return State.uninitialized();
        }
        WorkspaceFiles.directory(git);
        verifyMetadata(git);
        var config = run(root, "config", "--file", git.resolve("config").toString(), "--no-includes", "--name-only",
                "--null", "--list").required();
        for (String name : config.split("\u0000")) {
            if (!name.isEmpty() && !REPO_CONFIG.contains(name)) {
                throw new IOException("Git 仓库配置包含未启用的项目");
            }
        }
        String symbolicHead = run(root, "symbolic-ref", "--quiet", "HEAD").required().strip();
        if (!symbolicHead.equals("refs/heads/main") && !symbolicHead.equals("refs/heads/master")) {
            throw new IOException("Git 工作区未处于主分支");
        }
        var tree = run(root, "rev-parse", "--verify", "HEAD^{tree}");
        if (tree.exitCode() != 0) {
            if (run(root, "show-ref", "--verify", "--quiet", symbolicHead).exitCode() == 1) {
                return new State("ready", null, null, null, status ? hasChanges(root, null) : null,
                        status ? stashes(root) : null);
            }
            throw new IOException("无法读取 Git 源码树");
        }
        String treeOid = tree.required().strip();
        String commit = run(root, "show", "-s", "--no-show-signature", "--format=%h%x00%s", "HEAD", "--").required();
        int delimiter = commit.indexOf(0);
        if (!SHA.matcher(treeOid).matches() || delimiter <= 0) {
            throw new IOException("Git 提交记录无效");
        }
        if (!status) {
            return new State("ready", commit.substring(0, delimiter), commit.substring(delimiter + 1).strip(),
                    treeOid, null, null);
        }
        return new State("ready", commit.substring(0, delimiter), commit.substring(delimiter + 1).strip(), treeOid,
                hasChanges(root, treeOid), stashes(root));
    }

    private static boolean hasChanges(Path root, String treeOid) throws IOException {
        String index = run(root, "ls-files", "--stage", "-z").required();
        if (treeOid == null) {
            if (!index.isEmpty()) {
                return true;
            }
        } else {
            var staged = run(root, "diff-index", "--cached", "--quiet", "--no-ext-diff", "--no-textconv", treeOid, "--");
            if (staged.exitCode() == 1) {
                return true;
            }
            staged.required();
        }
        // 与 Agent 使用相同的原始内容和文件模式，跳过 .gitattributes 的换行转换。
        for (String record : index.split("\u0000")) {
            if (record.isEmpty()) {
                continue;
            }
            int tab = record.indexOf('\t');
            if (tab < 0) {
                throw new IOException("Git 索引格式无效");
            }
            String[] fields = record.substring(0, tab).split(" ");
            Path relative = Path.of(record.substring(tab + 1));
            if (fields.length != 3 || !Set.of("100644", "100755").contains(fields[0])
                    || !SHA.matcher(fields[1]).matches() || !"0".equals(fields[2])
                    || !WorkspaceFiles.allowed(relative)) {
                throw new IOException("Git 索引包含不支持的条目");
            }
            if (Files.notExists(root.resolve(relative), NO_LINKS)) {
                return true;
            }
            Path file = WorkspaceFiles.regularFile(root, relative);
            boolean executable = Files.getFileStore(file).supportsFileAttributeView("posix")
                    && Files.getPosixFilePermissions(file, NO_LINKS)
                    .contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            if (!(executable ? "100755" : "100644").equals(fields[0])
                    || !fields[1].equals(WorkspaceFiles.blob(file, fields[1]))) {
                return true;
            }
        }
        return !run(root, "ls-files", "--others", "--exclude-standard", "-z").required().isEmpty();
    }

    private static int stashes(Path root) throws IOException {
        return Math.toIntExact(run(root, "for-each-ref", "--format=%(refname)", "refs/paimeng/stashes/")
                .required().lines().count());
    }

    static String chatState(Path root) throws IOException {
        State state = inspect(root, false);
        if (Files.notExists(root.resolve(".git"), NO_LINKS)) {
            return "uninitialized";
        }
        String refs = run(root, "for-each-ref", "--format=%(refname) %(objectname)").required();
        String index = run(root, "ls-files", "--stage", "-z").required();
        return state.repositoryState() + "\n" + refs + "\n" + index;
    }

    static List<WorkspaceFiles.Entry> trackedFiles(Path root, String treeOid, WorkspaceFiles files,
                                                  boolean requireWorktree) throws IOException {
        return trackedFiles(root, root, treeOid, files, requireWorktree);
    }

    static List<WorkspaceFiles.Entry> trackedFiles(Path root, Path contentRoot, String treeOid, WorkspaceFiles files,
                                                   boolean requireWorktree) throws IOException {
        if (treeOid == null || !SHA.matcher(treeOid).matches()) {
            throw new IOException("缺少已验证的 Git 源码树");
        }
        List<WorkspaceFiles.Entry> result = new ArrayList<>();
        Set<String> aliases = new HashSet<>();
        String output = run(root, "ls-tree", "-r", "-z", "--full-tree", treeOid).required();
        for (String record : output.split("\u0000")) {
            if (record.isEmpty()) {
                continue;
            }
            int tab = record.indexOf('\t');
            if (tab < 0) {
                throw new IOException("Git 文件清单格式无效");
            }
            String[] fields = record.substring(0, tab).split(" ");
            String name = record.substring(tab + 1);
            if (fields.length != 3 || !Set.of("100644", "100755").contains(fields[0]) || !"blob".equals(fields[1])
                    || !SHA.matcher(fields[2]).matches()
                    || Arrays.stream(name.split("/", -1)).anyMatch(part -> !WorkspaceFiles.canonicalName(part)
                        || WorkspaceFiles.privateName(part))
                    || !aliases.add(name.toLowerCase(Locale.ROOT))) {
                throw new IOException("Git 源码树包含无效文件或私密路径");
            }
            Path file = contentRoot.resolve(name);
            try {
                file = WorkspaceFiles.regularFile(contentRoot, Path.of(name));
                if (!fields[2].equals(WorkspaceFiles.blob(file, fields[2]))) {
                    throw new IOException("工作区文件与已验证的 Git 文件内容不一致");
                }
                files.verifyContent(file);
                result.add(new WorkspaceFiles.Entry(name, file));
            } catch (IOException difference) {
                if (requireWorktree) {
                    throw difference;
                }
                // 已验证提交独立于后续恢复的草稿，只为素材读取需要的文本。
                byte[] snapshot = WorkspaceFiles.textual(file)
                        ? run(root, "cat-file", "blob", fields[2]).requiredBytes() : new byte[0];
                if (WorkspaceFiles.textual(file)) {
                    files.verifyText(snapshot);
                }
                result.add(new WorkspaceFiles.Entry(name, file, snapshot));
            }
        }
        result.sort((a, b) -> Arrays.compareUnsigned(a.name().getBytes(StandardCharsets.UTF_8),
                b.name().getBytes(StandardCharsets.UTF_8)));
        WorkspaceFiles.requireIndex(result);
        return List.copyOf(result);
    }

    static boolean matchesVueSources(Path root, String treeOid, WorkspaceFiles files) throws IOException {
        var actual = files.entries(root, true, true);
        var output = run(root, "ls-tree", "-r", "-z", "--full-tree", treeOid).required();
        var expected = new java.util.HashMap<String, String>();
        for (String record : output.split("\u0000")) {
            if (!record.isEmpty()) {
                int tab = record.indexOf('\t');
                if (tab < 0) {
                    return false;
                }
                expected.put(record.substring(tab + 1), record.substring(0, tab));
            }
        }
        if (actual.size() != expected.size()) {
            return false;
        }
        for (var entry : actual) {
            String value = expected.get(entry.name());
            if (value == null) {
                return false;
            }
            String[] fields = value.split(" ");
            if (fields.length != 3 || !"blob".equals(fields[1]) || !SHA.matcher(fields[2]).matches()) {
                return false;
            }
            boolean executable = Files.getFileStore(entry.file()).supportsFileAttributeView("posix")
                    && Files.getPosixFilePermissions(entry.file(), NO_LINKS)
                    .contains(java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            if (!(executable ? "100755" : "100644").equals(fields[0])
                    || !fields[2].equals(WorkspaceFiles.blob(entry.file(), fields[2]))) {
                return false;
            }
        }
        return true;
    }

    private static void verifyMetadata(Path git) throws IOException {
        // 只读普通内置仓库，阻止工作树指针、重定向和可引用外部对象的配置。
        try (var paths = Files.walk(git)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (Files.isDirectory(path, NO_LINKS)) {
                    WorkspaceFiles.directory(path);
                } else if (!Files.isRegularFile(path, NO_LINKS)
                        || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
                    throw new IOException("Git 元数据包含链接或非普通文件");
                } else {
                    WorkspaceFiles.requireSingleLink(path);
                }
            }
        }
        for (String name : List.of("commondir", "config.worktree", "objects/info/alternates",
                "objects/info/http-alternates", "info/grafts", "shallow")) {
            if (!Files.notExists(git.resolve(name), NO_LINKS)) {
                throw new IOException("Git 仓库包含工作区以外的引用");
            }
        }
    }

    private static CommandResult run(Path root, String... args) throws IOException {
        String nullDevice = java.io.File.separatorChar == '\\' ? "NUL" : "/dev/null";
        List<String> command = new ArrayList<>(List.of("git", "--no-pager", "--no-replace-objects",
                "--git-dir=" + root.resolve(".git"), "--work-tree=" + root,
                "-c", "safe.directory=" + root.toString().replace('\\', '/'),
                "-c", "core.fsmonitor=false", "-c", "core.hooksPath=" + nullDevice,
                "-c", "core.untrackedCache=false", "-c", "diff.external="));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.toUpperCase(Locale.ROOT).startsWith("GIT_"));
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", nullDevice);
        env.put("GIT_OPTIONAL_LOCKS", "0");
        env.put("GIT_TERMINAL_PROMPT", "0");
        Process process = builder.start();
        var output = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                byte[] bytes = stream.readNBytes(16 * 1024 * 1024 + 1);
                if (bytes.length > 16 * 1024 * 1024) {
                    throw new IOException("Git 输出超出读取上限");
                }
                return bytes;
            }
        });
        Thread.startVirtualThread(output);
        try {
            process.getOutputStream().close();
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                throw new IOException("Git 状态读取超时");
            }
            return new CommandResult(process.exitValue(), output.get());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Git 状态读取中断", interrupted);
        } catch (ExecutionException error) {
            throw new IOException("Git 输出无法读取", error);
        } finally {
            process.destroyForcibly();
        }
    }

    private record CommandResult(int exitCode, byte[] output) {
        byte[] requiredBytes() throws IOException {
            if (exitCode != 0) {
                throw new IOException("Git 状态读取失败");
            }
            return output;
        }

        String required() throws IOException {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(requiredBytes())).toString();
        }
    }

    record State(String repositoryState, String shortHash, String message, String treeOid,
                 Boolean dirty, Integer stashCount) {
        State withChanges() {
            return new State(repositoryState, shortHash, message, treeOid, true, stashCount);
        }

        static State uninitialized() {
            return new State("uninitialized", null, null, null, null, null);
        }

        static State unknown() {
            return new State("unknown", null, null, null, null, null);
        }
    }
}
