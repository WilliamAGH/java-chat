package com.williamcallahan.javachat.web;

import com.williamcallahan.javachat.config.CacheConfig;
import com.williamcallahan.javachat.model.Enrichment;
import com.williamcallahan.javachat.service.EnrichmentService;
import com.williamcallahan.javachat.service.RetrievalService;
import com.williamcallahan.javachat.support.AsciiTextNormalizer;
import jakarta.annotation.security.PermitAll;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes enrichment marker generation backed by retrieval and enrichment services.
 */
@RestController
@PermitAll
@PreAuthorize("permitAll()")
public class EnrichmentController {
    private static final int MAX_ENRICHMENT_SNIPPETS = 6;
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");

    private final RetrievalService retrievalService;
    private final EnrichmentService enrichmentService;
    private final String jdkVersion;
    private final Cache queryEnrichmentCache;

    /**
     * Creates the enrichment controller using retrieval for context and a service to synthesize enrichment markers.
     */
    public EnrichmentController(
            RetrievalService retrievalService,
            EnrichmentService enrichmentService,
            @Value("${app.docs.jdk-version}") String jdkVersion,
            CacheManager cacheManager) {
        this.retrievalService = retrievalService;
        this.enrichmentService = enrichmentService;
        this.jdkVersion = jdkVersion;
        CacheManager configuredCacheManager = Objects.requireNonNull(cacheManager, "cacheManager");
        this.queryEnrichmentCache = Objects.requireNonNull(
                configuredCacheManager.getCache(CacheConfig.QUERY_ENRICHMENT_CACHE), "queryEnrichmentCache");
    }

    /**
     * Returns enrichment markers for a query using retrieved context snippets.
     *
     * <p>Looks up a normalized query key before calling retrieval so repeat requests skip embedding,
     * vector search, reranking, and LLM enrichment calls.</p>
     */
    @GetMapping("/api/enrich")
    public Enrichment enrich(@RequestParam("q") String query) {
        String normalizedQuery = normalizeQueryKey(query);
        String cacheKey = jdkVersion + "\u0000" + normalizedQuery;
        if (!normalizedQuery.isEmpty()) {
            Enrichment cachedEnrichment = queryEnrichmentCache.get(cacheKey, Enrichment.class);
            if (cachedEnrichment != null) {
                return cachedEnrichment;
            }
        }
        var docs = retrievalService.retrieve(query);
        List<String> snippets = docs.stream()
                .map(doc -> doc.getText())
                .limit(MAX_ENRICHMENT_SNIPPETS)
                .collect(Collectors.toList());
        Enrichment sanitized =
                enrichmentService.enrich(query, jdkVersion, snippets).sanitized();
        if (!normalizedQuery.isEmpty()) {
            queryEnrichmentCache.put(cacheKey, sanitized);
        }
        return sanitized;
    }

    // New alias for consistent naming with chat routes
    /**
     * Provides the chat-aligned alias for enrichment generation.
     */
    @GetMapping("/api/chat/enrich")
    public Enrichment chatEnrich(@RequestParam("q") String query) {
        return enrich(query);
    }

    private static String normalizeQueryKey(String query) {
        if (query == null) {
            return "";
        }
        String collapsed = WHITESPACE_RUN.matcher(query.trim()).replaceAll(" ");
        return AsciiTextNormalizer.toLowerAscii(collapsed);
    }
}
