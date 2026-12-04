package com.zdan.paimengaicodemother.source;

import com.zdan.paimengaicodemother.cutover.WriteBarrier;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "PAIMENG_GENERATION_TEST_REDIS_URL", matches = ".+")
class SourceMigrationWriteBarrierTest {
    private static final RedisScript<String> SCRIPT =
            RedisScript.of(new ClassPathResource("cutover/write-barrier.lua"), String.class);
    private static final String PROOF = "a".repeat(64);
    private final String namespace = "source-migration-test:" + UUID.randomUUID();
    private final String key = namespace + ":writes";
    private final String epoch = UUID.randomUUID().toString();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private WriteBarrier writer;

    @BeforeEach
    void connect() {
        var endpoint = URI.create(System.getenv("PAIMENG_GENERATION_TEST_REDIS_URL"));
        var config = new RedisStandaloneConfiguration(endpoint.getHost(), endpoint.getPort());
        config.setDatabase(2);
        factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        writer = new WriteBarrier(redis, namespace);
    }

    @AfterEach
    void clean() {
        try {
            if (redis != null) redis.delete(key);
        } finally {
            if (factory != null) factory.destroy();
        }
    }

    @Test
    void sealedMigrationDeniesOrdinaryResumeAbortAndWritingUntilExplicitRelease() throws Exception {
        assertThatThrownBy(() -> writer.requireSourceMigration(epoch)).isInstanceOf(IllegalStateException.class);
        assertThat(call("init", UUID.randomUUID().toString())).isEqualTo("ok");
        assertThat(call("pause-source-migration", epoch)).isEqualTo(epoch);
        assertThatThrownBy(() -> writer.requireSourceMigration(epoch)).isInstanceOf(IllegalStateException.class);
        assertThat(call("seal", epoch)).isEqualTo("migration-locked");
        assertThat(call("seal-source-migration", epoch, "0", "")).isEqualTo("evidence-required");
        assertThat(call("seal-source-migration", epoch, "0", PROOF)).matches("[0-9]+\\.[0-9]{6}");
        assertThat(redis.getExpire(key)).isEqualTo(-1);
        assertThatThrownBy(() -> writer.requireSourceMigration(UUID.randomUUID().toString()))
                .isInstanceOf(IllegalStateException.class);
        writer.requireSourceMigration(epoch);
        assertThat(call("resume-source-migration", epoch, "reconciled", "")).isEqualTo("evidence-required");
        try (var workers = Executors.newFixedThreadPool(3)) {
            var start = new CyclicBarrier(3);
            var resume = workers.submit(after(start, () -> call("resume", epoch)));
            var abort = workers.submit(after(start, () -> call("abort", epoch)));
            var business = workers.submit(after(start, () -> {
                assertThatThrownBy(() -> writer.begin("business.write")).isInstanceOf(WriteBarrier.Paused.class);
                assertThat(writer.recover("background.recovery")).isNull();
                assertThat(writer.recoverWhilePaused("disaster.recovery")).isNull();
                return true;
            }));
            assertThat(resume.get(10, TimeUnit.SECONDS)).isEqualTo("migration-locked");
            assertThat(abort.get(10, TimeUnit.SECONDS)).isEqualTo("migration-locked");
            assertThat(business.get(10, TimeUnit.SECONDS)).isTrue();
        }
        new WriteBarrier(redis, namespace).requireSourceMigration(epoch);
        assertThat(call("resume-source-migration", epoch, "reconciled", PROOF)).isEqualTo("ok");
        assertThat(redis.opsForHash().entries(key)).containsOnlyKeys("mode", "epoch").containsEntry("mode", "open");
        try (var ticket = writer.begin("business.after-release")) {
            assertThat(ticket).isNotNull();
        }
        assertThatThrownBy(() -> writer.requireSourceMigration(epoch)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void migrationSealAndAbortHaveNoWriteWindow() throws Exception {
        assertThat(call("init", UUID.randomUUID().toString())).isEqualTo("ok");
        try (var workers = Executors.newFixedThreadPool(3)) {
            for (int attempt = 0; attempt < 16; attempt++) {
                String batch = UUID.randomUUID().toString();
                assertThat(call("pause-source-migration", batch)).isEqualTo(batch);
                var start = new CyclicBarrier(3);
                var seal = workers.submit(after(start, () -> call("seal-source-migration", batch, "0", PROOF)));
                var abort = workers.submit(after(start, () -> call("abort", batch)));
                var resume = workers.submit(after(start, () -> call("resume", batch)));
                String sealed = seal.get(10, TimeUnit.SECONDS);
                String aborted = abort.get(10, TimeUnit.SECONDS);
                assertThat(resume.get(10, TimeUnit.SECONDS)).isIn("migration-locked", "wrong-mode");
                if ("ok".equals(aborted)) {
                    assertThat(sealed).isEqualTo("wrong-mode");
                    assertThatThrownBy(() -> writer.requireSourceMigration(batch)).isInstanceOf(IllegalStateException.class);
                } else {
                    assertThat(aborted).isEqualTo("migration-locked");
                    assertThat(sealed).matches("[0-9]+\\.[0-9]{6}");
                    writer.requireSourceMigration(batch);
                    assertThatThrownBy(() -> writer.begin("business.racing")).isInstanceOf(WriteBarrier.Paused.class);
                    assertThat(call("resume-source-migration", batch, "restored", PROOF)).isEqualTo("ok");
                }
            }
        }
    }

    @Test
    void migrationDrainRejectsStalePgCheckAndDisasterRecoveryRetainsClosedTickets() {
        assertThat(call("init", UUID.randomUUID().toString())).isEqualTo("ok");
        assertThat(call("pause-source-migration", epoch)).isEqualTo(epoch);
        try (var ticket = writer.recover("inflight.recovery")) {
            assertThat(ticket).isNotNull();
        }
        assertThat(call("seal-source-migration", epoch, "0", PROOF)).isEqualTo("busy");
        assertThat(call("seal-source-migration", epoch, "1", PROOF)).matches("[0-9]+\\.[0-9]{6}");
        assertThat(call("resume-source-migration", epoch, "restored", PROOF)).isEqualTo("ok");

        String ordinary = UUID.randomUUID().toString();
        assertThat(call("pause", ordinary)).isEqualTo(ordinary);
        try (var recovery = writer.recoverWhilePaused("ordinary.disaster.recovery")) {
            assertThat(recovery).isNotNull();
            assertThat(call("seal", ordinary)).isEqualTo("busy");
        }
        assertThat(call("seal", ordinary)).matches("[0-9]+\\.[0-9]{6}");
        assertThatThrownBy(() -> writer.requireSourceMigration(ordinary)).isInstanceOf(IllegalStateException.class);
        assertThat(call("resume", ordinary)).isEqualTo("ok");
    }

    private String call(String operation, String... arguments) {
        String[] scriptArguments = new String[arguments.length + 1];
        scriptArguments[0] = operation;
        System.arraycopy(arguments, 0, scriptArguments, 1, arguments.length);
        return redis.execute(SCRIPT, List.of(key), (Object[]) scriptArguments);
    }

    private static <T> Callable<T> after(CyclicBarrier barrier, Callable<T> work) {
        return () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return work.call();
        };
    }
}
