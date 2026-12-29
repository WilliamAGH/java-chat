package com.williamcallahan.javachat.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.williamcallahan.javachat.config.CacheConfig;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

/** Verifies lossless query-embedding caching, single-flight coalescing, and timeout accounting. */
class QueryEmbeddingCacheTest {
    private static final float[] EXPECTED_VECTOR = {0.1f, 0.2f, 0.3f};
    private static final float[] DISTINCT_CASE_VECTOR = {0.4f, 0.5f, 0.6f};
    private static final float[] DISTINCT_WHITESPACE_VECTOR = {0.7f, 0.8f, 0.9f};
    private static final Duration GENEROUS_STAGE_BUDGET = Duration.ofSeconds(60);

    @Test
    void cachesTrimmedQueryEmbeddingsWhilePreservingCaseAndInternalWhitespace() {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        EmbeddingModelKeepAlive embeddingModelKeepAlive = mock(EmbeddingModelKeepAlive.class);
        when(embeddingClient.embed(
                        eq(LlmGatewayTier.Purpose.SEARCH_QUERY_EMBEDDING),
                        any(String.class),
                        eq(LlmGatewayTier.LIVE),
                        any(Duration.class)))
                .thenReturn(EXPECTED_VECTOR)
                .thenReturn(DISTINCT_CASE_VECTOR)
                .thenReturn(DISTINCT_WHITESPACE_VECTOR);
        QueryEmbeddingCache cache = new QueryEmbeddingCache(
                embeddingClient,
                embeddingModelKeepAlive,
                new ConcurrentMapCacheManager(CacheConfig.QUERY_EMBEDDING_CACHE));

        float[] first = cache.resolveDenseVector("  \"A\".equals(\"A\")  ", generousDeadlineNanos());
        float[] trimmedHit = cache.resolveDenseVector("\"A\".equals(\"A\")", generousDeadlineNanos());
        float[] distinctCase = cache.resolveDenseVector("\"A\".equals(\"a\")", generousDeadlineNanos());
        float[] distinctWhitespace = cache.resolveDenseVector("\"a  b\"", generousDeadlineNanos());

        assertArrayEquals(EXPECTED_VECTOR, first);
        assertArrayEquals(EXPECTED_VECTOR, trimmedHit);
        assertArrayEquals(DISTINCT_CASE_VECTOR, distinctCase);
        assertArrayEquals(DISTINCT_WHITESPACE_VECTOR, distinctWhitespace);
        verify(embeddingClient, times(3))
                .embed(
                        eq(LlmGatewayTier.Purpose.SEARCH_QUERY_EMBEDDING),
                        any(String.class),
                        eq(LlmGatewayTier.LIVE),
                        any(Duration.class));
        verify(embeddingModelKeepAlive, times(3)).recordEmbeddingSuccess(any(Long.class));
    }

