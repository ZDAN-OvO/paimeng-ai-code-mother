package com.zdan.paimengaicodemother.source.cos;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.OptionalLong;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.zdan.paimengaicodemother.source.cos.PrivateObjectStore.Creation.ALREADY_EXISTS;
import static com.zdan.paimengaicodemother.source.cos.PrivateObjectStore.Creation.CREATED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FilePrivateObjectStorageTest {

    private static final String PREFIX = "test/source";
    private static final String BUNDLE = PREFIX + "/backups/app/repo/attempt/history.bundle";
    private static final String MANIFEST = PREFIX + "/backups/app/repo/attempt/manifest.json";
    private static final String TOMBSTONE = PREFIX + "/tombstones/app/repo.json";

    @TempDir
    Path temp;

    @Test
    void rereadsBytesAndOnlyCleanupCanDeleteBackupObjects() throws Exception {
        FilePrivateObjectStorage storage = new FilePrivateObjectStorage(temp.resolve("objects"), PREFIX);
        PrivateObjectStore backup = storage.backup();
        PrivateObjectCleanup cleanup = storage.cleanup();
        byte[] original = {0, 12, -8, 127};
        Path source = Files.write(temp.resolve("source"), original);
        Path other = Files.write(temp.resolve("other"), new byte[]{0, 1, 2, 3});

        assertEquals(CREATED, backup.create(BUNDLE, source));
        assertEquals(CREATED, backup.create(MANIFEST, other));
        assertEquals(CREATED, backup.create(TOMBSTONE, other));
        assertEquals(ALREADY_EXISTS, backup.create(BUNDLE, other));
        assertEquals(ALREADY_EXISTS, backup.create(MANIFEST, source));
        assertEquals(ALREADY_EXISTS, backup.create(TOMBSTONE, source));
        assertEquals(OptionalLong.of(original.length), backup.size(BUNDLE));
        try (InputStream stream = backup.open(BUNDLE)) {
            assertArrayEquals(original, stream.readAllBytes());
        }
        assertFalse(PrivateObjectCleanup.class.isInstance(backup));
        assertFalse(PrivateObjectStore.class.isInstance(cleanup));
        assertThrows(IllegalArgumentException.class, () -> cleanup.delete(TOMBSTONE));
        assertThrows(IllegalArgumentException.class, () -> cleanup.size(TOMBSTONE));
        assertThrows(IllegalArgumentException.class, () -> cleanup.delete(PREFIX + "/backups-other/object"));
        assertThrows(IllegalArgumentException.class, () -> cleanup.delete(PREFIX + "/backups/../tombstones/object"));
        assertThrows(IllegalArgumentException.class, () -> backup.create("other/backups/a", source));
        assertEquals(OptionalLong.of(original.length), cleanup.size(BUNDLE));
        cleanup.delete(BUNDLE);
        cleanup.delete(BUNDLE);
        assertEquals(OptionalLong.empty(), cleanup.size(BUNDLE));
        assertThrows(NoSuchFileException.class, () -> backup.open(BUNDLE));
        assertEquals(OptionalLong.of(original.length), backup.size(TOMBSTONE));
        assertEquals(OptionalLong.of(original.length), backup.size(MANIFEST));
    }

    @Test
    void concurrentCreatesAcrossInstancesPublishOnlyOneCompleteFile() throws Exception {
        Path directory = temp.resolve("objects");
        PrivateObjectStore first = new FilePrivateObjectStorage(directory, PREFIX).backup();
        PrivateObjectStore second = new FilePrivateObjectStorage(directory, PREFIX).backup();
        byte[] firstBytes = {1, 2};
        byte[] secondBytes = {3, 4, 5};
        Path firstFile = Files.write(temp.resolve("first"), firstBytes);
        Path secondFile = Files.write(temp.resolve("second"), secondBytes);
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<PrivateObjectStore.Creation> firstCreate = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return first.create(BUNDLE, firstFile);
            });
            Future<PrivateObjectStore.Creation> secondCreate = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return second.create(BUNDLE, secondFile);
            });
            boolean firstWon = firstCreate.get(5, TimeUnit.SECONDS) == CREATED;
            assertEquals(firstWon ? ALREADY_EXISTS : CREATED, secondCreate.get(5, TimeUnit.SECONDS));
            try (InputStream stream = second.open(BUNDLE)) {
                assertArrayEquals(firstWon ? firstBytes : secondBytes, stream.readAllBytes());
            }
        }
    }
}
