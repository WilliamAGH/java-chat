package com.williamcallahan.javachat.service;

import com.williamcallahan.javachat.config.CacheConfig;
import com.williamcallahan.javachat.support.AsciiTextNormalizer;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

/**
 * Caches normalized query embeddings with single-flight coalescing across concurrent searches.
 *
 * <p>Callers whose own stage deadline is shorter than the live embedding ceiling never flip global
 * embedding health when they time out, and waiters with remaining budget retry if an earlier
 * leader failed on a tighter deadline.</p>
 */
final class QueryEmbeddingCache {
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");
    private static final Duration LIVE_EMBEDDING_TIMEOUT_CEILING = Duration.ofSeconds(15);

    private final EmbeddingClient embeddingClient;
    private final EmbeddingModelKeepAlive embeddingModelKeepAlive;
    private final Cache backingCache;
    private final ConcurrentMap<String, CompletableFuture<float[]>> inFlightEmbeddings = new ConcurrentHashMap<>();

    QueryEmbeddingCache(
            EmbeddingClient embeddingClient,
            EmbeddingModelKeepAlive embeddingModelKeepAlive,
            CacheManager cacheManager) {
        this.embeddingClient = Objects.requireNonNull(embeddingClient, "embeddingClient");
        this.embeddingModelKeepAlive = Objects.requireNonNull(embeddingModelKeepAlive, "embeddingModelKeepAlive");
        CacheManager configuredCacheManager = Objects.requireNonNull(cacheManager, "cacheManager");
        this.backingCache = Objects.requireNonNull(
                configuredCacheManager.getCache(CacheConfig.QUERY_EMBEDDING_CACHE), "queryEmbeddingCache");
    }

    float[] resolveDenseVector(String query, long stageDeadlineNanos) {
        String cacheKey = cacheKey(query);
        float[] cachedVector = backingCache.get(cacheKey, float[].class);
        if (cachedVector != null) {
            return cachedVector.clone();
        }
        while (true) {
            CompletableFuture<float[]> ownedEmbedding = new CompletableFuture<>();
            CompletableFuture<float[]> existingEmbedding = inFlightEmbeddings.putIfAbsent(cacheKey, ownedEmbedding);
            if (existingEmbedding != null) {
                try {
                    return awaitInFlightEmbedding(existingEmbedding, stageDeadlineNanos)
                            .clone();
                } catch (EmbeddingServiceTemporarilyUnavailableException inFlightFailure) {
                    if (hasRemainingStageBudget(stageDeadlineNanos) && causedByTimeout(inFlightFailure)) {
                        // The coalesced attempt timed out on its owner's tighter stage deadline; this
                        // waiter still owns budget, so evict the dead future and retry as leader.
                        inFlightEmbeddings.remove(cacheKey, existingEmbedding);
                        continue;
                    }
                    throw inFlightFailure;
                }
            }
            try {
                float[] completedDuringAdmission = backingCache.get(cacheKey, float[].class);
                if (completedDuringAdmission != null) {
                    ownedEmbedding.complete(completedDuringAdmission);
                    return completedDuringAdmission.clone();
                }
                float[] embeddedVector = fetchDenseVector(query, stageDeadlineNanos);
                float[] storedVector = embeddedVector.clone();
                backingCache.put(cacheKey, storedVector);
                ownedEmbedding.complete(storedVector);
                return embeddedVector;
            } catch (RuntimeException | Error embeddingFailure) {
                ownedEmbedding.completeExceptionally(embeddingFailure);
                throw embeddingFailure;
            } finally {
                inFlightEmbeddings.remove(cacheKey, ownedEmbedding);
            }
        }
    }

    private float[] fetchDenseVector(String query, long stageDeadlineNanos) {
        Duration embeddingBudget = Duration.ofNanos(Math.max(0L, stageDeadlineNanos - System.nanoTime()));
        boolean callerBudgetConstrained = embeddingBudget.compareTo(LIVE_EMBEDDING_TIMEOUT_CEILING) < 0;
        long embeddingStartNanos = System.nanoTime();
        float[] denseVector;
        try {
            denseVector = embeddingClient.embed(
                    LlmGatewayTier.Purpose.SEARCH_QUERY_EMBEDDING, query, LlmGatewayTier.LIVE, embeddingBudget);
        } catch (EmbeddingServiceUnavailableException embeddingUnavailableException) {
            if (!isCallerBudgetTimeout(embeddingUnavailableException, callerBudgetConstrained)) {
                embeddingModelKeepAlive.recordEmbeddingFailure(
                        TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - embeddingStartNanos)),
                        embeddingUnavailableException);
            }
            throw embeddingUnavailableException;
        }
        embeddingModelKeepAlive.recordEmbeddingSuccess(
                TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - embeddingStartNanos)));
        return denseVector;
    }

    private static float[] awaitInFlightEmbedding(
            CompletableFuture<float[]> inFlightEmbedding, long stageDeadlineNanos) {
        long remainingNanos = stageDeadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            String failureMessage = "Gateway embedding request deadline elapsed locally";
            throw new OpenAiCompatibleEmbeddingClient.CallerBudgetTimeoutException(
                    failureMessage, new TimeoutException(failureMessage));
        }
        try {
            return inFlightEmbedding.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new EmbeddingServiceTemporarilyUnavailableException(
                    "Interrupted while awaiting in-flight query embedding", interruptedException);
        } catch (TimeoutException timeoutException) {
            throw new OpenAiCompatibleEmbeddingClient.CallerBudgetTimeoutException(
                    "Gateway embedding request exceeded the whole-operation deadline", timeoutException);
        } catch (ExecutionException executionException) {
            Throwable failureCause = executionException.getCause();
            if (failureCause instanceof EmbeddingServiceUnavailableException embeddingFailure) {
                throw embeddingFailure;
            }
            if (failureCause instanceof Error errorFailure) {
                throw errorFailure;
            }
            throw new EmbeddingServiceUnavailableException("In-flight query embedding failed", failureCause);
        }
    }

    private String cacheKey(String query) {
        String modelKey = Objects.requireNonNullElse(embeddingClient.modelName(), "");
        String collapsed = WHITESPACE_RUN.matcher(query.trim()).replaceAll(" ");
        return modelKey + "\u0000" + AsciiTextNormalizer.toLowerAscii(collapsed);
    }

    private static boolean hasRemainingStageBudget(long stageDeadlineNanos) {
        return stageDeadlineNanos - System.nanoTime() > 0L;
    }

    private static boolean isCallerBudgetTimeout(
            EmbeddingServiceUnavailableException embeddingUnavailableException, boolean callerBudgetConstrained) {
        return (embeddingUnavailableException instanceof EmbeddingServiceTemporarilyUnavailableException temporary
                        && !temporary.affectsProviderHealth())
                || (callerBudgetConstrained && causedByTimeout(embeddingUnavailableException));
    }

    private static boolean causedByTimeout(Throwable failure) {
        Set<Throwable> visitedFailures = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable currentFailure = failure;
        while (currentFailure != null && visitedFailures.add(currentFailure)) {
            if (currentFailure instanceof TimeoutException) {
                return true;
            }
            currentFailure = currentFailure.getCause();
        }
        return false;
    }
}
