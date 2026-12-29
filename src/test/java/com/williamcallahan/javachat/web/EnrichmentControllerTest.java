package com.williamcallahan.javachat.web;

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.williamcallahan.javachat.config.AppProperties;
import com.williamcallahan.javachat.config.CacheConfig;
import com.williamcallahan.javachat.config.WebMvcConfig;
import com.williamcallahan.javachat.model.Enrichment;
import com.williamcallahan.javachat.service.EnrichmentService;
import com.williamcallahan.javachat.service.QueryEnrichmentService;
import com.williamcallahan.javachat.service.RetrievalService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Verifies enrichment endpoints delegate to cached query enrichment with lossless keys.
 */
@WebMvcTest(controllers = EnrichmentController.class)
@Import({
    AppProperties.class,
    WebMvcConfig.class,
    QueryEnrichmentService.class,
    EnrichmentControllerTest.TestCacheConfiguration.class
})
@org.springframework.test.context.TestPropertySource(properties = "app.docs.jdk-version=24")
@org.springframework.security.test.context.support.WithMockUser
class EnrichmentControllerTest {

    /** Supplies an in-memory cache manager for query-enrichment controller tests without enabling scheduling. */
    @TestConfiguration
    static class TestCacheConfiguration {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager(CacheConfig.QUERY_ENRICHMENT_CACHE);
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    CacheManager cacheManager;

    @MockitoBean
    RetrievalService retrievalService;

    @MockitoBean
    EnrichmentService enrichmentService;

    private static Enrichment withItems(List<String> hints, List<String> reminders, List<String> background) {
        Enrichment e = new Enrichment();
        e.setHints(hints);
        e.setReminders(reminders);
        e.setBackground(background);
        return e;
    }

    @Test
    void enrich_filters_empty_strings_and_whitespace_default_path() throws Exception {
        cacheManager.getCache(CacheConfig.QUERY_ENRICHMENT_CACHE).clear();
        given(retrievalService.retrieve(any())).willReturn(List.of());
        given(enrichmentService.enrich(any(), any(), any()))
                .willReturn(withItems(List.of("  ", "Tip"), List.of("", "Remember"), List.of("  Background  ", " \t")));

        mvc.perform(get("/api/enrich").param("q", "test-default"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("Tip")))
                .andExpect(jsonPath("$.hints", not(hasItem(""))))
                .andExpect(jsonPath("$.reminders", contains("Remember")))
                .andExpect(jsonPath("$.background", contains("Background")));
    }

    @Test
    void enrich_filters_empty_strings_and_whitespace_chat_alias() throws Exception {
        cacheManager.getCache(CacheConfig.QUERY_ENRICHMENT_CACHE).clear();
        given(retrievalService.retrieve(any())).willReturn(List.of());
        given(enrichmentService.enrich(any(), any(), any()))
                .willReturn(withItems(
                        List.of(" ", "Use streams"),
                        List.of("  ", "Prefer Optional.ofNullable"),
                        List.of(" ", "Docs")));

        mvc.perform(get("/api/chat/enrich").param("q", "test-alias"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("Use streams")))
                .andExpect(jsonPath("$.reminders", contains("Prefer Optional.ofNullable")))
                .andExpect(jsonPath("$.background", contains("Docs")))
                .andExpect(jsonPath("$.hints", everyItem(not(blankOrNullString()))));
    }

    @Test
    void enrichCachesTrimmedQueryWhilePreservingCaseAndInternalWhitespace() throws Exception {
        cacheManager.getCache(CacheConfig.QUERY_ENRICHMENT_CACHE).clear();
        given(retrievalService.retrieve(any())).willReturn(List.of());
        given(enrichmentService.enrich(any(), any(), any()))
                .willReturn(withItems(List.of("exact"), List.of("Immutable"), List.of("Java 24")))
                .willReturn(withItems(List.of("lowercase"), List.of("Immutable"), List.of("Java 24")))
                .willReturn(withItems(List.of("double-space"), List.of("Immutable"), List.of("Java 24")));

        mvc.perform(get("/api/enrich").param("q", "  \"A\".equals(\"A\")  "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("exact")));
        mvc.perform(get("/api/chat/enrich").param("q", "\"A\".equals(\"A\")"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("exact")));
        mvc.perform(get("/api/enrich").param("q", "\"A\".equals(\"a\")"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("lowercase")));
        mvc.perform(get("/api/enrich").param("q", "\"A\".equals(\"A\"  )"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hints", contains("double-space")));

        verify(retrievalService, times(3)).retrieve(any());
        verify(enrichmentService, times(3)).enrich(any(), any(), any());
    }
}
