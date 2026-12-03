package com.zdan.paimengaicodemother.source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs(OS.LINUX)
class SourceWorkspaceTest {

    @TempDir
    Path tempDir;

    @Test
    void durableDraftWriteAndSnapshotApplyTheSamePathRules() throws IOException {
        Path root = tempDir.resolve("source");
        SourceWorkspace source = new SourceWorkspace(root);
        UUID repositoryId = UUID.randomUUID();
        Path snapshot = Files.createDirectory(tempDir.resolve("snapshot"));
        source.withLock("1", workspace -> {
            workspace.initialize(repositoryId);
            workspace.initialize(repositoryId);
            assertThrows(IOException.class, () -> workspace.initialize(UUID.randomUUID()));
            assertNull(workspace.head());
            assertThrows(IllegalArgumentException.class, () -> workspace.write("../outside", bytes("escape")));
            assertThrows(IllegalArgumentException.class, () -> workspace.write(".GIT/hooks/post-commit", bytes("escape")));
            assertThrows(IllegalArgumentException.class, () -> workspace.write("src/../../outside", bytes("escape")));
            assertThrows(IllegalArgumentException.class, () -> workspace.write(".env.local", bytes("secret")));
            assertThrows(IllegalArgumentException.class, () -> workspace.write("node_modules/pkg.js", bytes("artifact")));

            byte[] content = {0, 1, 127, -1};
            workspace.write("docs/页面.bin", bytes("first"));
            workspace.write("docs/页面.bin", content);
            workspace.write("old.txt", bytes("old"));
            assertTrue(workspace.delete("old.txt"));
            assertFalse(workspace.delete("old.txt"));
            assertFalse(workspace.delete("other/missing.txt"));
            assertArrayEquals(content, workspace.read("docs/页面.bin"));
            assertEquals(List.of("docs/页面.bin"), workspace.listDraft());
            workspace.copyDraft(snapshot);
            return null;
        });
        assertArrayEquals(new byte[]{0, 1, 127, -1}, Files.readAllBytes(snapshot.resolve("docs/页面.bin")));

        Path draft = root.resolve("apps/1/active/draft");
        Path external = Files.writeString(tempDir.resolve("external"), "synthetic external file");
        Files.createDirectory(draft.resolve("dist"));
        Files.createSymbolicLink(draft.resolve("dist/ignored-link"), external);
        Files.createSymbolicLink(draft.resolve("outside.txt"), external);
        source.withLock("1", workspace -> {
            assertThrows(IOException.class, () -> workspace.read("outside.txt"));
            assertThrows(IOException.class, () -> workspace.write("outside.txt", bytes("escape")));
            assertThrows(IOException.class, () -> workspace.listDraft());
            return null;
        });
        Files.delete(draft.resolve("outside.txt"));
        Files.createLink(draft.resolve("hard.txt"), external);
        source.withLock("1", workspace -> {
            assertThrows(IOException.class, () -> workspace.read("hard.txt"));
            assertThrows(IOException.class, () -> workspace.delete("hard.txt"));
            assertThrows(IOException.class, () -> workspace.prepareCommit());
            return null;
        });
        assertEquals("synthetic external file", Files.readString(external));
    }

    @Test
    void checkingDraftChangesDoesNotCreateGitObjects() throws IOException {
        Path root = tempDir.resolve("source");
        SourceWorkspace source = new SourceWorkspace(root);
        source.withLock("1", workspace -> {
            workspace.initialize(UUID.randomUUID());
            assertTrue(workspace.isClean());
            workspace.write("素材/image.bin", new byte[]{0, 1, -1});
            workspace.commit("测试二进制文件");
            assertTrue(workspace.isClean());
            workspace.write("素材/image.bin", new byte[]{0, 2, -1});
            Path git = root.resolve("apps/1/active/git");
            List<Path> before;
            try (var paths = Files.walk(git)) {
                before = paths.sorted().toList();
            }
            assertFalse(workspace.isClean());
            try (var paths = Files.walk(git)) {
                assertEquals(before, paths.sorted().toList());
            }
            return null;
        });
    }

