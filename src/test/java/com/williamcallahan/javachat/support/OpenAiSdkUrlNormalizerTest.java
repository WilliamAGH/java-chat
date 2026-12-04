package com.williamcallahan.javachat.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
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
        "https://192.0.2.10:8080/llm/v1/embeddings/, https://192.0.2.10:8080/llm/v1",
        "http://127.0.0.1:8080/v1, http://127.0.0.1:8080/v1",
        "http://[::1]:8080/v1, http://[::1]:8080/v1",
        "https://[::1]:8443/v1, https://[::1]:8443/v1"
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
                "http://gateway.example.com/v1",
                "http://192.0.2.10:8080/llm/v1",
                "https://gateway.example.com:65536/v1",
                "https://gateway.example.com/v2",
                "https://gateway.example.com/tenant/../v1",
                "https://gateway.example.com/tenant/%2e%2e/v1",
                "https://gateway.example.com/./v1",
                "https://user:password@gateway.example.com/v1",
                "https://gateway.example.com/v1?option=test",
                "https://gateway.example.com/v1#fragment"
            })
    void rejectsInvalidGatewayBaseUrl(String configuredUrl) {
        assertThrows(IllegalStateException.class, () -> OpenAiSdkUrlNormalizer.normalize(configuredUrl));
    }

    @Test
    void rejectsScopedIpv6WithoutEchoingHostOrCause() {
        IllegalStateException thrown = assertThrows(
                IllegalStateException.class, () -> OpenAiSdkUrlNormalizer.normalize("https://[::1%25eth0]:8080/v1"));
        assertNull(thrown.getCause());
        assertFalse(thrown.getMessage().contains("::1"));
        assertFalse(thrown.getMessage().contains("eth0"));
    }
}
