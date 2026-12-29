package com.williamcallahan.javachat.service;

import com.williamcallahan.javachat.config.CacheConfig;
import com.williamcallahan.javachat.model.Enrichment;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

/**
 * Orchestrates retrieval-backed query enrichment with pre-retrieval caching.
 *
 * <p>Keys entries by JDK version and trimmed query text while preserving case and internal
 * whitespace so distinct Java identifiers and quoted literals never collide.</p>
 */
@Service
public class QueryEnrichmentService {
    private static final int MAX_ENRICHMENT_SNIPPETS = 6;

    private final RetrievalService retrievalService;
    private final EnrichmentService enrichmentService;
    private final String jdkVersion;
    private final Cache queryEnrichmentCache;

    /**
     * Creates the query enrichment orchestrator backed by retrieval, LLM enrichment, and cache storage.
     */
    public QueryEnrichmentService(
            RetrievalService retrievalService,
            EnrichmentService enrichmentService,
            @Value("${app.docs.jdk-version}") String jdkVersion,
            CacheManager cacheManager) {
        this.retrievalService = Objects.requireNonNull(retrievalService, "retrievalService");
        this.enrichmentService = Objects.requireNonNull(enrichmentService, "enrichmentService");
        this.jdkVersion = Objects.requireNonNull(jdkVersion, "jdkVersion");
        CacheManager configuredCacheManager = Objects.requireNonNull(cacheManager, "cacheManager");
        this.queryEnrichmentCache = Objects.requireNonNull(
                configuredCacheManager.getCache(CacheConfig.QUERY_ENRICHMENT_CACHE), "queryEnrichmentCache");
    }

    /**
     * Returns sanitized enrichment markers for a query, checking the cache before retrieval runs.
     */
    public Enrichment enrich(String query) {
        String trimmedQuery = query == null ? "" : query.trim();
        String cacheKey = jdkVersion + "\u0000" + trimmedQuery;
        if (!trimmedQuery.isEmpty()) {
            Enrichment cachedEnrichment = queryEnrichmentCache.get(cacheKey, Enrichment.class);
            if (cachedEnrichment != null) {
                return cachedEnrichment;
            }
        }
        var docs = retrievalService.retrieve(query);
        List<String> snippets = docs.stream()
                .map(doc -> doc.getText())
                .limit(MAX_ENRICHMENT_SNIPPETS)
                .toList();
        Enrichment sanitized =
                enrichmentService.enrich(query, jdkVersion, snippets).sanitized();
        if (!trimmedQuery.isEmpty()) {
            queryEnrichmentCache.put(cacheKey, sanitized);
        }
        return sanitized;
    }
}