    @Test
    void coalescesConcurrentTrimmedEquivalentQueriesIntoOneSingleFlightCall()
            throws InterruptedException, ExecutionException, TimeoutException {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        EmbeddingModelKeepAlive embeddingModelKeepAlive = mock(EmbeddingModelKeepAlive.class);
        CountDownLatch embeddingDispatched = new CountDownLatch(1);
        CountDownLatch allowEmbeddingReturn = new CountDownLatch(1);
        AtomicInteger embeddingCalls = new AtomicInteger();
        when(embeddingClient.embed(
                        eq(LlmGatewayTier.Purpose.SEARCH_QUERY_EMBEDDING),
                        any(String.class),
                        eq(LlmGatewayTier.LIVE),
                        any(Duration.class)))
                .thenAnswer(invocation -> {
                    embeddingCalls.incrementAndGet();
                    embeddingDispatched.countDown();
                    assertTrue(allowEmbeddingReturn.await(5, TimeUnit.SECONDS));
                    return EXPECTED_VECTOR;
                });
        QueryEmbeddingCache cache = new QueryEmbeddingCache(
                embeddingClient,
                embeddingModelKeepAlive,
                new ConcurrentMapCacheManager(CacheConfig.QUERY_EMBEDDING_CACHE));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<float[]> firstSearch = CompletableFuture.supplyAsync(
                    () -> cache.resolveDenseVector("Java 25 Streams", generousDeadlineNanos()), executor);
            assertTrue(embeddingDispatched.await(5, TimeUnit.SECONDS));
            CompletableFuture<float[]> secondSearch = CompletableFuture.supplyAsync(
                    () -> cache.resolveDenseVector("  Java 25 Streams ", generousDeadlineNanos()), executor);
            TimeUnit.MILLISECONDS.sleep(100);
            allowEmbeddingReturn.countDown();

            assertArrayEquals(EXPECTED_VECTOR, firstSearch.get(5, TimeUnit.SECONDS));
            assertArrayEquals(EXPECTED_VECTOR, secondSearch.get(5, TimeUnit.SECONDS));
            assertEquals(1, embeddingCalls.get());
        }
    }

    @Test
    void doesNotRecordEmbeddingFailureOnCallerBudgetTimeoutAndWaiterWithBudgetRetries()
            throws InterruptedException, ExecutionException, TimeoutException {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        EmbeddingModelKeepAlive embeddingModelKeepAlive = mock(EmbeddingModelKeepAlive.class);
        CountDownLatch firstAttemptStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstAttempt = new CountDownLatch(1);
        AtomicInteger embeddingCalls = new AtomicInteger();
        when(embeddingClient.embed(
                        eq(LlmGatewayTier.Purpose.SEARCH_QUERY_EMBEDDING),
                        any(String.class),
                        eq(LlmGatewayTier.LIVE),
                        any(Duration.class)))
                .thenAnswer(invocation -> {
                    if (embeddingCalls.incrementAndGet() == 1) {
                        firstAttemptStarted.countDown();
                        assertTrue(releaseFirstAttempt.await(5, TimeUnit.SECONDS));
                        throw new OpenAiCompatibleEmbeddingClient.CallerBudgetTimeoutException(
                                "tight stage deadline", new TimeoutException("tight stage deadline"));
                    }
                    return EXPECTED_VECTOR;
                });
        QueryEmbeddingCache cache = new QueryEmbeddingCache(
                embeddingClient,
                embeddingModelKeepAlive,
                new ConcurrentMapCacheManager(CacheConfig.QUERY_EMBEDDING_CACHE));

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            long tightLeaderDeadlineNanos =
                    System.nanoTime() + Duration.ofSeconds(1).toNanos();
            CompletableFuture<float[]> tightLeader = CompletableFuture.supplyAsync(
                    () -> cache.resolveDenseVector("Java 25 streams", tightLeaderDeadlineNanos), executor);
            assertTrue(firstAttemptStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture<float[]> patientWaiter = CompletableFuture.supplyAsync(
                    () -> cache.resolveDenseVector("Java 25 streams", generousDeadlineNanos()), executor);
            TimeUnit.MILLISECONDS.sleep(100);
            releaseFirstAttempt.countDown();

            ExecutionException leaderFailure =
                    assertThrows(ExecutionException.class, () -> tightLeader.get(5, TimeUnit.SECONDS));
            EmbeddingServiceTemporarilyUnavailableException timeoutFailure =
                    assertInstanceOf(EmbeddingServiceTemporarilyUnavailableException.class, leaderFailure.getCause());
            assertFalse(timeoutFailure.affectsProviderHealth());
            assertArrayEquals(EXPECTED_VECTOR, patientWaiter.get(5, TimeUnit.SECONDS));
            assertEquals(2, embeddingCalls.get());
            verify(embeddingModelKeepAlive, never()).recordEmbeddingFailure(any(Long.class), any());
        }
    }

    private static long generousDeadlineNanos() {
        return System.nanoTime() + GENEROUS_STAGE_BUDGET.toNanos();
    }
}
