package com.williamcallahan.javachat.web;

import com.williamcallahan.javachat.model.Enrichment;
import com.williamcallahan.javachat.service.QueryEnrichmentService;
import jakarta.annotation.security.PermitAll;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes enrichment marker generation backed by cached retrieval and enrichment orchestration.
 */
@RestController
@PermitAll
@PreAuthorize("permitAll()")
public class EnrichmentController {
    private final QueryEnrichmentService queryEnrichmentService;

    /**
     * Creates the enrichment controller delegating query enrichment to the application service.
     */
    public EnrichmentController(QueryEnrichmentService queryEnrichmentService) {
        this.queryEnrichmentService = queryEnrichmentService;
    }

    /**
     * Returns enrichment markers for a query using retrieved context snippets.
     */
    @GetMapping("/api/enrich")
    public Enrichment enrich(@RequestParam("q") String query) {
        return queryEnrichmentService.enrich(query);
    }

    // New alias for consistent naming with chat routes
    /**
     * Provides the chat-aligned alias for enrichment generation.
     */
    @GetMapping("/api/chat/enrich")
    public Enrichment chatEnrich(@RequestParam("q") String query) {
        return enrich(query);
    }
}
