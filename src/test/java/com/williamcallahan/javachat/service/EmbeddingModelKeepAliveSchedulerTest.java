package com.williamcallahan.javachat.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;

/** Verifies CLI profiles retain health state without scheduling background embedding requests. */
class EmbeddingModelKeepAliveSchedulerTest {

    private static final long EXPECTED_STARTUP_DELAY_MILLIS = 5_000L;
    private static final long EXPECTED_RECOVERY_CHECK_INTERVAL_MILLIS = 60_000L;

    @Test
    void defaultProfileRegistersHealthContributorAndScheduler() {
        try (AnnotationConfigApplicationContext applicationContext = applicationContext()) {
            assertTrue(applicationContext.containsBean("embeddingModelKeepAlive"));
            assertTrue(applicationContext.containsBean("embeddingModelKeepAliveScheduler"));
        }
    }

    @Test
    void cliProfileRetainsHealthContributorWithoutScheduler() {
        try (AnnotationConfigApplicationContext applicationContext = applicationContext("cli")) {
            assertTrue(applicationContext.containsBean("embeddingModelKeepAlive"));
            assertFalse(applicationContext.containsBean("embeddingModelKeepAliveScheduler"));
        }
    }

    @Test
    void githubCliProfileRetainsHealthContributorWithoutScheduler() {
        try (AnnotationConfigApplicationContext applicationContext = applicationContext("cli-github")) {
            assertTrue(applicationContext.containsBean("embeddingModelKeepAlive"));
            assertFalse(applicationContext.containsBean("embeddingModelKeepAliveScheduler"));
        }
    }

    @Test
    void schedulerUsesSingleBackoffGatedTaskInsteadOfKeepAliveOrThirtySecondPolling() {
        List<Method> scheduledMethods = Arrays.stream(EmbeddingModelKeepAliveScheduler.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .toList();

        assertEquals(1, scheduledMethods.size());
        Scheduled scheduled = scheduledMethods.getFirst().getAnnotation(Scheduled.class);
        assertEquals(EXPECTED_STARTUP_DELAY_MILLIS, scheduled.initialDelay());
        assertEquals(EXPECTED_RECOVERY_CHECK_INTERVAL_MILLIS, scheduled.fixedDelay());
        assertEquals(-1L, scheduled.fixedRate());
    }

    private static AnnotationConfigApplicationContext applicationContext(String... activeProfiles) {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        when(embeddingClient.modelName()).thenReturn("test-embedding-model");
        AnnotationConfigApplicationContext applicationContext = new AnnotationConfigApplicationContext();
        applicationContext.getEnvironment().setActiveProfiles(activeProfiles);
        applicationContext.registerBean(EmbeddingClient.class, () -> embeddingClient);
        applicationContext.register(EmbeddingModelKeepAlive.class, EmbeddingModelKeepAliveScheduler.class);
        applicationContext.refresh();
        return applicationContext;
    }
}