    @Test
    void rawGitHistoryAndExportUseTheSelectedCommit() throws IOException {
        SourceWorkspace source = new SourceWorkspace(tempDir.resolve("source"));
        Path output = Files.createDirectory(tempDir.resolve("build"));
        source.withLock("1", workspace -> {
            workspace.initialize(UUID.randomUUID());
            workspace.write(".gitignore", bytes("*.txt\n"));
            workspace.write(".gitattributes", bytes("alpha.txt export-ignore text eol=lf filter=synthetic\n"));
            workspace.write("alpha.txt", bytes("old\r\n"));
            workspace.write("package-lock.json", bytes("{}\n"));
            assertTrue(workspace.history(10).isEmpty());
            assertFalse(workspace.isClean());
            SourceWorkspace.PreparedCommit prepared = workspace.prepareCommit();
            String first = workspace.commit(prepared, "首轮提交");
            assertTrue(workspace.isClean());
            assertEquals(first, workspace.commit("无内容变化"));
            assertThrows(IllegalArgumentException.class, () -> workspace.exportCommit("HEAD", output));

            workspace.delete("alpha.txt");
            workspace.write("-later.txt", bytes("new"));
            assertFalse(workspace.isClean());
            assertThrows(IOException.class, () -> workspace.commit(prepared, "过期草稿"));
            String second = workspace.commit("第二轮");
            assertNotEquals(first, second);
            assertTrue(workspace.isClean());
            assertEquals(List.of(second, first), workspace.history(10).stream()
                    .map(SourceWorkspace.Revision::commit).toList());
            assertEquals(List.of(first), workspace.history(1).getFirst().parents());
            assertEquals("首轮提交", workspace.history(2).getLast().message().strip());
            assertEquals(List.of(".gitattributes", ".gitignore", "alpha.txt", "package-lock.json"),
                    workspace.listFiles(first));
            workspace.exportCommit(first, output);
            assertThrows(IOException.class, () -> workspace.exportCommit(second, output));
            return null;
        });
        assertArrayEquals(bytes("old\r\n"), Files.readAllBytes(output.resolve("alpha.txt")));
        assertFalse(Files.exists(output.resolve("-later.txt")));
        assertFalse(Files.exists(output.resolve(".git")));
    }

    @Test
    void fullBundleRestoresTwoRevisionsAndRejectsAMismatchedManifest() throws IOException {
        SourceWorkspace source = new SourceWorkspace(tempDir.resolve("source"));
        Path bundle = tempDir.resolve("full.bundle");
        UUID repositoryId = UUID.randomUUID();
        UUID releaseId = UUID.randomUUID();
        SourceWorkspace.BundlePin pin = source.withLock("1", workspace -> {
            workspace.initialize(repositoryId);
            workspace.write("app.txt", bytes("one"));
            String first = workspace.commit("第一版");
            workspace.write("app.txt", bytes("two"));
            String second = workspace.commit("第二版");
            UUID attemptId = UUID.randomUUID();
            Map<UUID, String> retained = Map.of(releaseId, first);
            SourceWorkspace.BundlePin backup = workspace.pinBundle(attemptId, second, retained);
            assertTrue(workspace.hasBundlePins());
            assertEquals(backup.manifest(), workspace.pinBundle(attemptId, second, retained).manifest());
            assertThrows(IOException.class, () -> workspace.pinBundle(attemptId, first, retained));
            workspace.write("app.txt", bytes("uncommitted"));
            return backup;
        });
        pin.writeBundle(bundle);
        assertThrows(IOException.class, () -> pin.writeBundle(bundle));
        SourceWorkspace.BundleManifest manifest = pin.manifest();
        SourceWorkspace.BundleManifest wrongTree = new SourceWorkspace.BundleManifest(
                manifest.attemptId(), manifest.head(), "a".repeat(40), manifest.refs());

        source.withLock("2", workspace -> {
            assertThrows(IOException.class, () -> workspace.restore(repositoryId, bundle, wrongTree));
            assertFalse(workspace.exists());
            workspace.restore(repositoryId, bundle, manifest);
            assertEquals(repositoryId, workspace.repositoryId());
            assertEquals(manifest.head(), workspace.head());
            assertEquals(manifest.tree(), workspace.history(1).getFirst().tree());
            assertEquals(2, workspace.history(10).size());
            assertEquals(Map.of(releaseId, workspace.history(10).getLast().commit()), workspace.retainedCommits());
            assertEquals("two", new String(workspace.read("app.txt"), StandardCharsets.UTF_8));
            assertTrue(workspace.isClean());
            assertFalse(workspace.hasBundlePins());
            assertThrows(IOException.class, () -> workspace.restore(repositoryId, bundle, manifest));
            return null;
        });

        source.withLock("1", workspace -> {
            workspace.releaseBundle(manifest);
            workspace.releaseBundle(manifest);
            assertFalse(workspace.hasBundlePins());
            return null;
        });
    }

