package com.williamcallahan.javachat.service;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Tracks embedding provider readiness from a startup check, real traffic, and backoff-gated retries.
 *
 * <p>The self-hosted embedding model stays resident between requests, so continuous fixed-rate
 * warm-up pings only add background inference load. This indicator probes once at startup if no
 * real embedding call has reported yet, updates readiness passively from live search and batch
 * ingestion traffic, and retries unavailable providers with bounded exponential backoff (5 minutes
 * to 60 minutes) until either a recovery probe or real traffic succeeds.</p>
 */
@Component
public class EmbeddingModelKeepAlive implements HealthIndicator {
    private static final Logger log = LoggerFactory.getLogger(EmbeddingModelKeepAlive.class);

    /** Probe latency above this marks a slow provider response without inferring its remote cause. */
    private static final long SLOW_PROBE_THRESHOLD_MILLIS = 5_000L;

    /**
     * Escalates only after a probe condition repeats on the next observation.
     *
     * <p>The escalation stays at WARN even when repeated: a background probe failure is a
     * monitoring signal, never a user-facing request failure, and ERROR lines feed the
     * critical java-chat-error-log Grafana alert. Provider-health paging is owned by the
     * dependencies health group (java-chat-dependencies-degraded) and the gateway's own
     * availability rules, so a routine gateway redeploy must not page here.</p>
     */
    private static final int REPEATED_PROBE_ALERT_COUNT = 2;

    static final long MIN_RECOVERY_BACKOFF_MILLIS = 300_000L;
    static final long MAX_RECOVERY_BACKOFF_MILLIS = 3_600_000L;
    private static final long RECOVERY_BACKOFF_MULTIPLIER = 2L;
    private static final int MAX_RECOVERY_BACKOFF_DOUBLINGS = 4;
    private static final long NANOS_PER_MILLISECOND = 1_000_000L;

    private final EmbeddingClient embeddingClient;
    private final String modelName;
    private final LongSupplier nanoTime;
    private final Object probeLock = new Object();
    private final Object stateLock = new Object();
    private volatile EmbeddingProbeSnapshot latestProbe = EmbeddingProbeSnapshot.initializing();

    /**
     * Creates the health indicator and probe runner for the active embedding provider.
     */
    @Autowired
    public EmbeddingModelKeepAlive(EmbeddingClient embeddingClient) {
        this(embeddingClient, System::nanoTime);
    }

