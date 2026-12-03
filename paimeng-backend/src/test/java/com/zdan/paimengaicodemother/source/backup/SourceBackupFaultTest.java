package com.zdan.paimengaicodemother.source.backup;

import com.zdan.paimengaicodemother.config.WorkspaceProperties;
import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import com.zdan.paimengaicodemother.cutover.WriteBarrier.Ticket;
import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.source.SourceWorkspace;
import com.zdan.paimengaicodemother.source.backup.SourceBackupService.BackupStatus;
import com.zdan.paimengaicodemother.source.cos.FilePrivateObjectStorage;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectCleanup;
import com.zdan.paimengaicodemother.source.cos.PrivateObjectStore;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceState.Status;
import com.zdan.paimengaicodemother.source.state.SourceWorkspaceStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@EnabledIfEnvironmentVariable(named = "PAIMENG_BACKUP_TEST_JDBC_URL", matches = "jdbc:postgresql:.+")
class SourceBackupFaultTest {

    private static final String PREFIX = "source-fault-test";
    private static final long MIB = 1024 * 1024;
    @TempDir
    Path temp;

    private PGSimpleDataSource dataSource;
    private JdbcTemplate jdbc;
    private SourceWorkspaceStore states;
    private SourceWorkspace volume;
    private SourceWorkspaceState active;
    private WriteBarrier barrier;
    private Ticket ticket;
    private FilePrivateObjectStorage storage;
    private SourceBackupService service;
    private final long appId = java.util.concurrent.ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);

    @BeforeEach
    void prepare() throws IOException {
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(System.getenv("PAIMENG_BACKUP_TEST_JDBC_URL"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("""
                INSERT INTO public.app(id, "userId", source_versioned) VALUES (?, 71, TRUE)
                """, appId);
        jdbc.update("""
                INSERT INTO public.app_source_workspace(app_id, owner_id, repository_id) VALUES (?, 71, ?)
                """, appId, UUID.randomUUID());
        var properties = new WorkspaceProperties(temp.toString(), "output", "stage", "deploy", "shots", "volume");
        states = new SourceWorkspaceStore(dataSource, properties);
        volume = new SourceWorkspace(properties.getSourceRootDir());
        barrier = mock(WriteBarrier.class);
        ticket = mock(Ticket.class);
        when(barrier.begin(anyString())).thenReturn(ticket);
        when(barrier.recover(anyString())).thenReturn(ticket);
        active = states.initialize(states.requireLive(appId), ticket);
        storage = new FilePrivateObjectStorage(temp.resolve("cos"), PREFIX);
        service = newService(volume, storage.backup());
    }

    @Test
    void coalescesCommitsAndRecoversOriginalPutWithoutResendingAfterRestart() throws IOException {
        String first = commit("第一版");
        String head = commit("第二版");
        service.enqueueCommitted(active, 1, first, ticket);
        service.reconcileCommitted(active, 1, first, ticket);
        service.enqueueCommitted(active, 2, head, ticket);
        AtomicInteger bundlePuts = new AtomicInteger();
        AtomicBoolean blockReadback = new AtomicBoolean(true);
        PrivateObjectStore flaky = new BackupStore(storage.backup()) {
            @Override
            public Creation create(String key, Path source) throws IOException {
                Creation outcome = super.create(key, source);
                if (key.endsWith(".bundle") && bundlePuts.incrementAndGet() == 1) {
                    throw new IOException("PUT 回执丢失");
                }
                return outcome;
            }

            @Override
            public InputStream open(String key) throws IOException {
                if (key.endsWith(".bundle") && bundlePuts.get() > 0 && blockReadback.get()) {
                    throw new IOException("回读暂时不可用");
                }
                return super.open(key);
            }
        };
        var worker = newService(volume, flaky);
        assertThatThrownBy(() -> worker.runBackup(appId)).isInstanceOf(IOException.class);
        var inflight = worker.db.inflight(appId);
        assertThat(inflight.bundleStarted()).isTrue();
        assertThat(inflight.bundleSettled()).isFalse();
        assertThat(storage.backup().size(inflight.bundleKey())).isPresent();
        blockReadback.set(false);
        retryNow();

        var restarted = newService(volume, flaky);
        assertThat(restarted.runBackup(appId)).isTrue();
        assertThat(bundlePuts).hasValue(1);
        assertThat(restarted.db.verified(active)).singleElement().satisfies(backup -> {
            assertThat(backup.head()).isEqualTo(head);
            assertThat(backup.id()).isEqualTo(inflight.id());
            assertThat(backup.bundleSettled() && backup.manifestSettled()).isTrue();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM app_source_backup_queue WHERE phase = 'COVERED' AND app_id = ?",
                Long.class, appId)).isEqualTo(2);
        UUID publication = UUID.randomUUID();
        var acquired = restarted.acquire(active, first, publication, Instant.now().plusSeconds(60), ticket);
        assertThat(acquired.backupId()).isEqualTo(inflight.id());
        assertThat(acquired.status()).isEqualTo(BackupStatus.VERIFIED);
        assertThat(restarted.status(active, first, Instant.now().minusSeconds(1)).status())
                .isEqualTo(BackupStatus.CONFIRMATION_EXPIRED);
        assertThat(restarted.status(active, "f".repeat(40), null).status()).isEqualTo(BackupStatus.BACKUP_PENDING);
    }

    @Test
    void retriesDefinitivelyRejectedPutWithoutAnOutstandingAttempt() throws IOException {
        String head = commit("权限错误可以恢复");
        var blocked = new AtomicBoolean(true);
        var expectedKey = new java.util.concurrent.atomic.AtomicReference<String>();
        var worker = newService(volume, new BackupStore(storage.backup()) {
            @Override
            public Creation create(String key, Path source) throws IOException {
                if (key.endsWith(".bundle")) {
                    expectedKey.compareAndSet(null, key);
                    assertThat(key).isEqualTo(expectedKey.get());
                    if (blocked.get()) {
                        throw new PrivateObjectStore.CreationRejected("模拟 COS HTTP 403");
                    }
                }
                return super.create(key, source);
            }
        });
        worker.enqueueCommitted(active, 1, head, ticket);
        assertThatThrownBy(() -> worker.runBackup(appId)).isInstanceOf(PrivateObjectStore.CreationRejected.class);
        assertThat(worker.db.inflight(appId).bundleStarted()).isFalse();
        assertThat(worker.db.outstandingPuts(appId)).isEmpty();

        blocked.set(false);
        retryNow();
        assertThat(worker.runBackup(appId)).isTrue();
        assertThat(worker.db.verified(active)).singleElement()
                .satisfies(backup -> assertThat(backup.bundleKey()).isEqualTo(expectedKey.get()));
        assertThat(worker.db.outstandingPuts(appId)).isEmpty();
        var deleted = states.registerDeletion(appId, ticket);
        assertThat(new SourceDeletion(worker, (ignored, admitted) -> true).continueIfReady(deleted, ticket)).isTrue();
    }

    @Test
    void settlesAbsentUnknownPutWithEvidenceButRefusesAnExistingObject() throws IOException {
        String head = commit("缺失回执经人工核对");
        var worker = newService(volume, new BackupStore(storage.backup()) {
            @Override
            public Creation create(String key, Path source) throws IOException {
                if (key.endsWith(".bundle")) {
                    throw new IOException("发送结果未知");
                }
                return super.create(key, source);
            }
        });
        worker.enqueueCommitted(active, 1, head, ticket);
        assertThatThrownBy(() -> worker.runBackup(appId)).isInstanceOf(IOException.class);
        var pending = worker.db.inflight(appId);
        Path spool = worker.files.spool(pending.id()).resolve("source.bundle");
        storage.backup().create(pending.bundleKey(), spool);
        assertThatThrownBy(() -> worker.settleAbsentPut(appId, pending.id(), true, "incident-241", ticket))
                .isInstanceOf(IOException.class);
        assertThat(worker.db.inflight(appId).bundleSettled()).isFalse();
        storage.cleanup().delete(pending.bundleKey());
        assertThat(worker.settleAbsentPut(appId, pending.id(), true, "incident-241", ticket)).isTrue();
        assertThat(worker.settleAbsentPut(appId, pending.id(), true, "incident-241", ticket)).isTrue();
        assertThat(worker.db.outstandingPuts(appId)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT put_bundle_absence_evidence FROM app_source_backup WHERE backup_id = ?",
                String.class, pending.id())).isEqualTo("incident-241");
        var deleted = states.registerDeletion(appId, ticket);
        assertThat(new SourceDeletion(worker, (ignored, admitted) -> true).continueIfReady(deleted, ticket)).isTrue();
    }

    @Test
    void doesNotRepeatUnknownPutAndTombstoneWaitsForLateObject() throws IOException {
        String head = commit("迟到对象");
        AtomicInteger bundlePuts = new AtomicInteger();
        var flaky = new BackupStore(storage.backup()) {
            @Override
            public Creation create(String key, Path source) throws IOException {
                if (key.endsWith(".bundle")) {
                    bundlePuts.incrementAndGet();
                    throw new IOException("请求已发出，COS 结果未知");
                }
                Creation outcome = super.create(key, source);
                if (key.endsWith("tombstone.json")) {
                    throw new IOException("墓碑 PUT 回执丢失");
                }
                return outcome;
            }
        };
        var worker = newService(volume, flaky);
        worker.enqueueCommitted(active, 1, head, ticket);
        assertThatThrownBy(() -> worker.runBackup(appId)).isInstanceOf(IOException.class);
        retryNow();
        assertThatThrownBy(() -> worker.runBackup(appId)).isInstanceOf(IOException.class);
        assertThat(bundlePuts).hasValue(1);
        assertThat(worker.db.inflight(appId)).isNull();
        var pending = worker.db.outstandingPuts(appId).getFirst();
        assertThat(pending.manifestStarted()).isFalse();
        assertThat(cleanup(storage.cleanup()).run(pending.id())).isFalse();
        var replacement = newService(volume, storage.backup());
        assertThat(replacement.runBackup(appId)).isTrue();
        assertThat(replacement.db.verified(active)).singleElement()
                .satisfies(verified -> assertThat(verified.id()).isNotEqualTo(pending.id()));

        var tombstone = states.registerDeletion(appId, ticket);
        var deletion = new SourceDeletion(worker, (ignored, admitted) -> true);
        assertThat(deletion.continueIfReady(tombstone, ticket)).isFalse();
        assertThat(states.deletionCompleted(tombstone)).isFalse();
        assertThat(storage.backup().size(worker.tombstoneKey(tombstone))).isPresent();

        storage.backup().create(pending.bundleKey(), worker.files.spool(pending.id()).resolve("source.bundle"));
        var restarted = new SourceDeletion(newService(volume, storage.backup()), (ignored, admitted) -> true);
        assertThat(restarted.resume(appId)).isTrue();
        assertThat(states.deletionCompleted(tombstone)).isTrue();
        assertThat(restarted.resume(appId)).isFalse();
        assertThat(worker.db.byId(pending.id(), false).phase()).isEqualTo("RETIRED");
        assertThat(cleanup(storage.cleanup()).run(pending.id())).isTrue();
        assertThat(storage.backup().size(pending.bundleKey())).isEmpty();
        assertThat(storage.backup().size(worker.tombstoneKey(tombstone))).isPresent();
    }

    @Test
    void releaseLetsCleanupFinishAfterLostDeleteReceiptAndNewerBackupProvesOlderCommit() throws IOException {
        String first = backup(1, "发布首版");
        UUID older = service.db.verified(active).getFirst().id();
        UUID reference = UUID.randomUUID();
        assertThat(service.acquire(active, first, reference, null, ticket).backupId()).isEqualTo(older);
        backup(2, "发布次版");
        UUID newer = service.db.verified(active).getFirst().id();

        var delegate = storage.cleanup();
        var lostReceipt = new PrivateObjectCleanup() {
            @Override
            public void delete(String key) throws IOException {
                delegate.delete(key);
                throw new IOException("删除回执丢失");
            }

            @Override
            public OptionalLong size(String key) throws IOException {
                return delegate.size(key);
            }
        };
        assertThat(cleanup(lostReceipt).run(older)).isFalse();
        service.release(active, reference, ticket);
        assertThat(cleanup(lostReceipt).run(older)).isTrue();
        assertThat(service.db.byId(older, false).phase()).isEqualTo("DELETED");
        assertThat(cleanup(lostReceipt).run(newer)).isFalse();
        assertThat(service.acquire(active, first, reference, null, ticket).backupId()).isEqualTo(newer);
    }

    @Test
    void rejectsDirtyAndActiveWorkspaceThenRestoresExactTreeAndRejectsOldGeneration() throws IOException {
        String head = backup(1, "可恢复内容");
        var recovery = recovery(service, new AtomicInteger());
        volume.withLock(Long.toString(appId), locked -> {
            locked.write("index.html", "脏草稿".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        assertThat(recovery.reclaim(active, ticket)).isFalse();
        volume.withLock(Long.toString(appId), locked -> {
            locked.write("index.html", "可恢复内容".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        jdbc.update("""
                INSERT INTO generation_task(task_id, app_id, status, user_id, code_gen_type, client_request_id,
                    message, staging_path, current_path, backup_path)
                VALUES (?, ?, 'COMMITTING', 71, 'html', 'test', '测试', 'staging', 'current', 'backup')
                """, UUID.randomUUID(), appId);
        assertThat(recovery.reclaim(active, ticket)).isFalse();
        jdbc.update("DELETE FROM generation_task WHERE app_id = ?", appId);
        assertThat(recovery.reclaim(active, ticket)).isTrue();
        var reclaimed = states.requireLive(appId);
        assertThat(reclaimed.status()).isEqualTo(Status.RECLAIMED);
        boolean originalExists = volume.withLock(Long.toString(appId), SourceWorkspace.LockedWorkspace::exists);
        assertThat(originalExists).isFalse();
        assertThat(newService(volume, storage.backup()).db.verified(reclaimed)).isNotEmpty();
        assertThat(recovery(newService(volume, storage.backup()), new AtomicInteger())
                .restoreIfReady(reclaimed, ticket)).isTrue();
        var restored = states.requireLive(appId);
        assertThat(restored.generation()).isEqualTo(active.generation() + 2);
        assertThat(restored.status()).isEqualTo(Status.ACTIVE);
        volume.withLock(Long.toString(appId), locked -> {
            assertThat(locked.head()).isEqualTo(head);
            assertThat(locked.isClean()).isTrue();
            assertThat(locked.read("index.html")).isEqualTo("可恢复内容".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        assertThatThrownBy(() -> service.reconcileCommitted(active, 1, head, ticket))
                .isInstanceOf(BusinessException.class);
        assertThat(service.db.hasRefs(service.db.verified(restored).getFirst().id())).isFalse();
    }

    @Test
    void fencesLostVolumeAndRestoresLastVerifiedCommitWithoutLosingHistoryOfUnbackedCommit() throws IOException {
        String head = backup(1, "已备份");
        String lost = commit("尚未备份");
        service.enqueueCommitted(active, 2, lost, ticket);
        var emptyVolume = new SourceWorkspace(temp.resolve("new-volume"));
        var restarted = newService(emptyVolume, storage.backup());
        var settled = new AtomicInteger();
        var recovery = recovery(restarted, settled);
        assertThat(recovery.fenceLostVolume(active, ticket)).isTrue();
        var fenced = states.requireLive(appId);
        assertThatThrownBy(() -> states.requireActive(active)).isInstanceOf(BusinessException.class);
        assertThat(recovery.restoreIfReady(fenced, ticket)).isTrue();
        assertThat(settled).hasValue(1);
        emptyVolume.withLock(Long.toString(appId), locked -> {
            assertThat(locked.head()).isEqualTo(head);
            assertThat(locked.containsCommit(lost)).isFalse();
            return null;
        });
        assertThat(jdbc.queryForObject("SELECT phase FROM app_source_backup_queue WHERE revision = 2 AND app_id = ?",
                String.class, appId))
                .isEqualTo("ABANDONED");
        assertThat(jdbc.queryForObject("SELECT lost_through_revision FROM app_source_recovery WHERE app_id = ?",
                Long.class, appId))
                .isEqualTo(2);
    }

    @Test
    void corruptManifestPreventsPublishAndReclaim() throws IOException {
        String head = backup(1, "清单校验");
        var broken = new BackupStore(storage.backup()) {
            @Override
            public InputStream open(String key) throws IOException {
                if (key.endsWith("/manifest.json")) {
                    return new java.io.ByteArrayInputStream(new byte[]{ 1 });
                }
                return super.open(key);
            }
        };
        var restarted = newService(volume, broken);
        assertThat(restarted.acquire(active, head, UUID.randomUUID(), null, ticket).status())
                .isEqualTo(BackupStatus.BACKUP_UNVERIFIED);
        assertThat(recovery(restarted, new AtomicInteger()).reclaim(active, ticket)).isFalse();
        assertThat(states.requireLive(appId)).isEqualTo(active);
    }

    @Test
    void firstBackupMissingLeavesNewVolumeFencedAndEmpty() throws IOException {
        String head = commit("首包还在队列");
        service.enqueueCommitted(active, 1, head, ticket);
        var emptyVolume = new SourceWorkspace(temp.resolve("unrecoverable-volume"));
        var restarted = newService(emptyVolume, storage.backup());
        var losses = new AtomicInteger();
        var recovery = recovery(restarted, losses);
        assertThat(recovery.fenceLostVolume(active, ticket)).isFalse();
        var fenced = states.requireLive(appId);
        assertThat(fenced.status()).isEqualTo(Status.RECLAIMED);
        assertThat(losses).hasValue(1);
        assertThatThrownBy(() -> recovery.restoreIfReady(fenced, ticket)).isInstanceOf(IOException.class);
        boolean exists = emptyVolume.withLock(Long.toString(appId), SourceWorkspace.LockedWorkspace::exists);
        assertThat(exists).isFalse();
    }

    @Test
    void failureToPersistPublicationIntentRollsBackReference() throws IOException {
        String head = backup(1, "发布事务");
        var backup = service.db.verified(active).getFirst();
        assertThatThrownBy(() -> service.acquire(active, head, UUID.randomUUID(), null, ticket, id -> {
            assertThat(service.db.hasRefs(id)).isTrue();
            throw new IllegalStateException("发布意图事务故障");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(service.db.hasRefs(backup.id())).isFalse();
    }

    @Test
    void secondWorkerCannotTakeSameAttemptAndDeletingAppRejectsResultFromLateWorker() throws Exception {
        String head = commit("并发删除");
        service.enqueueCommitted(active, 1, head, ticket);
        var started = new CountDownLatch(1);
        var continuePut = new CountDownLatch(1);
        var delayed = new BackupStore(storage.backup()) {
            @Override
            public Creation create(String key, Path source) throws IOException {
                if (key.endsWith(".bundle")) {
                    started.countDown();
                    try {
                        if (!continuePut.await(15, TimeUnit.SECONDS)) {
                            throw new IOException("测试未释放备用写入");
                        }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new IOException(failure);
                    }
                }
                return super.create(key, source);
            }
        };
        var worker = newService(volume, delayed);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var running = threads.submit(() -> worker.runBackup(appId));
            SourceWorkspaceState tombstone;
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(service.runBackup(appId)).isFalse();
                tombstone = states.registerDeletion(appId, ticket);
                assertThat(new SourceDeletion(service, (state, admitted) -> true)
                        .continueIfReady(tombstone, ticket)).isFalse();
            } finally {
                continuePut.countDown();
            }
            assertThatThrownBy(() -> running.get(15, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IOException.class);
            var attempt = service.db.inflight(appId);
            assertThat(attempt.bundleSettled()).isTrue();
            assertThat(attempt.manifestStarted()).isFalse();
            assertThat(new SourceDeletion(service, (state, admitted) -> true).resume(appId)).isTrue();
            assertThat(service.db.verified(tombstone)).isEmpty();
        }
    }

    @Test
    void rebuildsMissingIndexOnlyFromKnownRevisionAndRejectsIndependentTombstone() throws IOException {
        String head = backup(1, "交付版本");
        UUID id = service.db.verified(active).getFirst().id();
        jdbc.update("DELETE FROM public.app_source_backup WHERE backup_id = ?", id);
        assertThat(service.rebuildIndex(active, id, ticket)).isEqualTo(id);
        assertThat(service.rebuildIndex(active, id, ticket)).isEqualTo(id);
        assertThat(service.status(active, head, null).status()).isEqualTo(BackupStatus.VERIFIED);

        Path tombstone = Files.writeString(temp.resolve("tombstone"), "独立删除标记");
        storage.backup().create(service.tombstoneKey(active), tombstone);
        assertThatThrownBy(() -> service.rebuildIndex(active, id, ticket)).isInstanceOf(IOException.class);
    }

    private String backup(long revision, String content) throws IOException {
        String head = commit(content);
        service.enqueueCommitted(active, revision, head, ticket);
        assertThat(service.runBackup(appId)).isTrue();
        return head;
    }

    private String commit(String content) throws IOException {
        return volume.withLock(Long.toString(appId), locked -> {
            locked.write("index.html", content.getBytes(StandardCharsets.UTF_8));
            return locked.commit("合成测试提交");
        });
    }

    private void retryNow() {
        jdbc.update("UPDATE app_source_backup SET retry_after = clock_timestamp() - interval '1 second' WHERE app_id = ?",
                appId);
    }

    private SourceBackupService newService(SourceWorkspace workspace, PrivateObjectStore objects) {
        return new SourceBackupService(dataSource, workspace, states, barrier, objects, PREFIX, temp.resolve("scratch"),
                new SourceBackupService.Limits(MIB, 8 * MIB, 8 * MIB), candidate -> {
                    assertThat(candidate.head()).hasSize(40);
                }, Clock.systemUTC());
    }

    private SourceBackupCleanup cleanup(PrivateObjectCleanup objects) {
        return new SourceBackupCleanup(dataSource, volume, states, barrier, objects, Duration.ZERO);
    }

    private static SourceWorkspaceRecovery recovery(SourceBackupService backup, AtomicInteger losses) {
        return new SourceWorkspaceRecovery(backup, new SourceWorkspaceRecovery.RecoveryIntegration() {
            @Override
            public boolean canReclaim(SourceWorkspaceState state) {
                return true;
            }

            @Override
            public void settleLoss(SourceWorkspaceState state, SourceWorkspaceRecovery.Loss loss) {
                losses.incrementAndGet();
            }
        });
    }

    private static class BackupStore implements PrivateObjectStore {
        private final PrivateObjectStore delegate;

        private BackupStore(PrivateObjectStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Creation create(String key, Path source) throws IOException {
            return delegate.create(key, source);
        }

        @Override
        public InputStream open(String key) throws IOException {
            return delegate.open(key);
        }

        @Override
        public OptionalLong size(String key) throws IOException {
            return delegate.size(key);
        }
    }
}