    @Test
    void isolationAndPurgeAreScopedToOneIntentAndRejectLinks() throws IOException {
        Path root = tempDir.resolve("source");
        SourceWorkspace source = new SourceWorkspace(root);
        UUID repository = UUID.randomUUID();
        UUID intent = UUID.randomUUID();
        Path isolated = root.resolve("apps/1/isolated").resolve(intent.toString());
        Path outside = Files.writeString(tempDir.resolve("outside.txt"), "outside");
        source.withLock("1", workspace -> {
            workspace.initialize(repository);
            workspace.write("app.txt", bytes("old workspace"));
            String head = workspace.commit("旧工作区");
            SourceWorkspace.BundlePin pin = workspace.pinBundle(UUID.randomUUID(), head, Map.of());
            assertThrows(IOException.class, () -> workspace.isolate(repository, intent));
            workspace.releaseBundle(pin.manifest());
            assertThrows(IOException.class, () -> workspace.isolate(UUID.randomUUID(), intent));
            workspace.isolate(repository, intent);
            assertFalse(workspace.exists());
            workspace.isolate(repository, intent);
            workspace.purgeIsolated(UUID.randomUUID());
            assertTrue(Files.exists(isolated.resolve("draft/app.txt")));

            Path escape = Files.createSymbolicLink(isolated.resolve("draft/escape.txt"), outside);
            assertThrows(IOException.class, () -> workspace.purgeIsolated(intent));
            assertTrue(Files.exists(isolated.resolve("draft/app.txt")));
            Files.delete(escape);
            workspace.purgeIsolated(intent);
            workspace.purgeIsolated(intent);
            assertFalse(Files.exists(isolated));

            workspace.initialize(repository);
            workspace.write("app.txt", bytes("restored workspace"));
            workspace.isolate(repository, intent);
            assertThrows(IOException.class, () -> workspace.isolate(UUID.randomUUID(), intent));
            assertTrue(workspace.exists());
            assertArrayEquals(bytes("restored workspace"), workspace.read("app.txt"));
            return null;
        });
        assertEquals("outside", Files.readString(outside));
    }

    @Test
    void processDeathReleasesTheStableApplicationLock() throws Exception {
        Path root = tempDir.resolve("source");
        Process first = lockProbe(root, "1");
        Process second = null;
        var executor = Executors.newCachedThreadPool();
        try {
            BufferedReader owner = new BufferedReader(new InputStreamReader(first.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("ready", executor.submit(owner::readLine).get(10, TimeUnit.SECONDS));
            assertEquals("locked", executor.submit(owner::readLine).get(10, TimeUnit.SECONDS));
            second = lockProbe(root, "1");
            BufferedReader waiter = new BufferedReader(new InputStreamReader(second.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("ready", executor.submit(waiter::readLine).get(10, TimeUnit.SECONDS));
            var acquired = executor.submit(waiter::readLine);
            assertThrows(TimeoutException.class, () -> acquired.get(300, TimeUnit.MILLISECONDS));
            first.destroyForcibly().onExit().get(10, TimeUnit.SECONDS);
            assertEquals("locked", acquired.get(10, TimeUnit.SECONDS));
        } finally {
            first.destroyForcibly();
            if (second != null) {
                second.destroyForcibly();
            }
            executor.shutdownNow();
        }
    }

    private static Process lockProbe(Path root, String appId) throws Exception {
        Path executable = Path.of(System.getProperty("java.home"), "bin", "java");
        String classpath = Path.of(LockProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator
                + Path.of(SourceWorkspace.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ProcessBuilder(executable.toString(), "-cp", classpath, LockProbe.class.getName(), root.toString(), appId)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    public static final class LockProbe {
        public static void main(String[] args) throws IOException {
            System.out.println("ready");
            new SourceWorkspace(Path.of(args[0])).withLock(args[1], workspace -> {
                System.out.println("locked");
                System.in.read();
                return null;
            });
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
