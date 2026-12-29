package com.williamcallahan.javachat.web;

import static com.williamcallahan.javachat.web.SseConstants.STATUS_CODE_RETRIEVAL_TIMEOUT;
import static com.williamcallahan.javachat.web.SseConstants.STATUS_STAGE_RETRIEVAL;

import com.williamcallahan.javachat.application.streaming.ReportedStreamingFailure;
import com.williamcallahan.javachat.config.AppProperties;
import com.williamcallahan.javachat.config.RetrievalAugmentationConfig;
import com.williamcallahan.javachat.domain.errors.ApiResponse;
import com.williamcallahan.javachat.model.Citation;
import com.williamcallahan.javachat.model.Enrichment;
import com.williamcallahan.javachat.model.GuidedLesson;
import com.williamcallahan.javachat.service.ChatMemoryService;
import com.williamcallahan.javachat.service.ConfiguredProviderTemporarilyUnavailableException;
import com.williamcallahan.javachat.service.GuidedLearningService;
import com.williamcallahan.javachat.service.LlmGatewayTier;
import com.williamcallahan.javachat.service.MarkdownService;
import com.williamcallahan.javachat.service.OpenAIStreamingService;
import com.williamcallahan.javachat.service.RetrievalService;
import com.williamcallahan.javachat.support.StructuredLogValue;
import jakarta.annotation.security.PermitAll;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Exposes guided learning endpoints for lesson metadata, citations, enrichment, and streaming lesson content.
 */
@RestController
@RequestMapping("/api/guided")
@PermitAll
@PreAuthorize("permitAll()")
public class GuidedLearningController extends BaseController {
    private static final int MAX_GUIDED_LOG_FIELD_LENGTH = 256;
    private static final String GUIDED_CHAT_STREAM_ERROR_MESSAGE = "Streaming error";
    private static final String GUIDED_CHAT_STREAM_ERROR_DETAILS =
            "The response stream encountered an error. Please try again.";
    private static final String CURATED_LESSON_RESOURCE_FAILURE_MESSAGE = "Curated lesson content is unavailable";
    private static final String CURATED_LESSON_RESOURCE_FAILURE_LOG_MESSAGE =
            "Guided lesson is listed in the TOC but has no packaged markdown";
    private static final String UNKNOWN_LESSON_SLUG_MESSAGE = "Unknown lesson slug: ";
    private static final Logger log = LoggerFactory.getLogger(GuidedLearningController.class);
    private static final AtomicLong GUIDED_REQUEST_SEQUENCE = new AtomicLong();

    /** Timeout for synchronous curated lesson content reads. */
    private static final Duration LESSON_CONTENT_TIMEOUT = Duration.ofSeconds(25);

    /** Public cache lifetime for deterministic curated-lesson enrichment responses. */
    private static final Duration GUIDED_ENRICHMENT_CACHE_MAX_AGE = Duration.ofHours(1);

    private final GuidedLearningService guidedService;
    private final ChatMemoryService chatMemory;
    private final OpenAIStreamingService openAIStreamingService;
    private final MarkdownService markdownService;
    private final SseSupport sseSupport;
    private final AppProperties appProperties;

    /**
     * Creates the guided learning controller wired to the guided learning orchestration services.
     */
    public GuidedLearningController(
            GuidedLearningService guidedService,
            ChatMemoryService chatMemory,
            OpenAIStreamingService openAIStreamingService,
            ExceptionResponseBuilder exceptionBuilder,
            MarkdownService markdownService,
            SseSupport sseSupport,
            AppProperties appProperties) {
        super(exceptionBuilder);
        this.guidedService = guidedService;
        this.chatMemory = chatMemory;
        this.openAIStreamingService = openAIStreamingService;
        this.markdownService = markdownService;
        this.sseSupport = sseSupport;
        this.appProperties = appProperties;
    }

