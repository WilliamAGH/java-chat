package com.williamcallahan.javachat.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies OpenAI SDK base URL normalization stays deterministic across formats.
 */
class OpenAiSdkUrlNormalizerTest {

    @ParameterizedTest
    @CsvSource({
        "https://gateway.example.com/v1, https://gateway.example.com/v1",
        "'  https://gateway.example.com/v1/  ', https://gateway.example.com/v1",
        "https://gateway.example.com, https://gateway.example.com/v1",
        "https://gateway.example.com/embeddings, https://gateway.example.com/v1",
        "http://192.0.2.10:8080/llm/v1/embeddings/, http://192.0.2.10:8080/llm/v1"
    })
    void normalizesConfiguredGateway(String configuredUrl, String expectedBaseUrl) {
        assertEquals(expectedBaseUrl, OpenAiSdkUrlNormalizer.normalize(configuredUrl));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void rejectsMissingGateway(String configuredUrl) {
        assertThrows(IllegalStateException.class, () -> OpenAiSdkUrlNormalizer.normalize(configuredUrl));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "gateway.example.com/v1",
                "https:///v1",
                "https://gateway example.com/v1",
                "ftp://gateway.example.com/v1",
                "https://gateway.example.com:65536/v1",
                "https://gateway.example.com/v2",
                "https://user:password@gateway.example.com/v1",
                "https://gateway.example.com/v1?option=test",
                "https://gateway.example.com/v1#fragment"
            })
    void rejectsInvalidGatewayBaseUrl(String configuredUrl) {
        assertThrows(IllegalStateException.class, () -> OpenAiSdkUrlNormalizer.normalize(configuredUrl));
    }
}
