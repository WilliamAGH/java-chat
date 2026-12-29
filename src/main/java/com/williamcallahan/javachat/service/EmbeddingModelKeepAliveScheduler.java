package com.williamcallahan.javachat.service;

import java.util.Objects;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Schedules a single startup embedding check and backoff-gated recovery checks in server processes.
 *
 * <p>CLI ingestion processes retain the health contributor but never add background embedding
 * traffic while their batch workload is active.</p>
 */
@Component
@Profile("!cli & !cli-github")
public final class EmbeddingModelKeepAliveScheduler {
    static final long STARTUP_PROBE_DELAY_MILLIS = 5_000L;
    static final long RECOVERY_CHECK_INTERVAL_MILLIS = 60_000L;

    private final EmbeddingModelKeepAlive embeddingModelKeepAlive;

    /**
     * Creates the scheduler for the server's embedding health contributor.
     */
    public EmbeddingModelKeepAliveScheduler(EmbeddingModelKeepAlive embeddingModelKeepAlive) {
        this.embeddingModelKeepAlive = Objects.requireNonNull(embeddingModelKeepAlive, "embeddingModelKeepAlive");
    }

    /**
     * Runs the initial startup probe once and checks due exponential-backoff recovery probes.
     *
     * <p>Once health is READY or SLOW, ticks return without contacting the embedding provider.</p>
     */
    @Scheduled(initialDelay = STARTUP_PROBE_DELAY_MILLIS, fixedDelay = RECOVERY_CHECK_INTERVAL_MILLIS)
    public void checkEmbeddingModelAvailability() {
        embeddingModelKeepAlive.probeIfDue();
    }
}