    EmbeddingModelKeepAlive(EmbeddingClient embeddingClient, LongSupplier nanoTime) {
        this.embeddingClient = Objects.requireNonNull(embeddingClient, "embeddingClient");
        this.modelName = Objects.requireNonNull(embeddingClient.modelName(), "embeddingClient.modelName");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /**
     * Runs a single embedding probe to refresh readiness.
     *
     * <p>A failed probe is a monitoring signal, not a request failure: it is logged at WARN
     * and enters exponential-backoff recovery. Unexpected runtime failures propagate to the
     * caller rather than being swallowed here.</p>
     *
     * <p>A probe deferred before any provider contact (foreground work active, or a locally
     * recorded provider cooldown) is not a failure: the last completed health observation is
     * kept unchanged, because the deferral carries no signal about provider health.</p>
     */
    public void keepEmbeddingModelWarm() {
        synchronized (probeLock) {
            probeEmbeddingModelLocked();
        }
    }

    /**
     * Runs the initial startup probe or a recovery probe whose exponential backoff has elapsed.
     *
     * <p>When the provider is READY or SLOW, returns immediately without touching the clock or
     * contacting the provider.</p>
     */
    void probeIfDue() {
        EmbeddingProbeLifecycle currentLifecycle = latestProbe.lifecycle();
        if (currentLifecycle != EmbeddingProbeLifecycle.INITIALIZING
                && currentLifecycle != EmbeddingProbeLifecycle.UNAVAILABLE) {
            return;
        }
        synchronized (probeLock) {
            EmbeddingProbeSnapshot snapshot = latestProbe;
            if (snapshot.lifecycle() == EmbeddingProbeLifecycle.INITIALIZING
                    || (snapshot.lifecycle() == EmbeddingProbeLifecycle.UNAVAILABLE
                            && isRecoveryDue(snapshot, nanoTime.getAsLong()))) {
                probeEmbeddingModelLocked();
            }
        }
    }

    /** Retries unavailable providers only after their current recovery backoff window elapses. */
    void retryUnavailableEmbeddingModel() {
        if (latestProbe.lifecycle() != EmbeddingProbeLifecycle.UNAVAILABLE) {
            return;
        }
        synchronized (probeLock) {
            EmbeddingProbeSnapshot snapshot = latestProbe;
            if (snapshot.lifecycle() == EmbeddingProbeLifecycle.UNAVAILABLE
                    && isRecoveryDue(snapshot, nanoTime.getAsLong())) {
                probeEmbeddingModelLocked();
            }
        }
    }

    /**
     * Records a completed single-query embedding call so live traffic maintains health state.
     *
     * @param durationMillis elapsed duration of the embedding call in milliseconds
     */
    public void recordEmbeddingSuccess(long durationMillis) {
        recordSuccess(Math.max(0L, durationMillis), true);
    }

    /**
     * Marks an initializing or unavailable provider ready after a multi-batch embedding succeeds,
     * and clears any retained failure count while already healthy.
     *
     * <p>Multi-batch ingestion durations are not comparable to single-query latency, so READY and
     * SLOW observations keep their existing lifecycle, duration, and slow-probe counters unchanged.</p>
     */
    public void recordEmbeddingAvailable() {
        EmbeddingProbeSnapshot previousProbe;
        EmbeddingProbeSnapshot updatedProbe;
        synchronized (stateLock) {
            previousProbe = latestProbe;
            if (previousProbe.lifecycle() == EmbeddingProbeLifecycle.INITIALIZING
                    || previousProbe.lifecycle() == EmbeddingProbeLifecycle.UNAVAILABLE) {
                updatedProbe = new EmbeddingProbeSnapshot(EmbeddingProbeLifecycle.READY, 0L, 0, 0, 0, false, 0L);
            } else if (previousProbe.consecutiveFailures() > 0) {
                updatedProbe = new EmbeddingProbeSnapshot(
                        previousProbe.lifecycle(),
                        previousProbe.durationMillis(),
                        previousProbe.consecutiveSlowProbes(),
                        0,
                        0,
                        false,
                        0L);
            } else {
                return;
            }
            latestProbe = updatedProbe;
        }
        logSuccess(previousProbe, updatedProbe);
    }

    /**
     * Records a failed real embedding call without blocking on active background probes.
     *
     * <p>Local pre-contact cooldown rejections, batch-tier HTTP 429s, and caller-budget timeouts
     * carry no live provider health signal and are ignored. From READY or SLOW, health flips to
     * {@code UNAVAILABLE} only after {@value #REPEATED_PROBE_ALERT_COUNT} consecutive live failures.
     * Additional passive failures while already unavailable increment {@code consecutiveFailures}
     * without extending the scheduled recovery backoff window.</p>
     *
     * @param durationMillis elapsed duration before the embedding call failed in milliseconds
     * @param embeddingUnavailableException failure thrown by the embedding provider call
     */
    public void recordEmbeddingFailure(
            long durationMillis, EmbeddingServiceUnavailableException embeddingUnavailableException) {
        Objects.requireNonNull(embeddingUnavailableException, "embeddingUnavailableException");
        if (!affectsProviderHealth(embeddingUnavailableException)) {
            return;
        }
        recordFailure(Math.max(0L, durationMillis), nanoTime.getAsLong(), embeddingUnavailableException, false);
    }

    static long recoveryBackoffMillis(int recoveryAttempt) {
        if (recoveryAttempt <= 1) {
            return MIN_RECOVERY_BACKOFF_MILLIS;
        }
        long backoffMillis = MIN_RECOVERY_BACKOFF_MILLIS;
        int doublingsRemaining = Math.min(recoveryAttempt - 1, MAX_RECOVERY_BACKOFF_DOUBLINGS);
        for (int step = 0; step < doublingsRemaining; step++) {
            backoffMillis = Math.min(MAX_RECOVERY_BACKOFF_MILLIS, backoffMillis * RECOVERY_BACKOFF_MULTIPLIER);
        }
        return backoffMillis;
    }

    private void probeEmbeddingModelLocked() {
        long probeStartNanos = nanoTime.getAsLong();
        try {
            embeddingClient.warmUp();
        } catch (OpenAiCompatibleEmbeddingClient.EmbeddingProbeDeferredException deferredProbe) {
            recordDeferred(elapsedMillis(probeStartNanos, nanoTime.getAsLong()), deferredProbe);
            return;
        } catch (EmbeddingServiceUnavailableException embeddingUnavailableException) {
            long probeFinishNanos = nanoTime.getAsLong();
            recordFailure(
                    elapsedMillis(probeStartNanos, probeFinishNanos),
                    probeFinishNanos,
                    embeddingUnavailableException,
                    true);
            return;
        }
        recordSuccess(elapsedMillis(probeStartNanos, nanoTime.getAsLong()), true);
    }

    private void recordDeferred(
            long probeDurationMillis, OpenAiCompatibleEmbeddingClient.EmbeddingProbeDeferredException deferredProbe) {
        String logSafeModelName = sanitizeForLog(modelName);
        String logSafeDeferralReason = sanitizeForLog(deferredProbe.getMessage());
        log.atDebug().log(() -> "event=embedding_model_probe_deferred outcome=deferred model=" + logSafeModelName
                + " durationMs=" + probeDurationMillis + " reason=" + logSafeDeferralReason);
    }

    /**
     * Projects the latest completed embedding observation into the application health endpoint.
     *
     * @return DOWN until an observation succeeds and after recognized provider unavailability; UP otherwise
     */
    @Override
    public Health health() {
        EmbeddingProbeSnapshot probeSnapshot = latestProbe;
        Health.Builder health = probeSnapshot.ready() ? Health.up() : Health.down();
        return health.withDetail("model", modelName)
                .withDetail("lifecycle", probeSnapshot.lifecycle())
                .withDetail("lastProbeDurationMs", probeSnapshot.durationMillis())
                .withDetail("consecutiveSlowProbes", probeSnapshot.consecutiveSlowProbes())
                .withDetail("consecutiveFailures", probeSnapshot.consecutiveFailures())
                .build();
    }

    private static long elapsedMillis(long probeStartNanos, long probeFinishNanos) {
        return Math.max(0L, (probeFinishNanos - probeStartNanos) / NANOS_PER_MILLISECOND);
    }

    private static boolean isRecoveryDue(EmbeddingProbeSnapshot snapshot, long currentNanos) {
        return !snapshot.hasRecoveryDeadline() || (currentNanos - snapshot.nextRecoveryProbeNanos()) >= 0L;
    }

    private static boolean affectsProviderHealth(EmbeddingServiceUnavailableException embeddingUnavailableException) {
        if (embeddingUnavailableException instanceof EmbeddingServiceTemporarilyUnavailableException temporaryFailure) {
            return temporaryFailure.providerContacted() && temporaryFailure.affectsProviderHealth();
        }
        return true;
    }

    private static String sanitizeForLog(String message) {
        return Objects.requireNonNullElse(message, "").replace("\r", "\\r").replace("\n", "\\n");
    }

    private void recordSuccess(long probeDurationMillis, boolean observeSlowLatency) {
        EmbeddingProbeSnapshot previousProbe;
        EmbeddingProbeSnapshot updatedProbe;
        synchronized (stateLock) {
            previousProbe = latestProbe;
            if (observeSlowLatency && probeDurationMillis > SLOW_PROBE_THRESHOLD_MILLIS) {
                int consecutiveSlowProbeCount = previousProbe.lifecycle() == EmbeddingProbeLifecycle.SLOW
                        ? previousProbe.consecutiveSlowProbes() + 1
                        : 1;
                updatedProbe = new EmbeddingProbeSnapshot(
                        EmbeddingProbeLifecycle.SLOW, probeDurationMillis, consecutiveSlowProbeCount, 0, 0, false, 0L);
            } else {
                updatedProbe = new EmbeddingProbeSnapshot(
                        EmbeddingProbeLifecycle.READY, probeDurationMillis, 0, 0, 0, false, 0L);
            }
            latestProbe = updatedProbe;
        }
        logSuccess(previousProbe, updatedProbe);
    }

    private void logSuccess(EmbeddingProbeSnapshot previousProbe, EmbeddingProbeSnapshot updatedProbe) {
        String logSafeModelName = sanitizeForLog(modelName);
        long probeDurationMillis = updatedProbe.durationMillis();
        int previousSlowProbeCount = previousProbe.consecutiveSlowProbes();
        int previousFailureCount = previousProbe.consecutiveFailures();

        if (updatedProbe.lifecycle() == EmbeddingProbeLifecycle.SLOW) {
            int consecutiveSlowProbeCount = updatedProbe.consecutiveSlowProbes();
            if (previousFailureCount > 0) {
                log.atInfo().log(() -> "event=embedding_model_probe_recovered outcome=success model="
                        + logSafeModelName + " durationMs=" + probeDurationMillis + " lifecycle="
                        + EmbeddingProbeLifecycle.SLOW + " previousFailures=" + previousFailureCount);
            } else if (consecutiveSlowProbeCount == 1) {
                log.atInfo().log(() -> "event=embedding_model_probe_slow outcome=success model="
                        + logSafeModelName + " durationMs=" + probeDurationMillis + " consecutiveSlowProbes="
                        + consecutiveSlowProbeCount);
            } else if (consecutiveSlowProbeCount == REPEATED_PROBE_ALERT_COUNT) {
                log.atWarn()
                        .log(() -> "event=embedding_model_probe_slow_loop outcome=success model="
                                + logSafeModelName + " durationMs=" + probeDurationMillis + " consecutiveSlowProbes="
                                + consecutiveSlowProbeCount);
            } else {
                log.atDebug().log(() -> "event=embedding_model_probe_slow outcome=success model="
                        + logSafeModelName + " durationMs=" + probeDurationMillis + " consecutiveSlowProbes="
                        + consecutiveSlowProbeCount);
            }
            return;
        }

        if (previousSlowProbeCount > 0 || previousFailureCount > 0) {
            log.atInfo().log(() -> "event=embedding_model_probe_recovered outcome=success model="
                    + logSafeModelName + " durationMs=" + probeDurationMillis + " previousSlowProbes="
                    + previousSlowProbeCount + " previousFailures=" + previousFailureCount);
        } else if (previousProbe.lifecycle() == EmbeddingProbeLifecycle.INITIALIZING) {
            log.atInfo().log(() -> "event=embedding_model_probe_ready outcome=success model=" + logSafeModelName
                    + " durationMs=" + probeDurationMillis);
        } else {
            log.atDebug().log(() -> "event=embedding_model_probe_ready outcome=success model=" + logSafeModelName
                    + " durationMs=" + probeDurationMillis);
        }
    }

    private void recordFailure(
            long probeDurationMillis,
            long observedAtNanos,
            EmbeddingServiceUnavailableException embeddingUnavailableException,
            boolean advanceRecoveryBackoff) {
        String logSafeModelName = sanitizeForLog(modelName);
        int consecutiveFailureCount;
        synchronized (stateLock) {
            EmbeddingProbeSnapshot previousProbe = latestProbe;
            boolean wasUnavailable = previousProbe.lifecycle() == EmbeddingProbeLifecycle.UNAVAILABLE;
            consecutiveFailureCount = previousProbe.consecutiveFailures() + 1;
            boolean shouldRemainHealthy = !advanceRecoveryBackoff
                    && previousProbe.ready()
                    && consecutiveFailureCount < REPEATED_PROBE_ALERT_COUNT;
            if (shouldRemainHealthy) {
                latestProbe = new EmbeddingProbeSnapshot(
                        previousProbe.lifecycle(),
                        probeDurationMillis,
                        previousProbe.consecutiveSlowProbes(),
                        consecutiveFailureCount,
                        previousProbe.recoveryAttempt(),
                        previousProbe.hasRecoveryDeadline(),
                        previousProbe.nextRecoveryProbeNanos());
            } else {
                int recoveryAttempt;
                long nextRecoveryProbeNanos;
                if (!wasUnavailable) {
                    recoveryAttempt = 1;
                    nextRecoveryProbeNanos =
                            observedAtNanos + TimeUnit.MILLISECONDS.toNanos(MIN_RECOVERY_BACKOFF_MILLIS);
                } else if (advanceRecoveryBackoff || !previousProbe.hasRecoveryDeadline()) {
                    recoveryAttempt = previousProbe.recoveryAttempt() + 1;
                    nextRecoveryProbeNanos =
                            observedAtNanos + TimeUnit.MILLISECONDS.toNanos(recoveryBackoffMillis(recoveryAttempt));
                } else {
                    recoveryAttempt = previousProbe.recoveryAttempt();
                    nextRecoveryProbeNanos = previousProbe.nextRecoveryProbeNanos();
                }
                latestProbe = new EmbeddingProbeSnapshot(
                        EmbeddingProbeLifecycle.UNAVAILABLE,
                        probeDurationMillis,
                        0,
                        consecutiveFailureCount,
                        recoveryAttempt,
                        true,
                        nextRecoveryProbeNanos);
            }
        }
        if (consecutiveFailureCount == 1) {
            log.atWarn()
                    .setCause(embeddingUnavailableException)
                    .log(() -> "event=embedding_model_probe_failed outcome=failure model=" + logSafeModelName
                            + " durationMs=" + probeDurationMillis + " consecutiveFailures=" + consecutiveFailureCount);
        } else if (consecutiveFailureCount == REPEATED_PROBE_ALERT_COUNT) {
            log.atWarn()
                    .setCause(embeddingUnavailableException)
                    .log(() -> "event=embedding_model_probe_failure_loop outcome=failure model=" + logSafeModelName
                            + " durationMs=" + probeDurationMillis + " consecutiveFailures=" + consecutiveFailureCount);
        } else {
            log.atDebug().log(() -> "event=embedding_model_probe_failed outcome=failure model="
                    + logSafeModelName + " durationMs=" + probeDurationMillis + " consecutiveFailures="
                    + consecutiveFailureCount);
        }
    }

    /** Describes the latest provider observation outcome without inferring remote engine state. */
    private enum EmbeddingProbeLifecycle {
        INITIALIZING,
        READY,
        SLOW,
        UNAVAILABLE
    }

    private record EmbeddingProbeSnapshot(
            EmbeddingProbeLifecycle lifecycle,
            long durationMillis,
            int consecutiveSlowProbes,
            int consecutiveFailures,
            int recoveryAttempt,
            boolean hasRecoveryDeadline,
            long nextRecoveryProbeNanos) {
        private static EmbeddingProbeSnapshot initializing() {
            return new EmbeddingProbeSnapshot(EmbeddingProbeLifecycle.INITIALIZING, 0L, 0, 0, 0, false, 0L);
        }

        private boolean ready() {
            return lifecycle == EmbeddingProbeLifecycle.READY || lifecycle == EmbeddingProbeLifecycle.SLOW;
        }
    }
}
