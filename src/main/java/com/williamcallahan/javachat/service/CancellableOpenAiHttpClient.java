package com.williamcallahan.javachat.service;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.client.okhttp.OkHttpClient;
import com.openai.core.ClientOptions;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpResponse;
import com.openai.models.responses.ResponseCreateParams;
import com.williamcallahan.javachat.support.OpenAiSdkUrlNormalizer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

/**
 * Tracks the root async HTTP future per non-streaming OpenAI completion so Reactor cancellation
 * aborts the underlying OkHttp call immediately.
 *
 * <p>The OpenAI Java SDK wraps {@link HttpClient#executeAsync} in dependent futures whose
 * cancellation does not propagate backwards. Correlating each completion with its root future via
 * an internal header stripped before transport lets Reactor cancel reach OkHttp directly.</p>
 */
final class CancellableOpenAiHttpClient implements HttpClient {
    static final String CANCELLATION_HEADER = "X-JavaChat-Cancel-Token";
    private static final AtomicLong REQUEST_SEQUENCE = new AtomicLong();

    private final HttpClient delegate;
    private final ConcurrentHashMap<String, CancellationSlot> activeSlots = new ConcurrentHashMap<>();

    CancellableOpenAiHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    static CancellableOpenAiHttpClient createDefault() {
        return new CancellableOpenAiHttpClient(OkHttpClient.builder().build());
    }

    static OpenAIClient createOpenAiClient(
            String apiKey, String baseUrl, String requestTier, CancellableOpenAiHttpClient httpClient) {
        ClientOptions clientOptions = ClientOptions.builder()
                .httpClient(httpClient)
                .apiKey(apiKey)
                .baseUrl(OpenAiSdkUrlNormalizer.normalize(baseUrl))
                // Caller-owned request timeouts and provider routing own failure handling.
                // SDK retry sleeps interfere with reactive cancellation.
                .maxRetries(0)
                .putHeader(LlmGatewayTier.REQUEST_TIER_HEADER, requestTier)
                .putAllHeaders(LlmGatewayClientHost.clientHeaders())
                .build();
        return new OpenAIClientImpl(clientOptions);
    }

    /**
     * Executes a completion while binding Reactor cancellation to the root async HTTP future.
     *
     * <p>The dependent SDK future stays uncancelled so in-flight responses remain accounted for;
     * failures caused after cancellation skip provider backoff accounting.</p>
     */
    static <T> Mono<T> executeTrackedCompletion(
            CancellableOpenAiHttpClient activeClient,
            ResponseCreateParams baseParameters,
            Function<ResponseCreateParams, CompletableFuture<T>> completionDispatch,
            Runnable onSuccess,
            Runnable onCancelled,
            java.util.function.Consumer<Throwable> onFailure) {
        CancellationRegistration cancellationRegistration =
                activeClient == null ? detachedRegistration() : activeClient.register();
        ResponseCreateParams requestParameters = cancellationRegistration.headerToken() == null
                ? baseParameters
                : baseParameters.toBuilder()
                        .putAdditionalHeader(CANCELLATION_HEADER, cancellationRegistration.headerToken())
                        .build();
        CompletableFuture<T> completionFuture = completionDispatch.apply(requestParameters);
        CompletableFuture<T> accountedCompletionFuture =
                completionFuture.whenComplete((ignoredResult, completionFailure) -> {
                    cancellationRegistration.release();
                    if (completionFailure == null) {
                        onSuccess.run();
                        return;
                    }
                    if (cancellationRegistration.isCancelled()) {
                        onCancelled.run();
                        return;
                    }
                    onFailure.accept(completionFailure);
                });
        return Mono.fromFuture(accountedCompletionFuture, true).doOnCancel(cancellationRegistration::cancel);
    }

    CancellationRegistration register() {
        String cancellationToken = Long.toString(REQUEST_SEQUENCE.incrementAndGet());
        CancellationSlot cancellationSlot = new CancellationSlot();
        activeSlots.put(cancellationToken, cancellationSlot);
        return new CancellationRegistration(
                cancellationToken, cancellationSlot, () -> activeSlots.remove(cancellationToken));
    }

    static CancellationRegistration detachedRegistration() {
        return new CancellationRegistration(null, new CancellationSlot(), () -> {});
    }

    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions requestOptions) {
        return delegate.execute(stripCancellationHeader(request), requestOptions);
    }

    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions requestOptions) {
        String cancellationToken = request.headers().values(CANCELLATION_HEADER).stream()
                .findFirst()
                .orElse(null);
        HttpRequest outboundRequest = cancellationToken == null ? request : stripCancellationHeader(request);
        if (cancellationToken == null) {
            return delegate.executeAsync(outboundRequest, requestOptions);
        }
        CancellationSlot cancellationSlot = activeSlots.remove(cancellationToken);
        if (cancellationSlot == null) {
            return delegate.executeAsync(outboundRequest, requestOptions);
        }
        return cancellationSlot.attachAndGuard(() -> delegate.executeAsync(outboundRequest, requestOptions));
    }

    @Override
    public void close() {
        activeSlots.clear();
        delegate.close();
    }

    private static HttpRequest stripCancellationHeader(HttpRequest request) {
        if (request.headers().values(CANCELLATION_HEADER).isEmpty()) {
            return request;
        }
        return request.toBuilder().removeHeaders(CANCELLATION_HEADER).build();
    }

    /** Correlates one completion request with its cancellation signal and cleanup callback. */
    static final class CancellationRegistration {
        private final String headerToken;
        private final CancellationSlot cancellationSlot;
        private final Runnable releaseCallback;

        private CancellationRegistration(
                String headerToken, CancellationSlot cancellationSlot, Runnable releaseCallback) {
            this.headerToken = headerToken;
            this.cancellationSlot = cancellationSlot;
            this.releaseCallback = releaseCallback;
        }

        String headerToken() {
            return headerToken;
        }

        void cancel() {
            cancellationSlot.cancel();
        }

        boolean isCancelled() {
            return cancellationSlot.isCancelled();
        }

        void release() {
            releaseCallback.run();
        }
    }

    /** Bridges cancellation before or after {@link #executeAsync} dispatches the delegate call. */
    private static final class CancellationSlot {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<CompletableFuture<HttpResponse>> upstreamFuture = new AtomicReference<>();

        private void cancel() {
            cancelled.set(true);
            CompletableFuture<HttpResponse> pendingFuture = upstreamFuture.getAndSet(null);
            if (pendingFuture != null) {
                pendingFuture.cancel(true);
            }
        }

        private boolean isCancelled() {
            return cancelled.get();
        }

        private CompletableFuture<HttpResponse> attachAndGuard(Supplier<CompletableFuture<HttpResponse>> dispatch) {
            if (cancelled.get()) {
                CompletableFuture<HttpResponse> abortedFuture = new CompletableFuture<>();
                abortedFuture.cancel(true);
                return abortedFuture;
            }
            CompletableFuture<HttpResponse> createdFuture = dispatch.get();
            if (!upstreamFuture.compareAndSet(null, createdFuture) || cancelled.get()) {
                upstreamFuture.compareAndSet(createdFuture, null);
                createdFuture.cancel(true);
                return createdFuture;
            }
            createdFuture.whenComplete(
                    (ignoredResponse, ignoredFailure) -> upstreamFuture.compareAndSet(createdFuture, null));
            return createdFuture;
        }
    }
}
