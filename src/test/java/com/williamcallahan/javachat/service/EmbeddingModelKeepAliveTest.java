package com.williamcallahan.javachat.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.williamcallahan.javachat.support.logging.ExpectedLogEvents;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Status;

/**
 * Verifies that embedding probes expose readiness and classify lifecycle events without warning storms.
 */
class EmbeddingModelKeepAliveTest {
    private final Logger lifecycleLogger = (Logger) LoggerFactory.getLogger(EmbeddingModelKeepAlive.class);
    private ExpectedLogEvents lifecycleLogEvents;

    @BeforeEach
    void captureLifecycleEvents() {
        lifecycleLogEvents = ExpectedLogEvents.capture(lifecycleLogger);
    }

    @AfterEach
    void stopCapturingLifecycleEvents() {
        lifecycleLogEvents.close();
    }

    @Test
    void successfulProbeMakesEmbeddingHealthReady() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(ProbeOutcome.SUCCESS);
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, new SequencedNanoTime(100));

        assertEquals(Status.DOWN, keepAlive.health().getStatus());

        keepAlive.keepEmbeddingModelWarm();

        assertEquals(1, embeddingClient.warmUpInvocationCount);
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals("test-embedding-model", keepAlive.health().getDetails().get("model"));
        assertEquals(1, eventCount(Level.INFO, "event=embedding_model_probe_ready"));

        keepAlive.retryUnavailableEmbeddingModel();

        assertEquals(1, embeddingClient.warmUpInvocationCount);
    }

    @Test
    void deferredProbePreservesLastCompletedHealthObservation() {
        SequencedEmbeddingClient embeddingClient =
                new SequencedEmbeddingClient(ProbeOutcome.SUCCESS, ProbeOutcome.DEFERRED);
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, new SequencedNanoTime(100, 5));

        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();

        assertEquals(2, embeddingClient.warmUpInvocationCount);
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(100L, keepAlive.health().getDetails().get("lastProbeDurationMs"));
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));
        assertEquals(0, eventCount(Level.WARN, "event=embedding_model_probe_failed"));
    }

    @Test
    void deferredProbeBetweenSuccessAndFailureCountsOnlyTheProviderFailure() {
        SequencedEmbeddingClient embeddingClient =
                new SequencedEmbeddingClient(ProbeOutcome.SUCCESS, ProbeOutcome.DEFERRED, ProbeOutcome.UNAVAILABLE);
        EmbeddingModelKeepAlive keepAlive =
                new EmbeddingModelKeepAlive(embeddingClient, new SequencedNanoTime(100, 5, 10));

        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();

        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.keepEmbeddingModelWarm();

        assertEquals(Status.DOWN, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));
        assertEquals(1, eventCount(Level.WARN, "event=embedding_model_probe_failed"));
    }

    @Test
    void repeatedSlowProbesWarnOnceAndRecoveryIsRecorded() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(
                ProbeOutcome.SUCCESS, ProbeOutcome.SUCCESS, ProbeOutcome.SUCCESS, ProbeOutcome.SUCCESS);
        EmbeddingModelKeepAlive keepAlive =
                new EmbeddingModelKeepAlive(embeddingClient, new SequencedNanoTime(6_001, 6_002, 6_003, 100));

        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();

        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, eventCount(Level.INFO, "event=embedding_model_probe_slow"));
        assertEquals(1, eventCount(Level.WARN, "event=embedding_model_probe_slow_loop"));
        assertEquals(1, eventCount(Level.INFO, "event=embedding_model_probe_recovered"));
        assertTrue(lifecycleLogEvents.events().stream()
                .noneMatch(loggingEvent -> loggingEvent.getFormattedMessage().contains("cold and has been reloaded")));
    }

    @Test
    void repeatedFailuresEscalateOnceAndRecoveryRestoresHealth() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(
                ProbeOutcome.UNAVAILABLE, ProbeOutcome.UNAVAILABLE, ProbeOutcome.UNAVAILABLE, ProbeOutcome.SUCCESS);
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();
        keepAlive.keepEmbeddingModelWarm();

        assertEquals(Status.DOWN, keepAlive.health().getStatus());
        assertEquals(1, eventCount(Level.WARN, "event=embedding_model_probe_failed"));
        assertEquals(1, eventCount(Level.WARN, "event=embedding_model_probe_failure_loop"));
        assertEquals(0, eventCount(Level.ERROR, "event=embedding_model_probe_"));

        // Three failed active probes set a 20-minute recovery backoff.
        clock.advanceMillis(TimeUnit.MINUTES.toMillis(20) - 1);
        keepAlive.retryUnavailableEmbeddingModel();
        assertEquals(3, embeddingClient.warmUpInvocationCount);

        clock.advanceMillis(1);
        keepAlive.retryUnavailableEmbeddingModel();

        assertEquals(4, embeddingClient.warmUpInvocationCount);
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, eventCount(Level.INFO, "event=embedding_model_probe_recovered"));
    }

    @Test
    void probeIfDueRunsOnceAtStartupAndSkipsSubsequentTicksWhenHealthy() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(ProbeOutcome.SUCCESS);
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.probeIfDue();
        assertEquals(1, embeddingClient.warmUpInvocationCount);
        assertEquals(Status.UP, keepAlive.health().getStatus());

        for (int tick = 0; tick < 10; tick++) {
            clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
            keepAlive.probeIfDue();
        }

        assertEquals(1, embeddingClient.warmUpInvocationCount);
    }

    @Test
    void probeIfDueEnforcesBoundedExponentialBackoffFromFiveToSixtyMinutes() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.UNAVAILABLE,
                ProbeOutcome.SUCCESS);
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.probeIfDue();
        assertEquals(1, embeddingClient.warmUpInvocationCount);
        assertEquals(Status.DOWN, keepAlive.health().getStatus());

        long[] expectedBackoffMinutes = {5, 10, 20, 40, 60, 60};
        for (int index = 0; index < expectedBackoffMinutes.length; index++) {
            long backoffMillis = TimeUnit.MINUTES.toMillis(expectedBackoffMinutes[index]);
            int expectedCountBeforeDeadline = index + 1;

            clock.advanceMillis(backoffMillis - 1);
            keepAlive.probeIfDue();
            assertEquals(expectedCountBeforeDeadline, embeddingClient.warmUpInvocationCount);

            clock.advanceMillis(1);
            keepAlive.probeIfDue();
            assertEquals(expectedCountBeforeDeadline + 1, embeddingClient.warmUpInvocationCount);
        }

        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));

        clock.advanceMillis(TimeUnit.HOURS.toMillis(2));
        keepAlive.probeIfDue();
        assertEquals(7, embeddingClient.warmUpInvocationCount);
    }

    @Test
    void passiveTrafficUpdatesHealthWithoutAdvancingBackoffOrCountingCooldownRejections() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient(ProbeOutcome.UNAVAILABLE);
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.recordEmbeddingSuccess(45L);
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(45L, keepAlive.health().getDetails().get("lastProbeDurationMs"));

        keepAlive.probeIfDue();
        assertEquals(0, embeddingClient.warmUpInvocationCount);

        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("provider offline"));
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(
                5L,
                new OpenAiCompatibleEmbeddingClient.EmbeddingProviderCooldownRejectionException(
                        "local cooldown", Duration.ofSeconds(30)));
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(
                5L,
                new OpenAiCompatibleEmbeddingClient.BatchRateLimitEmbeddingException(
                        "batch 429", null, Duration.ofSeconds(30)));
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(
                5L,
                new OpenAiCompatibleEmbeddingClient.CallerBudgetTimeoutException(
                        "caller budget timeout", new java.util.concurrent.TimeoutException("tight budget")));
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("provider still offline"));
        assertEquals(Status.DOWN, keepAlive.health().getStatus());
        assertEquals(2, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("provider still down"));
        assertEquals(3, keepAlive.health().getDetails().get("consecutiveFailures"));

        // Repeated passive failures keep the initial 5-minute recovery window instead of pushing backoff to 10 minutes.
        clock.advanceMillis(TimeUnit.MINUTES.toMillis(5) - 1);
        keepAlive.probeIfDue();
        assertEquals(0, embeddingClient.warmUpInvocationCount);

        clock.advanceMillis(1);
        keepAlive.probeIfDue();
        assertEquals(1, embeddingClient.warmUpInvocationCount);
        assertEquals(4, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingSuccess(50L);
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));

        clock.advanceMillis(TimeUnit.HOURS.toMillis(1));
        keepAlive.probeIfDue();
        assertEquals(1, embeddingClient.warmUpInvocationCount);
    }

    @Test
    void recordEmbeddingAvailableTransitionsInitializingAndUnavailableWithoutOverwritingSlowDuration() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient();
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.recordEmbeddingAvailable();
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0L, keepAlive.health().getDetails().get("lastProbeDurationMs"));

        keepAlive.recordEmbeddingSuccess(6_001L);
        assertEquals("SLOW", keepAlive.health().getDetails().get("lifecycle").toString());
        assertEquals(6_001L, keepAlive.health().getDetails().get("lastProbeDurationMs"));

        keepAlive.recordEmbeddingAvailable();
        assertEquals("SLOW", keepAlive.health().getDetails().get("lifecycle").toString());
        assertEquals(6_001L, keepAlive.health().getDetails().get("lastProbeDurationMs"));

        keepAlive.recordEmbeddingFailure(100L, new EmbeddingServiceUnavailableException("provider offline"));
        assertEquals(Status.UP, keepAlive.health().getStatus());

        keepAlive.recordEmbeddingFailure(100L, new EmbeddingServiceUnavailableException("provider still offline"));
        assertEquals(Status.DOWN, keepAlive.health().getStatus());

        keepAlive.recordEmbeddingAvailable();
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));
    }

    @Test
    void recordEmbeddingAvailableClearsRetainedFailuresWhilePreservingReadyAndSlowState() {
        SequencedEmbeddingClient embeddingClient = new SequencedEmbeddingClient();
        MutableNanoTime clock = new MutableNanoTime();
        EmbeddingModelKeepAlive keepAlive = new EmbeddingModelKeepAlive(embeddingClient, clock);

        keepAlive.recordEmbeddingSuccess(45L);
        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("transient live failure"));
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingAvailable();
        assertEquals("READY", keepAlive.health().getDetails().get("lifecycle").toString());
        assertEquals(120L, keepAlive.health().getDetails().get("lastProbeDurationMs"));
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("later isolated failure"));
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingSuccess(6_001L);
        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("slow transient failure"));
        assertEquals("SLOW", keepAlive.health().getDetails().get("lifecycle").toString());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingAvailable();
        assertEquals("SLOW", keepAlive.health().getDetails().get("lifecycle").toString());
        assertEquals(120L, keepAlive.health().getDetails().get("lastProbeDurationMs"));
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveSlowProbes"));
        assertEquals(0, keepAlive.health().getDetails().get("consecutiveFailures"));

        keepAlive.recordEmbeddingFailure(120L, new EmbeddingServiceUnavailableException("later slow failure"));
        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(1, keepAlive.health().getDetails().get("consecutiveFailures"));
    }

    @Test
    void unexpectedProbeFailurePropagatesWithoutChangingHealth() {
        SequencedEmbeddingClient embeddingClient =
                new SequencedEmbeddingClient(ProbeOutcome.SUCCESS, ProbeOutcome.UNEXPECTED);
        EmbeddingModelKeepAlive keepAlive =
                new EmbeddingModelKeepAlive(embeddingClient, new SequencedNanoTime(100, 10));

        keepAlive.keepEmbeddingModelWarm();

        assertEquals(Status.UP, keepAlive.health().getStatus());

        assertThrows(IllegalStateException.class, keepAlive::keepEmbeddingModelWarm);

        assertEquals(Status.UP, keepAlive.health().getStatus());
        assertEquals(0, eventCount(Level.WARN, "event=embedding_model_probe_failed"));
    }

    private long eventCount(Level level, String eventName) {
        return lifecycleLogEvents.events().stream()
                .filter(loggingEvent -> loggingEvent.getLevel().equals(level))
                .filter(loggingEvent -> loggingEvent.getFormattedMessage().contains(eventName))
                .count();
    }

    /** Controls the provider outcome returned by a test probe. */
    private enum ProbeOutcome {
        SUCCESS,
        DEFERRED,
        UNAVAILABLE,
        UNEXPECTED
    }

    /** Provides deterministic embedding outcomes without making network calls. */
    private static final class SequencedEmbeddingClient implements EmbeddingClient {
        private final Queue<ProbeOutcome> probeOutcome;
        private int warmUpInvocationCount;

        private SequencedEmbeddingClient(ProbeOutcome... probeOutcome) {
            this.probeOutcome = new ArrayDeque<>(Arrays.asList(probeOutcome));
        }

        @Override
        public List<float[]> embed(LlmGatewayTier.Purpose purpose, List<String> texts, LlmGatewayTier requestTier) {
            throw new AssertionError("keep-alive probes must not call embed(List, LlmGatewayTier)");
        }

        @Override
        public List<float[]> embed(
                LlmGatewayTier.Purpose purpose,
                List<String> texts,
                LlmGatewayTier requestTier,
                java.time.Duration requestTimeout) {
            throw new AssertionError("keep-alive probes must not call embed(List, LlmGatewayTier, Duration)");
        }

        @Override
        public String modelName() {
            return "test-embedding-model";
        }

        @Override
        public void warmUp() {
            warmUpInvocationCount++;
            switch (probeOutcome.remove()) {
                case SUCCESS -> {}
                case DEFERRED ->
                    throw new OpenAiCompatibleEmbeddingClient.EmbeddingProbeDeferredException(
                            "test deferral without provider contact");
                case UNAVAILABLE -> throw new EmbeddingServiceUnavailableException("provider offline for test");
                case UNEXPECTED -> throw new IllegalStateException("unexpected provider defect");
            }
        }

        @Override
        public int dimensions() {
            return 1;
        }
    }

    /** Supplies controllable monotonic timestamps for backoff tests. */
    private static final class MutableNanoTime implements LongSupplier {
        private long currentNanos;

        private void advanceMillis(long millis) {
            currentNanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }

        @Override
        public long getAsLong() {
            return currentNanos;
        }
    }

    /** Supplies deterministic monotonic timestamps for probe duration tests. */
    private static final class SequencedNanoTime implements LongSupplier {
        private static final long GAP_BETWEEN_PROBES_MILLIS = 1_000L;
        private final Queue<Long> nanoTime;

        private SequencedNanoTime(long... probeDurationMillis) {
            nanoTime = new ArrayDeque<>();
            long probeStartNanos = 0;
            for (long probeDurationMillisValue : probeDurationMillis) {
                nanoTime.add(probeStartNanos);
                probeStartNanos += TimeUnit.MILLISECONDS.toNanos(probeDurationMillisValue);
                nanoTime.add(probeStartNanos);
                probeStartNanos += TimeUnit.MILLISECONDS.toNanos(GAP_BETWEEN_PROBES_MILLIS);
            }
        }

        @Override
        public long getAsLong() {
            return nanoTime.remove();
        }
    }
}
