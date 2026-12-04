package com.zdan.paimengaicodemother.source;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Java 独占的共享源码卷。调用方依次获取应用准入锁、交付锁、源码卷锁、产物锁，
 * 只获取当前操作所需的锁。进入卷锁后，调用方先检查持久状态、仓库身份和执行代次。
 */
public final class SourceWorkspace {

    private static final ConcurrentHashMap<Path, LocalLock> LOCAL_LOCKS = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> HOLDING_LOCK = new ThreadLocal<>();
    private final Path root;

    public SourceWorkspace(Path root) {
        if (!root.isAbsolute()) {
            throw new IllegalArgumentException("源码卷必须是绝对路径");
        }
        this.root = root.normalize();
    }

    @FunctionalInterface
    public interface LockedOperation<T> {
        T run(LockedWorkspace workspace) throws IOException;
    }

    public static void validateImportPath(String name) {
        SourcePaths.relative(name);
    }

    @FunctionalInterface
    public interface ImportCheckpoint {
        void check() throws IOException;
    }

    /**
     * 只在同步回调内使用 LockedWorkspace。会在工作区不存在时同样获取锁。
     * 锁文件在生命周期内保持同一 inode，应用回收和删除不得移动或清理它。
     */
    public <T> T withLock(String appId, LockedOperation<T> operation) throws IOException {
        if (appId == null || !appId.matches("[1-9][0-9]{0,18}") || Long.parseLong(appId) <= 0) {
            throw new IllegalArgumentException("需要有效的应用 ID");
        }
        if (Boolean.TRUE.equals(HOLDING_LOCK.get())) {
            throw new IllegalStateException("源码卷锁不可嵌套");
        }
        if (!root.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            throw new IOException("源码卷需要支持 Unix 链接计数和目录同步的文件系统");
        }
        Path lockFile = root.resolve("locks").resolve(appId + ".lock");
        SourcePaths.directories(lockFile.getParent());
        LocalLock local = LOCAL_LOCKS.compute(lockFile, (path, current) -> {
            LocalLock value = current == null ? new LocalLock() : current;
            value.users++;
            return value;
        });
        try {
            local.lock.lockInterruptibly();
            try {
                try {
                    Files.createFile(lockFile);
                    SourcePaths.syncDirectory(lockFile.getParent());
                } catch (FileAlreadyExistsException existing) {
                    // 同一应用始终复用已有锁文件。
                }
                SourcePaths.singleFile(lockFile);
                try (FileChannel channel = FileChannel.open(lockFile, WRITE, NOFOLLOW_LINKS);
                     FileLock ignored = channel.lock()) {
                    LockedWorkspace workspace = new LockedWorkspace(root.resolve("apps").resolve(appId));
                    HOLDING_LOCK.set(true);
                    try {
                        return operation.run(workspace);
                    } finally {
                        workspace.closed = true;
                        HOLDING_LOCK.remove();
                    }
                }
            } finally {
                local.lock.unlock();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("等待源码卷锁时被中断", interrupted);
        } finally {
            LOCAL_LOCKS.computeIfPresent(lockFile, (path, value) -> --value.users == 0 ? null : value);
        }
    }

    public final class LockedWorkspace {
        private final Path app;
        private final Path active;
        private final Thread owner = Thread.currentThread();
        private boolean closed;

        private LockedWorkspace(Path app) {
            this.app = app;
            this.active = app.resolve("active");
        }

        public boolean exists() throws IOException {
            requireLock();
            if (!appExists() || !SourcePaths.exists(active)) {
                return false;
            }
            SourcePaths.directory(active);
            return true;
        }

        private boolean appExists() throws IOException {
            if (!SourcePaths.exists(app.getParent())) {
                return false;
            }
            SourcePaths.directory(app.getParent());
            if (!SourcePaths.exists(app)) {
                return false;
            }
            SourcePaths.directory(app);
            return true;
        }

        /** 仅用于首次初始化。已有工作区必须与持久记录中的仓库身份一致。 */
        public void initialize(UUID repositoryId) throws IOException {
            requireLock();
            Objects.requireNonNull(repositoryId);
            if (exists()) {
                requireRepository(repositoryId);
                return;
            }
            installCandidate(repositoryId, null, null);
        }

        /** 离线迁移专用：完整候选落盘后才交换目录，不覆盖既有仓库。 */
        public String initializeImported(UUID repositoryId, Instant importedAt, Map<String, byte[]> files,
                                         ImportCheckpoint afterRepository, ImportCheckpoint beforeInstall)
                throws IOException {
            requireLock();
            Objects.requireNonNull(repositoryId);
            if (exists()) {
                String head = verifyInitialImport(repositoryId, importedAt, files);
                // 如果上次在原子安装后、目录同步前中止，先重做同步再允许登记。
                SourcePaths.syncDirectory(app);
                return head;
            }
            SourcePaths.directories(app);
            Path candidate = app.resolve(".migration-candidate-" + repositoryId);
            // 仅接管此持久意图自己的候选；进程被杀后不残留第二份仓库。
            if (SourcePaths.exists(candidate)) {
                SourcePaths.directory(candidate);
                deleteTemporaryTree(candidate);
            }
            SourcePaths.directories(candidate);
            try {
                ManagedGit git = new ManagedGit(candidate);
                git.initialize();
                afterRepository.check();
                Path draft = candidate.resolve("draft");
                for (var entry : files.entrySet()) {
                    Path file = draft.resolve(SourcePaths.relative(entry.getKey()));
                    SourcePaths.directories(file.getParent());
                    SourcePaths.write(file, entry.getValue());
                }
                String head = files.isEmpty() ? null : git.commitInitialImport(git.prepareCommit(),
                        importMessage(repositoryId), importedAt);
                SourcePaths.write(candidate.resolve("repository-id"), repositoryId.toString()
                        .getBytes(StandardCharsets.UTF_8));
                SourcePaths.syncDirectories(candidate);
                beforeInstall.check();
                Files.move(candidate, active, ATOMIC_MOVE);
                SourcePaths.syncDirectory(app);
                return head;
            } finally {
                deleteTemporaryTree(candidate);
            }
        }

        /** 不接受无关引用、额外草稿或同一仓库中不是预期首个导入的提交。 */
        public String verifyInitialImport(UUID repositoryId, Instant importedAt, Map<String, byte[]> files)
                throws IOException {
            requireRepository(repositoryId);
            ManagedGit git = git();
            String head = git.head();
            if (!git.refs("refs/").equals(head == null ? Map.of() : Map.of(ManagedGit.MAIN, head))
                    || files.isEmpty() != (head == null) || !git.draftMatches(head)
                    || !files.keySet().equals(new java.util.HashSet<>(listDraft()))) {
                throw new IOException("源码卷与迁移意图的文件或引用不一致");
            }
            // 普通草稿列举本来会忽略产物；迁移重放不允许受管目录内混入任何此类文件。
            Path draft = draft();
            try (var paths = Files.walk(draft)) {
                for (Path path : (Iterable<Path>) paths.skip(1)::iterator) {
                    try {
                        SourcePaths.relative(draft.relativize(path).toString().replace(java.io.File.separatorChar, '/'));
                    } catch (IllegalArgumentException invalid) {
                        throw new IOException("源码卷含不属于迁移意图的路径");
                    }
                    if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
                        SourcePaths.singleFile(path);
                    }
                }
            }
            for (var entry : files.entrySet()) {
                if (!java.util.Arrays.equals(read(entry.getKey(), entry.getValue().length), entry.getValue())) {
                    throw new IOException("源码卷与迁移意图的文件字节不一致");
                }
            }
            if (head != null) {
                var info = git.commitInfo(head);
                if (!info.parents().isEmpty() || importedAt.getEpochSecond() != info.committedAt().getEpochSecond()
                        || !importMessage(repositoryId).equals(info.message().strip())) {
                    throw new IOException("源码卷首个提交不属于迁移意图");
                }
            }
            return head;
        }

        private String importMessage(UUID repositoryId) {
            return "导入旧应用源码：" + repositoryId;
        }

        public UUID repositoryId() throws IOException {
            requireActiveDirectory();
            return readRepositoryId(active.resolve("repository-id"));
        }

        public void requireRepository(UUID expected) throws IOException {
            if (!repositoryId().equals(expected)) {
                throw new IOException("源码卷仓库身份与持久记录不一致");
            }
        }

        public byte[] read(String name) throws IOException {
            return read(name, Integer.MAX_VALUE);
        }

        public byte[] read(String name, int maxBytes) throws IOException {
            Path file = file(name);
            SourcePaths.checkedDirectories(draft(), file.getParent());
            SourcePaths.singleFile(file);
            try (InputStream input = Files.newInputStream(file, READ, NOFOLLOW_LINKS)) {
                if (Files.size(file) > maxBytes) {
                    throw new IOException("源码文件超出读取限制");
                }
                return input.readAllBytes();
            }
        }

        public void validateFilePath(String name) {
            SourcePaths.relative(name);
        }

        public List<String> listDraft() throws IOException {
            return SourcePaths.files(draft());
        }

        public void write(String name, byte[] contents) throws IOException {
            Path file = file(name);
            SourcePaths.directories(file.getParent());
            SourcePaths.write(file, contents);
        }

        public boolean delete(String name) throws IOException {
            Path file = file(name);
            try {
                SourcePaths.checkedDirectories(draft(), file.getParent());
                SourcePaths.singleFile(file);
            } catch (NoSuchFileException missing) {
                return false;
            }
            Files.delete(file);
            SourcePaths.syncDirectory(file.getParent());
            return true;
        }

        public void pruneEmptyDraftParents(String name) throws IOException {
            Path draft = draft();
            for (Path directory = file(name).getParent(); !directory.equals(draft); directory = directory.getParent()) {
                try {
                    SourcePaths.checkedDirectories(draft, directory);
                    Files.delete(directory);
                    SourcePaths.syncDirectory(directory.getParent());
                } catch (java.nio.file.DirectoryNotEmptyException occupied) {
                    SourcePaths.syncDirectory(directory);
                    return;
                } catch (NoSuchFileException missing) {
                    // 重放已持久删除的空目录时继续检查上一级。
                }
            }
            SourcePaths.syncDirectory(draft);
        }

        /** 目标由 Java 分配，快照完成后可以在锁外打包。 */
        public void copyDraft(Path emptyDestination) throws IOException {
            requireLock();
            Path destination = externalPath(emptyDestination);
            SourcePaths.emptyDirectory(destination);
            Path draft = draft();
            for (String name : listDraft()) {
                Path relative = SourcePaths.relative(name);
                Path target = destination.resolve(relative);
                SourcePaths.directories(target.getParent());
                try (InputStream input = Files.newInputStream(draft.resolve(relative), READ, NOFOLLOW_LINKS)) {
                    Files.copy(input, target);
                }
                SourcePaths.syncFile(target);
            }
            SourcePaths.syncDirectories(destination);
        }

        /** 初始化后尚无提交时返回 null。 */
        public String head() throws IOException {
            return git().head();
        }

        public PreparedCommit prepareCommit() throws IOException {
            return git().prepareCommit();
        }

        public String commit(String message) throws IOException {
            ManagedGit git = git();
            return git.commit(git.prepareCommit(), message);
        }

        public String commit(PreparedCommit expected, String message) throws IOException {
            return commit(expected, message, false);
        }

        public String commit(PreparedCommit expected, String message, boolean allowEmpty) throws IOException {
            ManagedGit git = git();
            if (!git.prepareCommit().equals(expected)) {
                throw new IOException("草稿或受管 Git 分支已变化");
            }
            return git.commit(expected, message, allowEmpty);
        }

        public boolean isClean() throws IOException {
            ManagedGit git = git();
            return git.draftMatches(git.head());
        }

        public boolean containsCommit(String commit) throws IOException {
            return git().reachable(commit);
        }

        public List<Revision> history(int limit) throws IOException {
            return git().history(limit);
        }

        public List<String> listFiles(String commit) throws IOException {
            return gitContaining(commit).files(commit);
        }

        public byte[] readCommit(String commit, String name, int maxBytes) throws IOException {
            return gitContaining(commit).read(commit, name, maxBytes);
        }

        public String commitTree(String commit) throws IOException {
            return gitContaining(commit).tree(commit);
        }

        public Revision commitInfo(String commit) throws IOException {
            return gitContaining(commit).commitInfo(commit);
        }

        public String diffCommits(String from, String to, String path, int maxBytes) throws IOException {
            gitContaining(from);
            return gitContaining(to).diff(from, to, path, maxBytes);
        }

        public String diffDraft(PreparedCommit prepared, int maxBytes) throws IOException {
            return git().diffDraft(prepared, maxBytes);
        }

        public void exportCommit(String commit, Path emptyDestination) throws IOException {
            gitContaining(commit).export(commit, externalPath(emptyDestination));
        }

        /**
         * 持锁登记命名引用后，可在锁外打包。触发回收前要检查 hasBundlePins，
         * 并等待本次 writeBundle 结束后才能释放该组引用。
         */
        public BundlePin pinBundle(UUID attemptId, String head, Map<UUID, String> retainedCommits) throws IOException {
            ManagedGit git = gitContaining(head);
            String prefix = ManagedGit.PINS + Objects.requireNonNull(attemptId) + "/";
            Map<String, String> refs = new TreeMap<>();
            refs.put(prefix + "head", head);
            for (var retained : retainedCommits.entrySet()) {
                gitContaining(retained.getValue());
                refs.put(prefix + "retained/" + Objects.requireNonNull(retained.getKey()), retained.getValue());
            }
            BundleManifest manifest = new BundleManifest(attemptId, head, git.tree(head), refs);
            Map<String, String> existing = git.refs(prefix);
            if (!refs.entrySet().containsAll(existing.entrySet())) {
                throw new IOException("备份尝试已固定不同的 Git 引用");
            }
            refs.keySet().removeAll(existing.keySet());
            if (!refs.isEmpty()) {
                git.pin(refs);
            }
            return new BundlePin(git, manifest);
        }

        public boolean hasBundlePins() throws IOException {
            return !git().refs(ManagedGit.PINS).isEmpty();
        }

        public Map<UUID, String> retainedCommits() throws IOException {
            Map<UUID, String> retained = new TreeMap<>();
            for (var ref : git().refs(ManagedGit.RETAINED).entrySet()) {
                String name = ref.getKey().substring(ManagedGit.RETAINED.length());
                try {
                    UUID id = UUID.fromString(name);
                    if (!id.toString().equals(name)) {
                        throw new IllegalArgumentException();
                    }
                    retained.put(id, ref.getValue());
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("受管 Git 保留引用格式无效", invalid);
                }
            }
            return Map.copyOf(retained);
        }

        public void releaseBundle(BundleManifest manifest) throws IOException {
            ManagedGit git = git();
            Map<String, String> existing = git.refs(manifest.prefix());
            if (!manifest.refs().entrySet().containsAll(existing.entrySet())) {
                throw new IOException("已有备份引用与清单不同");
            }
            if (!existing.isEmpty()) {
                git.release(existing);
            }
        }

        /** 将活跃目录移入本次回收意图的隔离目录。调用方先在同一锁内核对回收代次。 */
        public void isolate(UUID repositoryId, UUID intentId) throws IOException {
            requireLock();
            if (!appExists()) {
                throw new NoSuchFileException("应用没有本地源码工作区");
            }
            Path isolated = isolatedPath(intentId);
            Path receipt = purgeReceipt(intentId);
            if (childExists(receipt)) {
                checkRepositoryId(receipt, repositoryId);
                return;
            }
            if (childExists(isolated)) {
                SourcePaths.directory(isolated);
                checkRepositoryId(isolated.resolve("repository-id"), repositoryId);
                SourcePaths.syncDirectory(isolated.getParent());
                SourcePaths.syncDirectory(app);
                return;
            }
            requireRepository(repositoryId);
            if (hasBundlePins()) {
                throw new IOException("源码工作区仍有正在使用的备份引用");
            }
            SourcePaths.directories(isolated.getParent());
            Files.move(active, isolated, ATOMIC_MOVE);
            SourcePaths.syncDirectory(isolated.getParent());
            SourcePaths.syncDirectory(app);
        }

        /** 只删除该意图的隔离数据，清理收据保留以识别迟到的重试。 */
        public void purgeIsolated(UUID intentId) throws IOException {
            requireLock();
            if (!appExists()) {
                return;
            }
            Path isolated = isolatedPath(intentId);
            if (!childExists(isolated)) {
                if (SourcePaths.exists(isolated.getParent())) {
                    SourcePaths.syncDirectory(isolated.getParent());
                }
                return;
            }
            SourcePaths.directory(isolated);
            List<Path> entries;
            try (var paths = Files.walk(isolated)) {
                entries = paths.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path entry : entries) {
                if (!Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    SourcePaths.singleFile(entry);
                }
            }
            Path marker = isolated.resolve("repository-id");
            Path receipt = purgeReceipt(intentId);
            if (childExists(receipt)) {
                UUID repositoryId = readRepositoryId(receipt);
                if (SourcePaths.exists(marker)) {
                    checkRepositoryId(marker, repositoryId);
                }
            } else {
                UUID repositoryId = readRepositoryId(marker);
                SourcePaths.directories(receipt.getParent());
                SourcePaths.write(receipt, repositoryId.toString().getBytes(StandardCharsets.UTF_8));
            }
            for (Path entry : entries) {
                Files.delete(entry);
            }
            SourcePaths.syncDirectory(isolated.getParent());
        }

        private Path isolatedPath(UUID intentId) {
            return app.resolve("isolated").resolve(Objects.requireNonNull(intentId).toString());
        }

        private Path purgeReceipt(UUID intentId) {
            return app.resolve("isolation-receipts").resolve(intentId.toString());
        }

        private boolean childExists(Path child) throws IOException {
            if (!SourcePaths.exists(child.getParent())) {
                return false;
            }
            SourcePaths.directory(child.getParent());
            return SourcePaths.exists(child);
        }

        /** 在同一卷准备候选，验证通过后一次性安装。 */
        public void restore(UUID repositoryId, Path bundle, BundleManifest manifest) throws IOException {
            requireLock();
            Objects.requireNonNull(repositoryId);
            Objects.requireNonNull(manifest);
            if (exists()) {
                throw new FileAlreadyExistsException("应用已有源码工作区");
            }
            Path input = externalPath(bundle);
            SourcePaths.checkedDirectories(input.getRoot(), input.getParent());
            installCandidate(repositoryId, input, manifest);
        }

        private void installCandidate(UUID repositoryId, Path bundle, BundleManifest manifest) throws IOException {
            SourcePaths.directories(app);
            Path candidate = Files.createTempDirectory(app, ".candidate-");
            try {
                ManagedGit git = new ManagedGit(candidate);
                git.initialize();
                if (bundle != null) {
                    git.restore(bundle, manifest);
                }
                SourcePaths.write(candidate.resolve("repository-id"), repositoryId.toString()
                        .getBytes(StandardCharsets.UTF_8));
                SourcePaths.syncDirectories(candidate);
                Files.move(candidate, active, ATOMIC_MOVE);
                SourcePaths.syncDirectory(app);
            } finally {
                deleteTemporaryTree(candidate);
            }
        }

        private ManagedGit gitContaining(String commit) throws IOException {
            ManagedGit git = git();
            if (!git.reachable(commit)) {
                throw new IOException("提交不可从当前应用的受管引用访问");
            }
            return git;
        }

        private ManagedGit git() throws IOException {
            requireActiveDirectory();
            for (String name : List.of("draft", "git", "scratch", "empty-hooks")) {
                SourcePaths.directory(active.resolve(name));
            }
            return new ManagedGit(active);
        }

        private Path file(String name) throws IOException {
            return draft().resolve(SourcePaths.relative(name));
        }

        private Path draft() throws IOException {
            requireActiveDirectory();
            Path directory = active.resolve("draft");
            SourcePaths.directory(directory);
            return directory;
        }

        private void requireActiveDirectory() throws IOException {
            if (!exists()) {
                throw new NoSuchFileException("应用没有本地源码工作区");
            }
        }

        private void requireLock() {
            if (closed || Thread.currentThread() != owner) {
                throw new IllegalStateException("源码操作必须在持锁回调内同步执行");
            }
        }
    }

