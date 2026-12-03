package com.zdan.paimengaicodemother.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

class GenerationTaskRecoveryModeTest {
    @Test
    void operatorModeSkipsAutomaticRecovery() throws InterruptedException {
        var store = mock(GenerationTaskStore.class);
        var events = mock(TaskEventStreamService.class);
        var listener = mock(RedisMessageListenerContainer.class);
        when(events.cancellationListener(any())).thenReturn(listener);
        var recovery = new CountDownLatch(1);
        when(store.pendingHistoryDeletions()).thenAnswer(call -> {
            recovery.countDown();
            return List.of();
        });
        var coordinator = new GenerationTaskCoordinator(store, events, null, null, null, null, null, null);
        try {
            ReflectionTestUtils.setField(coordinator, "sourceRecoveryOperatorMode", true);
            coordinator.startRecovery();
            var clock = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(coordinator, "clock");
            assertThat(clock.getTaskCount()).isZero();
            verifyNoInteractions(events, listener, store);

            ReflectionTestUtils.setField(coordinator, "sourceRecoveryOperatorMode", false);
            coordinator.startRecovery();
            assertThat(recovery.await(5, TimeUnit.SECONDS)).isTrue();
            verify(listener).start();
            verify(store).pending();
        } finally {
            coordinator.shutdown();
        }
    }
}
