package com.williamcallahan.javachat.support;

import java.net.URI;
import java.net.URISyntaxException;

/** Validates gateway URLs before the OpenAI Java SDK appends resource paths. */
public final class OpenAiSdkUrlNormalizer {

    private static final String TRAILING_SLASH = "/";
    private static final String V1_SUFFIX = "/v1";
    private static final String EMBEDDINGS_SUFFIX = "/embeddings";
    private static final int MAX_HTTP_PORT = 65_535;
    private static final String INVALID_BASE_URL_MESSAGE =
            "OPENAI_BASE_URL must be an HTTP or HTTPS API base URL ending in /v1, without credentials, a query, or a fragment";

    private OpenAiSdkUrlNormalizer() {}

    /**
     * Normalizes the configured gateway URL to a base URL ending in {@code /v1}.
     *
     * @throws IllegalStateException if the URL is missing or invalid
     */
    public static String normalize(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("OpenAI SDK base URL is not configured");
        }

        URI gatewayUri;
        try {
            gatewayUri = new URI(baseUrl.strip());
        } catch (URISyntaxException exception) {
            // The parser's message includes the untrusted URL, which may contain credentials.
            throw new IllegalStateException(INVALID_BASE_URL_MESSAGE);
        }
        String scheme = gatewayUri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || gatewayUri.getHost() == null
                || gatewayUri.getPort() == 0
                || gatewayUri.getPort() > MAX_HTTP_PORT
                || gatewayUri.getRawUserInfo() != null
                || gatewayUri.getRawQuery() != null
                || gatewayUri.getRawFragment() != null) {
            throw new IllegalStateException(INVALID_BASE_URL_MESSAGE);
        }

        String apiPath = gatewayUri.getRawPath();
        if (apiPath.endsWith(TRAILING_SLASH)) {
            apiPath = apiPath.substring(0, apiPath.length() - TRAILING_SLASH.length());
        }
        if (apiPath.endsWith(EMBEDDINGS_SUFFIX)) {
            apiPath = apiPath.substring(0, apiPath.length() - EMBEDDINGS_SUFFIX.length());
        }
        if (apiPath.isEmpty()) {
            apiPath = V1_SUFFIX;
        } else if (!apiPath.endsWith(V1_SUFFIX)) {
            throw new IllegalStateException(INVALID_BASE_URL_MESSAGE);
        }
        return scheme + "://" + gatewayUri.getRawAuthority() + apiPath;
    }
}
