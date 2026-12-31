package com.williamcallahan.javachat.service;

import com.openai.core.http.Headers;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;

/**
 * Defines the request tiers and gateway transport header contracts understood by the LLM gateway.
 *
 * <p>Live user-facing work uses {@link #LIVE}. Background ingestion and scheduled
 * embedding probes use {@link #BATCH} so live requests keep reserved capacity.</p>
 */
public enum LlmGatewayTier {
    /** User-facing request tier with production reserved capacity. */
    LIVE("production-z"),

    /** Background request tier for ingestion, backfills, and scheduled probes. */
    BATCH("batch");

    /** HTTP header used by the gateway to classify request capacity. */
    public static final String REQUEST_TIER_HEADER = "X-Tier";
    /** HTTP header used by the gateway to attribute the request workload. */
    public static final String REQUEST_WORKLOAD_HEADER = "X-User-ID";
    /** HTTP header conveying the caller's remaining end-to-end budget in milliseconds. */
    public static final String REQUEST_CALLER_BUDGET_HEADER = "X-LGW-Caller-Budget-Ms";
    /** HTTP header conveying the caller's first-byte streaming budget in seconds. */
    public static final String REQUEST_FIRST_BYTE_BUDGET_HEADER = "X-LGW-First-Byte-Budget-S";
    /** HTTP header declaring a reusable prompt-prefix family for warm KV-cache routing. */
    public static final String REQUEST_AFFINITY_KEY_HEADER = "X-LGW-Affinity-Key";
    /** HTTP response header sent by the gateway when callers must not retry a failed request. */
    public static final String RESPONSE_SHOULD_RETRY_HEADER = "x-should-retry";

    private static final Duration CALLER_BUDGET_HEADROOM = Duration.ofSeconds(1);
    private static final int CALLER_BUDGET_HEADROOM_DIVISOR = 2;
    private static final int MILLISECONDS_PER_SECOND_SCALE = 3;

    private final String requestHeader;

    LlmGatewayTier(String requestHeader) {
        this.requestHeader = requestHeader;
    }

    /**
     * Returns the gateway header payload for this request tier.
     *
     * @return header payload sent in {@link #REQUEST_TIER_HEADER}
     */
    public String requestHeader() {
        return requestHeader;
    }

    /** Returns the stable Java Chat workload label for this request tier. */
    public String workloadHeader(Purpose purpose) {
        return "java-chat:" + java.util.Objects.requireNonNull(purpose, "purpose").label + ":"
                + (this == LIVE ? "live" : "batch");
    }

    /**
     * Formats {@value #REQUEST_CALLER_BUDGET_HEADER} from a positive caller timeout, holding back
     * bounded return headroom (at most half the timeout) so the gateway stops before the client disconnects.
     *
     * @param requestTimeout caller-owned whole-request timeout
     * @return positive millisecond budget header value, or empty when timeout is non-positive
     */
    public static Optional<String> callerBudgetMillis(Duration requestTimeout) {
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()) {
            return Optional.empty();
        }
        Duration halfTimeout = requestTimeout.dividedBy(CALLER_BUDGET_HEADROOM_DIVISOR);
        Duration headroom = CALLER_BUDGET_HEADROOM.compareTo(halfTimeout) <= 0 ? CALLER_BUDGET_HEADROOM : halfTimeout;
        long budgetMillis = requestTimeout.minus(headroom).toMillis();
        return budgetMillis > 0 ? Optional.of(Long.toString(budgetMillis)) : Optional.empty();
    }

    /**
     * Formats {@value #REQUEST_FIRST_BYTE_BUDGET_HEADER} in decimal seconds from a positive timeout.
     *
     * @param firstByteTimeout caller-owned first-byte deadline
     * @return decimal seconds string, or empty when timeout is non-positive
     */
    public static Optional<String> firstByteBudgetSeconds(Duration firstByteTimeout) {
        if (firstByteTimeout == null || firstByteTimeout.isZero() || firstByteTimeout.isNegative()) {
            return Optional.empty();
        }
        long budgetMillis = firstByteTimeout.toMillis();
        if (budgetMillis <= 0) {
            return Optional.empty();
        }
        return Optional.of(BigDecimal.valueOf(budgetMillis, MILLISECONDS_PER_SECOND_SCALE)
                .stripTrailingZeros()
                .toPlainString());
    }

    /**
     * Reports whether response headers explicitly instruct callers not to retry ({@code x-should-retry: false}).
     *
     * @param responseHeaders HTTP headers returned by the gateway or upstream SDK
     * @return true when retry is explicitly forbidden
     */
    public static boolean forbidsRetry(Headers responseHeaders) {
        if (responseHeaders == null) {
            return false;
        }
        for (String headerValue : responseHeaders.values(RESPONSE_SHOULD_RETRY_HEADER)) {
            if (headerValue != null && "false".equalsIgnoreCase(headerValue.trim())) {
                return true;
            }
        }
        return false;
    }

    /** Identifies the application job independently of its wire protocol and capacity tier. */
    public enum Purpose {
        /** Answers a chat question. */
        CHAT_ANSWER("chatAnswer"),
        /** Generates a guided lesson. */
        GUIDED_LEARNING("guidedLearning"),
        /** Enriches rendered markdown. */
        MARKDOWN_ENRICHMENT("markdownEnrichment"),
        /** Ranks retrieved search candidates. */
        SEARCH_RERANK("searchRerank"),
        /** Embeds a live retrieval query. */
        SEARCH_QUERY_EMBEDDING("searchQueryEmbedding"),
        /** Embeds content supplied directly to the batch executor. */
        CONTENT_INDEX_EMBEDDING("contentIndexEmbedding"),
        /** Indexes repository source files. */
        REPOSITORY_INDEX_EMBEDDING("repositoryIndexEmbedding"),
        /** Indexes documentation. */
        DOCUMENTATION_INDEX_EMBEDDING("documentationIndexEmbedding"),
        /** Indexes book content. */
        BOOK_INDEX_EMBEDDING("bookIndexEmbedding"),
        /** Indexes articles. */
        ARTICLE_INDEX_EMBEDDING("articleIndexEmbedding"),
        /** Indexes PDF content. */
        PDF_INDEX_EMBEDDING("pdfIndexEmbedding"),
        /** Keeps the embedding model resident. */
        EMBEDDING_WARMUP("embeddingWarmup");

        private final String label;

        Purpose(String label) {
            this.label = label;
        }
    }
}