    /**
     * Retrieves the table of contents for guided learning.
     *
     * @return A {@link List} of {@link GuidedLesson} objects representing the TOC.
     */
    @GetMapping("/toc")
    public List<GuidedLesson> toc() {
        return guidedService.getTOC();
    }

    /**
     * Retrieves metadata for a specific guided learning lesson.
     *
     * @param slug The unique identifier for the lesson.
     * @return The {@link GuidedLesson} object.
     * @throws ResponseStatusException when the slug is not listed in the guided table of contents.
     */
    @GetMapping("/lesson")
    public GuidedLesson lesson(@RequestParam(name = "slug", required = false) String slug) {
        return requireListedLesson(slug);
    }

    /**
     * Retrieves a list of citations relevant to a specific lesson.
     *
     * @param slug The unique identifier for the lesson.
     * @return A {@link List} of {@link Citation} objects.
     */
    @GetMapping("/citations")
    public List<Citation> citations(@RequestParam(name = "slug", required = false) String slug) {
        GuidedLesson listedLesson = requireListedLesson(slug);
        return guidedService.citationsForLesson(listedLesson.getSlug());
    }

    /**
     * Retrieves enrichment content (hints, reminders, background) for a specific lesson.
     *
     * <p>Deterministic lesson enrichment carries a bounded public {@code Cache-Control} policy so
     * browsers and intermediaries can reuse responses without suppressing unknown-slug 404 defaults.</p>
     *
     * @param slug The unique identifier for the lesson.
     * @return Response containing the lesson's sanitized {@link Enrichment} data.
     */
    @GetMapping("/enrich")
    public ResponseEntity<Enrichment> enrich(@RequestParam(name = "slug", required = false) String slug) {
        GuidedLesson listedLesson = requireListedLesson(slug);
        Enrichment enrichment =
                guidedService.enrichmentForLesson(listedLesson.getSlug()).sanitized();
        return ResponseEntity.ok()
                .cacheControl(
                        CacheControl.maxAge(GUIDED_ENRICHMENT_CACHE_MAX_AGE).cachePublic())
                .body(enrichment);
    }

    /**
     * Streams the core markdown content for a lesson slug using Server-Sent Events (SSE).
     * This endpoint is designed for dynamically loading lesson text into the UI.
     *
     * @param slug The unique identifier for the lesson.
     * @param response servlet response used to disable proxy buffering.
     * @return A {@link Flux} of SSE text events carrying lesson markdown chunks.
     */
    @GetMapping(value = "/content/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> streamLesson(
            @RequestParam(name = "slug", required = false) String slug, HttpServletResponse response) {
        Flux<String> lessonContentStream = curatedLessonContentStream(slug);
        sseSupport.configureStreamingHeaders(response);
        return sseSupport.withRequestDiagnostics(
                Flux.defer(() -> {
                            Flux<String> dataStream =
                                    sseSupport.prepareDataStream(lessonContentStream, ignoredChunk -> {});
                            return sseSupport.withHeartbeats(dataStream.map(sseSupport::textEvent));
                        })
                        .onErrorResume(error -> {
                            if (ReportedStreamingFailure.findInCauseChain(error).isEmpty()) {
                                log.atError()
                                        .setMessage("Guided lesson content stream error")
                                        .addKeyValue(
                                                "lessonSlug",
                                                StructuredLogValue.bounded(slug, MAX_GUIDED_LOG_FIELD_LENGTH)
                                                        .text())
                                        .addKeyValue(
                                                "exceptionType",
                                                error.getClass().getSimpleName())
                                        .log();
                            }
                            boolean retryable = openAIStreamingService.isRecoverableStreamingFailure(error);
                            return sseSupport.streamErrorEvent(
                                    "Lesson content stream failed",
                                    "The lesson content stream encountered an error. Please try again.",
                                    retryable);
                        }),
                response,
                "/api/guided/content/stream");
    }