    public final class BundlePin {
        private final ManagedGit git;
        private final BundleManifest manifest;

        private BundlePin(ManagedGit git, BundleManifest manifest) {
            this.git = git;
            this.manifest = manifest;
        }

        public BundleManifest manifest() {
            return manifest;
        }

        /** 允许在锁外运行。目标须由 Java 新分配，且在同一次打包期间保持固定引用。 */
        public void writeBundle(Path output) throws IOException {
            Path destination = externalPath(output);
            SourcePaths.checkedDirectories(destination.getRoot(), destination.getParent());
            git.bundle(manifest, destination);
        }
    }

    public record PreparedCommit(String parent, String tree) {
    }

    public record Revision(String commit, String tree, List<String> parents, Instant committedAt, String message) {
    }

    public record BundleManifest(UUID attemptId, String head, String tree, Map<String, String> refs) {

        public BundleManifest {
            Objects.requireNonNull(attemptId);
            ManagedGit.objectId(head);
            ManagedGit.objectId(tree);
            refs = Map.copyOf(refs);
            String prefix = ManagedGit.PINS + attemptId + "/";
            if (!head.equals(refs.get(prefix + "head"))) {
                throw new IllegalArgumentException("备份清单缺少固定 HEAD");
            }
            for (var ref : refs.entrySet()) {
                ManagedGit.objectId(ref.getValue());
                String name = ref.getKey();
                if (!name.equals(prefix + "head")) {
                    String retained = prefix + "retained/";
                    if (!name.startsWith(retained)) {
                        throw new IllegalArgumentException("备份清单包含非法引用");
                    }
                    String id = name.substring(retained.length());
                    if (!UUID.fromString(id).toString().equals(id)) {
                        throw new IllegalArgumentException("备份清单包含非法保留引用");
                    }
                }
            }
        }

