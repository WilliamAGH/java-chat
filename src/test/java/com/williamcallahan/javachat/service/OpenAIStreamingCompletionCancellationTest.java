package com.williamcallahan.javachat.service;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openai.client.OpenAIClient;
import com.openai.core.RequestOptions;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpResponse;
import com.williamcallahan.javachat.adapters.out.llm.openai.OpenAiStreamingFailureReporter;
import com.williamcallahan.javachat.application.prompt.PromptTruncator;
import com.williamcallahan.javachat.config.AppProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

/** Verifies Reactor cancellation aborts the underlying HTTP future of non-streaming completions. */
class OpenAIStreamingCompletionCancellationTest {
    private static final String CONFIGURED_PROVIDER_API_KEY = "configured-provider-api-key";
    private static final String OPENAI_BASE_URL = "https://gateway.example.com/v1";
    private static final int TEST_COMPLETION_OUTPUT_TOKEN_BUDGET = 768;
    private static final long CONFIGURED_PROVIDER_BACKOFF_SECONDS = 600L;

    @Test
    void cancellingCompletionCancelsUnderlyingHttpFutureWithoutTrippingProviderBackoff() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        when(rateLimitService.tryReserveRequest(RateLimitService.ApiProvider.OPENAI))
                .thenReturn(true);
        when(rateLimitService.isProviderAvailable(RateLimitService.ApiProvider.OPENAI))
                .thenReturn(true);
        AppProperties appProperties = new AppProperties();
        appProperties.getLlm().setCompletionOutputTokenBudget(TEST_COMPLETION_OUTPUT_TOKEN_BUDGET);
        appProperties.getLlm().setConfiguredProviderBackoffSeconds(CONFIGURED_PROVIDER_BACKOFF_SECONDS);
        OpenAiRequestFactory requestFactory =
                new OpenAiRequestFactory(new Chunker(), new PromptTruncator(), "gpt-5.4", appProperties);
        OpenAiProviderRoutingService providerRoutingService =
                new OpenAiProviderRoutingService(rateLimitService, appProperties);
        OpenAIStreamingService streamingService = new OpenAIStreamingService(
                new SimpleMeterRegistry(),
                requestFactory,
                providerRoutingService,
                new OpenAiStreamingFailureReporter());

        CountDownLatch requestDispatched = new CountDownLatch(1);
        CompletableFuture<HttpResponse> upstreamHttpFuture = new CompletableFuture<>();
        AtomicReference<HttpRequest> outboundRequest = new AtomicReference<>();
        HttpClient fakeHttpClient = new HttpClient() {
            @Override
            public HttpResponse execute(HttpRequest request, RequestOptions requestOptions) {
                throw new AssertionError("non-streaming completion must use executeAsync");
            }

            @Override
            public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions requestOptions) {
                outboundRequest.set(request);
                requestDispatched.countDown();
                return upstreamHttpFuture;
            }

            @Override
            public void close() {}
        };
        CancellableOpenAiHttpClient trackedHttpClient = new CancellableOpenAiHttpClient(fakeHttpClient);
        OpenAIClient openAiClient = CancellableOpenAiHttpClient.createOpenAiClient(
                CONFIGURED_PROVIDER_API_KEY, OPENAI_BASE_URL, LlmGatewayTier.LIVE.requestHeader(), trackedHttpClient);
        streamingService.installClient(openAiClient, trackedHttpClient);

        try {
            StepVerifier.create(streamingService.complete(LlmGatewayTier.Purpose.CHAT_ANSWER, "prompt", 0.7))
                    .then(() -> {
                        try {
                            assertTrue(requestDispatched.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException interruptedException) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(
                                    "interrupted waiting for outbound HTTP call", interruptedException);
                        }
                    })
                    .thenCancel()
                    .verify();

            assertTrue(upstreamHttpFuture.isCancelled());
            assertTrue(outboundRequest
                    .get()
                    .headers()
                    .values(CancellableOpenAiHttpClient.CANCELLATION_HEADER)
                    .isEmpty());
            assertTrue(streamingService.canAttemptRequest());
        } finally {
            openAiClient.close();
        }
    }
}