    /**
     * Retrieves the full lesson content as a single JSON object.
     * This is a non-streaming alternative to {@link #streamLesson(String)}.
     *
     * @param slug The unique identifier for the lesson.
     * @return A response containing the authoritative curated markdown content.
     */
    @GetMapping(value = "/content", produces = MediaType.APPLICATION_JSON_VALUE)
    public LessonContentResponse content(@RequestParam(name = "slug", required = false) String slug) {
        return new LessonContentResponse(readCuratedLessonContent(slug), false);
    }

    /**
     * Retrieves the lesson content rendered as HTML.
     * The authoritative curated markdown is loaded and then rendered by the server.
     *
     * @param slug The unique identifier for the lesson.
     * @return A string containing the rendered HTML.
     */
    @GetMapping(value = "/content/html", produces = MediaType.TEXT_HTML_VALUE)
    public String contentHtml(@RequestParam(name = "slug", required = false) String slug) {
        String lessonMarkdownContent = readCuratedLessonContent(slug);
        return markdownService.processStructured(lessonMarkdownContent).html();
    }

    /**
     * Loads curated lesson content synchronously for non-streaming endpoints.
     *
     * @param slug lesson identifier
     * @return curated markdown content
     * @throws IllegalStateException if the curated stream returns empty
     */
    private String readCuratedLessonContent(String slug) {
        List<String> lessonMarkdownChunks =
                curatedLessonContentStream(slug).collectList().block(LESSON_CONTENT_TIMEOUT);
        if (lessonMarkdownChunks == null || lessonMarkdownChunks.isEmpty()) {
            log.error("Curated lesson stream returned empty content");
            throw new IllegalStateException("Curated lesson content is empty");
        }
        return String.join("", lessonMarkdownChunks);
    }

    /**
     * Resolves a curated lesson stream before the HTTP response commits so missing resources surface as 5xx.
     */
    private Flux<String> curatedLessonContentStream(String slug) {
        requireListedLesson(slug);
        try {
            return guidedService.streamLessonContent(slug);
        } catch (GuidedLearningService.CuratedLessonResourceMissingException missingResourceFailure) {
            log.atError()
                    .setMessage(CURATED_LESSON_RESOURCE_FAILURE_LOG_MESSAGE)
                    .setCause(missingResourceFailure)
                    .addKeyValue(
                            "lessonSlug",
                            StructuredLogValue.bounded(slug, MAX_GUIDED_LOG_FIELD_LENGTH)
                                    .text())
                    .log();
            throw new ResponseStatusException(
                    HttpStatus.INTERNAL_SERVER_ERROR, CURATED_LESSON_RESOURCE_FAILURE_MESSAGE, missingResourceFailure);
        }
    }

