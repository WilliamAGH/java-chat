package com.williamcallahan.javachat.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.List;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCache;
import org.springframework.cache.support.SimpleCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Configures size-bounded, TTL-expiring Caffeine caches without global periodic clears.
 *
 * <p>Retains {@link EnableScheduling} because background Qdrant and embedding recovery tasks rely
 * on Spring's scheduling infrastructure.</p>
 */
@Configuration
@EnableCaching
@EnableScheduling
public class CacheConfig {
    /** Cache storing reranked document lists keyed by query, candidate hashes, and limit. */
    public static final String RERANKER_CACHE = "reranker-cache";

    /** Cache storing LLM enrichment results keyed by query, JDK version, and context snippets. */
    public static final String ENRICHMENT_CACHE = "enrichment-cache";

    /** Cache storing query-endpoint enrichment responses before documentation retrieval runs. */
    public static final String QUERY_ENRICHMENT_CACHE = "query-enrichment-cache";

    /** Cache storing deterministic guided-lesson enrichment responses before retrieval runs. */
    public static final String LESSON_ENRICHMENT_CACHE = "lesson-enrichment-cache";

    /** Cache storing dense query embedding vectors keyed by model and normalized query text. */
    public static final String QUERY_EMBEDDING_CACHE = "query-embedding-cache";

    /** Reserved cache name retained with bounded defaults for chat cache callers. */
    public static final String CHAT_CACHE = "chat-cache";

    private static final long RERANKER_CACHE_MAX_SIZE = 512L;
    private static final Duration RERANKER_CACHE_TTL = Duration.ofMinutes(15);
    private static final long ENRICHMENT_CACHE_MAX_SIZE = 256L;
    private static final Duration ENRICHMENT_CACHE_TTL = Duration.ofHours(6);
    private static final long QUERY_ENRICHMENT_CACHE_MAX_SIZE = 256L;
    private static final Duration QUERY_ENRICHMENT_CACHE_TTL = Duration.ofHours(1);
    private static final long LESSON_ENRICHMENT_CACHE_MAX_SIZE = 128L;
    private static final Duration LESSON_ENRICHMENT_CACHE_TTL = Duration.ofHours(24);
    // 512 entries * 2560 floats * 4 bytes stays near 5 MB for the 512 MB container budget.
    private static final long QUERY_EMBEDDING_CACHE_MAX_SIZE = 512L;
    private static final Duration QUERY_EMBEDDING_CACHE_TTL = Duration.ofHours(1);
    private static final long CHAT_CACHE_MAX_SIZE = 256L;
    private static final Duration CHAT_CACHE_TTL = Duration.ofMinutes(15);

    /**
     * Creates cache configuration.
     */
    public CacheConfig() {}

    /**
     * Registers bounded per-TTL Caffeine caches for application services.
     *
     * @return cache manager containing each configured cache
     */
    @Bean
    public CacheManager cacheManager() {
        SimpleCacheManager cacheManager = new SimpleCacheManager();
        cacheManager.setCaches(List.of(
                boundedCache(RERANKER_CACHE, RERANKER_CACHE_MAX_SIZE, RERANKER_CACHE_TTL),
                boundedCache(ENRICHMENT_CACHE, ENRICHMENT_CACHE_MAX_SIZE, ENRICHMENT_CACHE_TTL),
                boundedCache(QUERY_ENRICHMENT_CACHE, QUERY_ENRICHMENT_CACHE_MAX_SIZE, QUERY_ENRICHMENT_CACHE_TTL),
                boundedCache(LESSON_ENRICHMENT_CACHE, LESSON_ENRICHMENT_CACHE_MAX_SIZE, LESSON_ENRICHMENT_CACHE_TTL),
                boundedCache(QUERY_EMBEDDING_CACHE, QUERY_EMBEDDING_CACHE_MAX_SIZE, QUERY_EMBEDDING_CACHE_TTL),
                boundedCache(CHAT_CACHE, CHAT_CACHE_MAX_SIZE, CHAT_CACHE_TTL)));
        return cacheManager;
    }

    private static Cache boundedCache(String cacheName, long maxSize, Duration expireAfterWrite) {
        return new CaffeineCache(
                cacheName,
                Caffeine.newBuilder()
                        .maximumSize(maxSize)
                        .expireAfterWrite(expireAfterWrite)
                        .build());
    }
}