        String prefix() {
            return ManagedGit.PINS + attemptId + "/";
        }
    }

    private Path externalPath(Path path) {
        if (!path.isAbsolute() || !path.equals(path.normalize()) || path.equals(path.getRoot())
                || path.startsWith(root.resolve("apps")) || path.startsWith(root.resolve("locks"))) {
            throw new IllegalArgumentException("导入导出路径必须由 Java 在应用活跃目录和锁目录外分配");
        }
        return path;
    }

    private static UUID readRepositoryId(Path marker) throws IOException {
        SourcePaths.singleFile(marker);
        try {
            String id = Files.readString(marker).strip();
            UUID parsed = UUID.fromString(id);
            if (!parsed.toString().equals(id)) {
                throw new IllegalArgumentException();
            }
            return parsed;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("源码卷仓库身份记录无效", invalid);
        }
    }

    private static void checkRepositoryId(Path marker, UUID expected) throws IOException {
        if (!readRepositoryId(marker).equals(expected)) {
            throw new IOException("隔离工作区仓库身份与回收意图不一致");
        }
    }

    static void deleteTemporaryTree(Path temporary) throws IOException {
        if (!SourcePaths.exists(temporary)) {
            return;
        }
        try (var paths = Files.walk(temporary)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static final class LocalLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }
}