    /** Resolves a lesson or maps its absence to the public guided-content 404 contract. */
    private GuidedLesson requireListedLesson(String slug) {
        return guidedService
                .getLesson(slug)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        UNKNOWN_LESSON_SLUG_MESSAGE
                                + StructuredLogValue.bounded(slug, MAX_GUIDED_LOG_FIELD_LENGTH)
                                        .text()));
    }

    /**
     * Streams a response to a user's chat message within the context of a guided lesson.
     * Uses the same JSON-wrapped SSE format as ChatController for consistent whitespace handling.
     *
     * @param request The guided stream request containing sessionId, slug, and user message.
     * @return A {@link Flux} of ServerSentEvents with JSON-wrapped text chunks.
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(
            @Valid @RequestBody GuidedStreamRequest request, HttpServletResponse response) {
        long requestToken = GUIDED_REQUEST_SEQUENCE.incrementAndGet();
        long responsePreparationDeadlineNanos =
                System.nanoTime() + RetrievalAugmentationConfig.RESPONSE_PREPARATION_TIMEOUT.toNanos();
        String sessionId = request.resolvedSessionId();
        GuidedLesson listedLesson = requireListedLesson(request.slug());
        String userQuery =
                request.userQuery().orElseThrow(() -> new IllegalArgumentException("User query is required"));
        String canonicalLessonSlug = listedLesson.getSlug();

        sseSupport.configureStreamingHeaders(response);

        // Retrieval progress events stream live from the blocking retrieval work so the client can
        // show which step (library search, rerank) is running during response preparation.
        Sinks.Many<ServerSentEvent<String>> retrievalProgressEvents =
                Sinks.many().multicast().onBackpressureBuffer();

        Flux<ServerSentEvent<String>> operationEvents = Flux.defer(() -> {
            if (!openAIStreamingService.isAvailable()) {
                log.warn("OpenAI streaming service unavailable for guided session");
                return sseSupport.configuredProviderConfigurationError();
            }
            if (!openAIStreamingService.canAttemptRequest()) {
                log.warn("Configured provider temporarily unavailable for guided session");
                return sseSupport.configuredProviderUnavailableError();
            }
            return streamGuidedResponse(
                    requestToken,
                    sessionId,
                    userQuery,
                    canonicalLessonSlug,
                    retrievalProgressEvents,
                    responsePreparationDeadlineNanos);
        });
        Flux<ServerSentEvent<String>> deadlineBoundOperationEvents =
                sseSupport.enforceResponsePreparationDeadline(operationEvents, responsePreparationDeadlineNanos);
        Flux<ServerSentEvent<String>> operationEventsWithProgress = Flux.merge(
                retrievalProgressEvents.asFlux(),
                deadlineBoundOperationEvents.doFinally(terminationSignal -> retrievalProgressEvents.tryEmitComplete()));
        return sseSupport.withRequestDiagnostics(
                Flux.concat(
                                sseSupport.responsePreparationStatus(),
                                sseSupport.withHeartbeats(operationEventsWithProgress))
                        .onErrorResume(error -> guidedStreamError(error, requestToken, sessionId, canonicalLessonSlug)),
                response,
                "/api/guided/stream");
    }

    /**
     * Builds and streams the guided lesson response via OpenAI.
     *
     * @param requestToken request correlation token
     * @param sessionId chat session identifier
     * @param userQuery user's question
     * @param lessonSlug lesson context identifier
     * @param retrievalProgressEvents sink receiving live retrieval progress status events
     * @param responsePreparationDeadlineNanos absolute response-preparation deadline
     * @return SSE stream of response chunks with heartbeats
     */
    private Flux<ServerSentEvent<String>> streamGuidedResponse(
            long requestToken,
            String sessionId,
            String userQuery,
            String lessonSlug,
            Sinks.Many<ServerSentEvent<String>> retrievalProgressEvents,
            long responsePreparationDeadlineNanos) {
        return Flux.defer(() -> {
                    List<org.springframework.ai.chat.messages.Message> history = chatMemory.getHistory(sessionId);
                    StringBuilder fullResponse = new StringBuilder();

                    GuidedLearningService.GuidedChatPromptOutcome promptOutcome =
                            guidedService.buildStructuredGuidedPromptWithContext(
                                    history,
                                    lessonSlug,
                                    userQuery,
                                    retrievalNotice -> {
                                        // A failed emission only means the client went away; progress
                                        // notices are diagnostics and must not fail retrieval.
                                        retrievalProgressEvents.tryEmitNext(sseSupport.statusEvent(
                                                retrievalNotice.summary(), retrievalNotice.details()));
                                    },
                                    responsePreparationDeadlineNanos);

                    // Stream with provider transparency - surfaces which LLM is responding
                    return openAIStreamingService
                            .streamResponse(
                                    LlmGatewayTier.Purpose.GUIDED_LEARNING,
                                    promptOutcome.structuredPrompt(),
                                    appProperties.getLlm().getTemperature())
                            .flatMapMany(streamingResult -> {
                                RetrievalService.CitationOutcome citationOutcome =
                                        guidedService.citationOutcomeForRetainedContext(
                                                promptOutcome, streamingResult.contextDocumentIds());
                                List<Citation> finalCitations = citationOutcome.citations();

                                // Provider event first - surfaces which LLM is handling this request
                                ServerSentEvent<String> providerEvent =
                                        sseSupport.providerEvent(streamingResult.providerDisplayName());

                                Flux<String> answerChunks = sseSupport.appendSourceAvailabilityNote(
                                        streamingResult.textChunks(),
                                        !streamingResult.contextDocumentIds().isEmpty());
                                Flux<String> dataStream =
                                        sseSupport.prepareDataStream(answerChunks, fullResponse::append);

                                Flux<ServerSentEvent<String>> dataEvents = dataStream.map(sseSupport::textEvent);
                                Flux<ServerSentEvent<String>> citationEvent =
                                        Flux.just(sseSupport.citationEvent(finalCitations));
                                Flux<ServerSentEvent<String>> statusEvents =
                                        sseSupport.citationPartialFailureStatusFlux(
                                                citationOutcome.failedConversionCount());

                                // Start the selected-provider event before the ref-counted data stream.
                                return Flux.concat(Flux.just(providerEvent), statusEvents, dataEvents, citationEvent);
                            })
                            .doOnComplete(() -> chatMemory.addExchange(sessionId, userQuery, fullResponse.toString()));
                })
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(error -> guidedStreamError(error, requestToken, sessionId, lessonSlug));
    }

    private Flux<ServerSentEvent<String>> guidedStreamError(
            Throwable error, long requestToken, String sessionId, String lessonSlug) {
        Optional<ReportedStreamingFailure> terminalFailureContext = ReportedStreamingFailure.findInCauseChain(error);
        Throwable upstreamError = terminalFailureContext
                .map(ReportedStreamingFailure::upstreamFailure)
                .orElse(error);
        if (upstreamError instanceof ConfiguredProviderTemporarilyUnavailableException) {
            return sseSupport.configuredProviderUnavailableError();
        }
        if (terminalFailureContext.isEmpty() && sseSupport.isResponsePreparationTimeout(upstreamError)) {
            log.atWarn()
                    .setMessage("Guided response preparation timeout")
                    .addKeyValue("requestToken", requestToken)
                    .addKeyValue(
                            "sessionId",
                            StructuredLogValue.bounded(sessionId, MAX_GUIDED_LOG_FIELD_LENGTH)
                                    .text())
                    .addKeyValue(
                            "lessonSlug",
                            StructuredLogValue.bounded(lessonSlug, MAX_GUIDED_LOG_FIELD_LENGTH)
                                    .text())
                    .addKeyValue("code", STATUS_CODE_RETRIEVAL_TIMEOUT)
                    .addKeyValue("stage", STATUS_STAGE_RETRIEVAL)
                    .addKeyValue("exceptionType", upstreamError.getClass().getSimpleName())
                    .log();
            return sseSupport.responsePreparationTimeoutError();
        }
        if (terminalFailureContext.isEmpty()) {
            log.atError()
                    .setMessage("Guided streaming error")
                    .addKeyValue(
                            "sessionId",
                            StructuredLogValue.bounded(sessionId, MAX_GUIDED_LOG_FIELD_LENGTH)
                                    .text())
                    .addKeyValue(
                            "lessonSlug",
                            StructuredLogValue.bounded(lessonSlug, MAX_GUIDED_LOG_FIELD_LENGTH)
                                    .text())
                    .addKeyValue("exceptionType", error.getClass().getSimpleName())
                    .log();
        }
        boolean retryable = openAIStreamingService.isRecoverableStreamingFailure(error);
        return sseSupport.withFailureDiagnostics(
                sseSupport.streamErrorEvent(
                        GUIDED_CHAT_STREAM_ERROR_MESSAGE, GUIDED_CHAT_STREAM_ERROR_DETAILS, retryable),
                error);
    }

    /**
     * Maps validation exceptions from missing request fields to HTTP 400 responses.
     *
     * @param validationException the validation exception with the error details
     * @return standardized bad request error response
     */
    @Override
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse> handleValidationException(IllegalArgumentException validationException) {
        return super.handleValidationException(validationException);
    }
}
