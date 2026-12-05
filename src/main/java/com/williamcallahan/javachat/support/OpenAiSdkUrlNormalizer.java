package com.williamcallahan.javachat.support;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Validates gateway URLs before the OpenAI Java SDK appends resource paths. */
public final class OpenAiSdkUrlNormalizer {

    private static final String TRAILING_SLASH = "/";
    private static final String V1_SUFFIX = "/v1";
    private static final String EMBEDDINGS_SUFFIX = "/embeddings";
    private static final int MAX_HTTP_PORT = 65_535;
    private static final int IPV4_OCTET_COUNT = 4;
    private static final int IPV4_OCTET_MAX_DIGITS = 3;
    private static final int MAX_IPV4_OCTET = 255;
    private static final String INVALID_BASE_URL_MESSAGE =
            "OPENAI_BASE_URL must be an HTTPS API base URL (or HTTP numeric loopback) ending in /v1, without credentials, a query, a fragment, or dot segments";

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
        String host = gatewayUri.getHost();
        if (scheme == null
                || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                || host == null
                || host.isEmpty()
                || host.contains("%")
                || ("http".equalsIgnoreCase(scheme) && !isNumericLoopbackHost(host))
                || gatewayUri.getPort() == 0
                || gatewayUri.getPort() > MAX_HTTP_PORT
                || gatewayUri.getRawUserInfo() != null
                || gatewayUri.getRawQuery() != null
                || gatewayUri.getRawFragment() != null) {
            throw new IllegalStateException(INVALID_BASE_URL_MESSAGE);
        }

        String apiPath = gatewayUri.getRawPath();
        if (apiPath == null || containsDotSegment(apiPath)) {
            throw new IllegalStateException(INVALID_BASE_URL_MESSAGE);
        }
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
        return scheme.toLowerCase(Locale.ROOT) + "://" + gatewayUri.getRawAuthority() + apiPath;
    }

    private static boolean containsDotSegment(String rawPath) {
        for (String segment : rawPath.split("/", -1)) {
            String unescaped = segment.replace("%2e", ".").replace("%2E", ".");
            if (".".equals(unescaped) || "..".equals(unescaped)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNumericLoopbackHost(String host) {
        if ("[::1]".equals(host) || "[0:0:0:0:0:0:0:1]".equals(host)) {
            return true;
        }
        String[] octets = host.split("\\.", -1);
        if (octets.length != IPV4_OCTET_COUNT || !"127".equals(octets[0])) {
            return false;
        }
        for (String octet : octets) {
            if (!isDecimalOctet(octet)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDecimalOctet(String octet) {
        if (octet.isEmpty() || octet.length() > IPV4_OCTET_MAX_DIGITS) {
            return false;
        }
        if (octet.length() > 1 && octet.charAt(0) == '0') {
            return false;
        }
        for (int index = 0; index < octet.length(); index++) {
            char digit = octet.charAt(index);
            if (digit < '0' || digit > '9') {
                return false;
            }
        }
        return Integer.parseInt(octet) <= MAX_IPV4_OCTET;
    }
}
