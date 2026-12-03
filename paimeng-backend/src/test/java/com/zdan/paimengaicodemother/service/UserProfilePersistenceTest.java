package com.zdan.paimengaicodemother.service;

import com.zdan.paimengaicodemother.exception.BusinessException;
import com.zdan.paimengaicodemother.exception.ErrorCode;
import com.zdan.paimengaicodemother.manager.CosManager;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UserProfilePersistenceTest {
    private static final String LEGACY_AVATAR = "https://example.test/legacy/avatar.jpg";
    private static final String COS_HOST = "https://public.example.test/";
    private static final String READ_PROFILE = """
            SELECT "userName", "userAvatar", "userAccount", "userPassword", "userProfile", "userRole"
            FROM "user" WHERE id = ?
            """;

    private final long userId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    private final String account = "profile-fixture-" + UUID.randomUUID();
    private final CosManager cos = mock(CosManager.class);
    private final Set<String> objects = ConcurrentHashMap.newKeySet();
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private ProfileService profiles;
    private boolean inserted;

    @BeforeEach
    void insertFixture() {
        dataSource = new DriverManagerDataSource(requiredEnv("PG_TEST_JDBC_URL"), requiredEnv("PG_TEST_USERNAME"),
                requiredEnv("PG_TEST_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("""
                INSERT INTO "user" (id, "userAccount", "userPassword", "userName", "userAvatar", "userProfile", "userRole")
                VALUES (?, ?, 'fixture-hash', '旧昵称', ?, '原有简介', 'user')
                """, userId, account, LEGACY_AVATAR);
        inserted = true;
        profiles = new ProfileService(dataSource, cos);
    }

    @AfterEach
    void removeFixture() {
        if (inserted) {
            jdbc.update("DELETE FROM \"user\" WHERE id = ? AND \"userAccount\" = ?", userId, account);
        }
    }

    @Test
    void savesAndClearsOnlyTheRequestedRegionForTheRequestedUser() {
        long otherId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        String otherAccount = "profile-fixture-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO public."user" (id, "userAccount", "userPassword") VALUES (?, ?, 'fixture-hash')
                """, otherId, otherAccount);
        try {
            var memory = new UserProfileMemoryService(dataSource);
            var empty = new UserProfileMemoryService.Document("", "0");
            assertThat(memory.read(userId)).isEqualTo(new UserProfileMemoryService.Memories(empty, empty));

            String limit = "测".repeat(1365) + "a";
            assertThat(memory.save(userId, "userPreference", limit, "0"))
                    .isEqualTo(new UserProfileMemoryService.SavedMemory(limit, "1", false));
            String portrait = " 内容保留\n第二行 ";
            assertThat(memory.save(userId, "userPortrait", portrait, "0"))
                    .isEqualTo(new UserProfileMemoryService.SavedMemory(portrait, "1", false));
            assertThat(memory.save(otherId, "userPreference", "另一位用户", "0").version()).isEqualTo("1");
            assertThat(memory.save(userId, "userPreference", "\u00a0\u0085\t", "1"))
                    .isEqualTo(new UserProfileMemoryService.SavedMemory("", "2", false));

            var first = memory.read(userId);
            assertThat(first.userPreference()).isEqualTo(new UserProfileMemoryService.Document("", "2"));
            assertThat(first.userPortrait()).isEqualTo(new UserProfileMemoryService.Document(portrait, "1"));
            assertThat(memory.read(otherId)).isEqualTo(new UserProfileMemoryService.Memories(
                    new UserProfileMemoryService.Document("另一位用户", "1"), empty));
        } finally {
            jdbc.update("DELETE FROM public.\"user\" WHERE id = ? AND \"userAccount\" = ?", otherId, otherAccount);
        }
    }

    @Test
    void rejectsInvalidMemoryWithoutChangingStoredTextOrVersion() {
        var memory = new UserProfileMemoryService(dataSource);
        memory.save(userId, "userPreference", "已有", "0");
        var before = memory.read(userId);
        assertInvalidMemory(() -> memory.save(userId, "app", "文本", "1"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", null, "1"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "测".repeat(1365) + "ab", "1"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "带空字符" + (char) 0, "1"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "文本", null));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "文本", "2"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "文本", "-1"));
        assertInvalidMemory(() -> memory.save(userId, "userPreference", "文本", "9223372036854775808"));
        assertThat(memory.read(userId)).isEqualTo(before);

        jdbc.update("""
                UPDATE public."user" SET "agUserPreferenceVersion" = 9223372036854775807 WHERE id = ?
                """, userId);
        assertThatThrownBy(() -> memory.save(userId, "userPreference", "文本", "9223372036854775807"))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ErrorCode.OPERATION_ERROR.getCode()));
        assertThat(memory.read(userId).userPreference())
                .isEqualTo(new UserProfileMemoryService.Document("已有", "9223372036854775807"));
    }

    private static void assertInvalidMemory(Runnable save) {
        assertThatThrownBy(save::run)
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
    }

    @Test
    void keepPreservesLegacyAvatarAndDefaultWritesNull() {
        var kept = profiles.save(userId, "  新昵称　", "KEEP", null);
        assertThat(kept.getId()).isEqualTo(userId);
        assertThat(kept.getUserName()).isEqualTo("新昵称");
        assertThat(kept.getUserAvatar()).isEqualTo(LEGACY_AVATAR);
        assertThat(kept.getUserAccount()).isEqualTo(account);
        assertThat(kept.getUserProfile()).isEqualTo("原有简介");
        assertThat(kept.getUserRole()).isEqualTo("user");
        assertThat(kept.getCreateTime()).isNotNull();

        var reset = profiles.save(userId, "派蒙👨‍👩‍👧‍👦", "DEFAULT", null);
        assertThat(reset.getUserAvatar()).isNull();
        assertThat(jdbc.queryForMap(READ_PROFILE, userId))
                .containsEntry("userName", "派蒙👨‍👩‍👧‍👦")
                .containsEntry("userAvatar", null)
                .containsEntry("userAccount", account)
                .containsEntry("userPassword", "fixture-hash")
                .containsEntry("userProfile", "原有简介")
                .containsEntry("userRole", "user");
        verifyNoInteractions(cos);
    }

    @Test
    void cannotWriteSoftDeletedUser() {
        jdbc.update("UPDATE \"user\" SET \"isDelete\" = 1 WHERE id = ?", userId);

        assertThatThrownBy(() -> profiles.save(userId, "派蒙", "DEFAULT", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(ErrorCode.NOT_LOGIN_ERROR.getCode()));
        assertThat(jdbc.queryForMap(READ_PROFILE, userId))
                .containsEntry("userName", "旧昵称")
                .containsEntry("userAvatar", LEGACY_AVATAR);
        verifyNoInteractions(cos);
    }

    @Test
    void failedUploadKeepsOldProfileAndRemovesOnlyTheNewObject() throws Exception {
        enableFakeCos();
        doAnswer(call -> {
            objects.add(call.getArgument(0));
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "上传确认失败");
        }).when(cos).uploadPublic(anyString(), any(byte[].class), eq("image/png"));

        var avatar = UserProfileValidationTest.avatar();
        assertThatThrownBy(() -> profiles.save(userId, "未保存", "UPLOAD", avatar))
                .isInstanceOf(BusinessException.class).hasMessage("上传确认失败");

        assertThat(objects).isEmpty();
        verify(cos).deletePublic(anyString());
        assertThat(jdbc.queryForMap(READ_PROFILE, userId))
                .containsEntry("userName", "旧昵称")
                .containsEntry("userAvatar", LEGACY_AVATAR);
    }

    @Test
    void concurrentKeepDoesNotRollBackAnotherRequestsAvatar() throws Exception {
        enableFakeCos();
        var uploadStarted = new CountDownLatch(1);
        var finishUpload = new CountDownLatch(1);
        doAnswer(call -> {
            objects.add(call.getArgument(0));
            uploadStarted.countDown();
            assertThat(finishUpload.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(cos).uploadPublic(anyString(), any(byte[].class), eq("image/png"));

        try (var workers = Executors.newSingleThreadExecutor()) {
            var pending = workers.submit(() -> profiles.save(userId, "上传昵称", "UPLOAD",
                    UserProfileValidationTest.avatar()));
            try {
                assertThat(uploadStarted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(profiles.save(userId, "保留旧图", "KEEP", null).getUserAvatar()).isEqualTo(LEGACY_AVATAR);
            } finally {
                finishUpload.countDown();
            }
            var uploaded = pending.get(10, TimeUnit.SECONDS);
            assertThat(uploaded.getUserAvatar()).startsWith(COS_HOST);
            String uploadedKey = uploaded.getUserAvatar().substring(COS_HOST.length());
            assertThat(uploadedKey).matches("avatars/[0-9a-f-]{36}\\.png");
            var kept = profiles.save(userId, "保留新图", "KEEP", null);
            assertThat(kept.getUserAvatar()).isEqualTo(uploaded.getUserAvatar());
            assertThat(objects).containsExactly(uploadedKey);
        }
        verify(cos, never()).deletePublic(anyString());
    }

    @Test
    void clearsOnlyTheObjectWhoseDatabaseWriteRolledBack() throws Exception {
        enableFakeCos();
        var failedKey = new AtomicReference<String>();
        var doomedUploadStarted = new CountDownLatch(1);
        var finishDoomedUpload = new CountDownLatch(1);
        when(cos.publicUrl(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0);
            return failedKey.compareAndSet(null, key) ? COS_HOST + "x".repeat(1024) + key : COS_HOST + key;
        });
        doAnswer(call -> {
            String key = call.getArgument(0);
            objects.add(key);
            if (key.equals(failedKey.get())) {
                doomedUploadStarted.countDown();
                assertThat(finishDoomedUpload.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        }).when(cos).uploadPublic(anyString(), any(byte[].class), eq("image/png"));

        try (var workers = Executors.newSingleThreadExecutor()) {
            var doomed = workers.submit(() -> profiles.save(userId, "失败的昵称", "UPLOAD",
                    UserProfileValidationTest.avatar()));
            try {
                assertThat(doomedUploadStarted.await(10, TimeUnit.SECONDS)).isTrue();
                profiles.save(userId, "成功的昵称", "UPLOAD", UserProfileValidationTest.avatar());
            } finally {
                finishDoomedUpload.countDown();
            }
            assertThatThrownBy(() -> doomed.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(DataIntegrityViolationException.class);
        }

        verify(cos).deletePublic(failedKey.get());
        assertThat(objects).hasSize(1);
        String savedKey = objects.iterator().next();
        assertThat(jdbc.queryForMap(READ_PROFILE, userId))
                .containsEntry("userName", "成功的昵称")
                .containsEntry("userAvatar", COS_HOST + savedKey);
    }

    @Test
    void preservesObjectWhenCommitSucceedsButAcknowledgementIsLost() throws Exception {
        enableFakeCos();
        var unacknowledgedCommit = new DelegatingDataSource(dataSource) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection actual = super.getConnection();
                Connection wrapped = mock(Connection.class, delegatesTo(actual));
                doAnswer(call -> {
                    actual.commit();
                    throw new SQLException("模拟提交成功后连接断开", "08006");
                }).when(wrapped).commit();
                return wrapped;
            }
        };
        var uncertainSave = new ProfileService(unacknowledgedCommit, cos);
        var avatar = UserProfileValidationTest.avatar();

        assertThatThrownBy(() -> uncertainSave.save(userId, "数据库已提交", "UPLOAD", avatar))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("无法确认本次头像是否已保存");

        verify(cos, never()).deletePublic(anyString());
        assertThat(objects).hasSize(1);
        assertThat(jdbc.queryForMap(READ_PROFILE, userId))
                .containsEntry("userName", "数据库已提交")
                .containsEntry("userAvatar", COS_HOST + objects.iterator().next());
    }

    private void enableFakeCos() {
        when(cos.publicUrl(anyString())).thenAnswer(call -> COS_HOST + call.getArgument(0));
        doAnswer(call -> {
            objects.add(call.getArgument(0));
            return null;
        }).when(cos).uploadPublic(anyString(), any(byte[].class), eq("image/png"));
        doAnswer(call -> {
            objects.remove(call.getArgument(0));
            return null;
        }).when(cos).deletePublic(anyString());
    }

    private static String requiredEnv(String name) {
        return Objects.requireNonNull(System.getenv(name), "缺少独立 PostgreSQL 测试库环境变量 " + name);
    }
}
