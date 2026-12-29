package com.williamcallahan.javachat.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.benmanes.caffeine.cache.Policy;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;

/** Verifies caches are size-bounded with per-cache TTLs and never cleared on a global schedule. */
class CacheConfigTest {

    private static final List<String> EXPECTED_CACHE_NAMES = List.of(
            CacheConfig.RERANKER_CACHE,
            CacheConfig.ENRICHMENT_CACHE,
            CacheConfig.QUERY_ENRICHMENT_CACHE,
            CacheConfig.LESSON_ENRICHMENT_CACHE,
            CacheConfig.QUERY_EMBEDDING_CACHE,
            CacheConfig.CHAT_CACHE);

    @Test
    void registersBoundedTtlCaffeineCachesWithoutGlobalClearSchedule() {
        List<Method> scheduledMethods = Arrays.stream(CacheConfig.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .toList();
        assertTrue(scheduledMethods.isEmpty());

        try (AnnotationConfigApplicationContext applicationContext =
                new AnnotationConfigApplicationContext(CacheConfig.class)) {
            CacheManager cacheManager = applicationContext.getBean(CacheManager.class);
            for (String cacheName : EXPECTED_CACHE_NAMES) {
                Cache cache = cacheManager.getCache(cacheName);
                CaffeineCache caffeineCache = assertInstanceOf(CaffeineCache.class, cache);
                Policy<Object, Object> policy = caffeineCache.getNativeCache().policy();
                Optional<Policy.Eviction<Object, Object>> eviction = policy.eviction();
                Optional<Policy.FixedExpiration<Object, Object>> expiration = policy.expireAfterWrite();
                assertTrue(eviction.isPresent());
                assertTrue(eviction.orElseThrow().getMaximum() > 0L);
                assertTrue(expiration.isPresent());
                assertTrue(expiration.orElseThrow().getExpiresAfter(java.util.concurrent.TimeUnit.SECONDS) > 0L);
            }

            CaffeineCache lessonCache =
                    assertInstanceOf(CaffeineCache.class, cacheManager.getCache(CacheConfig.LESSON_ENRICHMENT_CACHE));
            assertEquals(
                    Duration.ofHours(24).toSeconds(),
                    lessonCache
                            .getNativeCache()
                            .policy()
                            .expireAfterWrite()
                            .orElseThrow()
                            .getExpiresAfter(java.util.concurrent.TimeUnit.SECONDS));

            CaffeineCache queryEmbeddingCache =
                    assertInstanceOf(CaffeineCache.class, cacheManager.getCache(CacheConfig.QUERY_EMBEDDING_CACHE));
            assertEquals(
                    Duration.ofHours(1).toSeconds(),
                    queryEmbeddingCache
                            .getNativeCache()
                            .policy()
                            .expireAfterWrite()
                            .orElseThrow()
                            .getExpiresAfter(java.util.concurrent.TimeUnit.SECONDS));
        }
    }
}
