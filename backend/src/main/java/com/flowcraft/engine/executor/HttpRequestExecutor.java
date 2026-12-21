package com.flowcraft.engine.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.config.FlowCraftProperties;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Component
public class HttpRequestExecutor implements NodeExecutor {

    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD");
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final Set<String> CROSS_ORIGIN_SENSITIVE_HEADERS = Set.of("authorization", "cookie", "proxy-authorization");
    private static final int DEFAULT_TIMEOUT_MS = 10_000;
    private static final int MIN_TIMEOUT_MS = 500;
    private static final int MAX_TIMEOUT_MS = 60_000;
    private static final int DEFAULT_MAX_REDIRECTS = 3;
    private static final int DEFAULT_MAX_RESPONSE_BYTES = 1_048_576;

    private final ObjectMapper objectMapper;
    private final UrlSecurityGuard urlSecurityGuard;
    private final int maxRedirects;
    private final int maxResponseBytes;
    private final HttpClient httpClient;

    @Autowired
    public HttpRequestExecutor(ObjectMapper objectMapper, FlowCraftProperties properties) {
        this(
                objectMapper,
                new UrlSecurityGuard(properties != null && properties.getHttp().isAllowPrivateNetwork()),
                properties == null ? DEFAULT_MAX_REDIRECTS : Math.max(0, Math.min(5, properties.getHttp().getMaxRedirects())),
                properties == null ? DEFAULT_MAX_RESPONSE_BYTES : Math.max(1024, properties.getHttp().getMaxResponseBytes())
        );
    }

    public HttpRequestExecutor(ObjectMapper objectMapper) {
        this(objectMapper, new UrlSecurityGuard(false), DEFAULT_MAX_REDIRECTS, DEFAULT_MAX_RESPONSE_BYTES);
    }

    public HttpRequestExecutor(ObjectMapper objectMapper,
                               UrlSecurityGuard urlSecurityGuard,
                               int maxRedirects,
                               int maxResponseBytes) {
        this.objectMapper = objectMapper;
        this.urlSecurityGuard = urlSecurityGuard;
        this.maxRedirects = Math.max(0, maxRedirects);
        this.maxResponseBytes = Math.max(1024, maxResponseBytes);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                // Always disable automatic redirects so every redirect hop is re-validated against SSRF
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public NodeType supportedType() {
        return NodeType.HTTP_REQUEST;
    }

    @Override
    public void validateConfig(NodeDef node) {
        Object urlObj = node.config().get("url");
        if (!(urlObj instanceof String url) || url.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "HTTP_REQUEST node '" + node.id() + "' requires a non-blank 'url'");
        }
        String method = String.valueOf(node.config().getOrDefault("method", "GET")).trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Unsupported HTTP method: " + method);
        }
    }

    @Override
    public NodeExecutionResult execute(NodeExecutionContext context) throws Exception {
        Map<String, Object> cfg = context.resolvedConfig();
        URI currentUri = urlSecurityGuard.parseAndValidate(String.valueOf(cfg.getOrDefault("url", "")));

        String currentMethod = String.valueOf(cfg.getOrDefault("method", "GET")).trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(currentMethod)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Unsupported HTTP method: " + currentMethod);
        }

        int timeoutMs = parseTimeout(cfg.get("timeoutMs"));
        boolean failOnHttpError = parseBoolean(cfg.get("failOnHttpError"), false);

        Map<String, String> requestHeaders = extractHeaders(cfg.get("headers"));
        Object currentBody = cfg.get("body");

        long startNanos = System.nanoTime();
        HttpResponse<InputStream> response = null;
        int hops = 0;

        while (true) {
            HttpRequest req = buildRequest(currentUri, currentMethod, requestHeaders, currentBody, timeoutMs);
            response = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();

            if (REDIRECT_STATUSES.contains(status)) {
                String location = response.headers().firstValue("location").orElse(null);
                closeQuietly(response.body());
                if (location == null || location.isBlank()) {
                    break;
                }
                if (hops >= maxRedirects) {
                    throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                            "Exceeded max HTTP redirects (" + maxRedirects + ")");
                }
                URI nextUri;
                try {
                    nextUri = currentUri.resolve(location.trim());
                } catch (IllegalArgumentException ex) {
                    throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                            "Invalid redirect Location header: " + location);
                }
                // Re-validate every redirect target before connecting (blocks 302 -> private IP SSRF)
                urlSecurityGuard.validateUri(nextUri);

                if (!sameOrigin(currentUri, nextUri)) {
                    requestHeaders = stripCrossOriginHeaders(requestHeaders);
                }
                if (status == 303 || ((status == 301 || status == 302) && "POST".equals(currentMethod))) {
                    currentMethod = "GET";
                    currentBody = null;
                }
                currentUri = nextUri;
                hops++;
                continue;
            }
            break;
        }

        String rawBody = readBoundedUtf8(response.body(), maxResponseBytes);
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;

        int status = response.statusCode();
        if (failOnHttpError && status >= 400) {
            throw new IllegalStateException("HTTP request failed with status " + status + ": " + truncate(rawBody, 300));
        }

        Object parsedBody = tryParseJson(rawBody);
        Map<String, String> flatHeaders = new LinkedHashMap<>();
        response.headers().map().forEach((k, v) -> {
            if (v != null && !v.isEmpty()) {
                flatHeaders.put(k, v.getFirst());
            }
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("ok", status >= 200 && status < 300);
        out.put("headers", flatHeaders);
        out.put("body", parsedBody);
        out.put("durationMs", durationMs);
        out.put("redirectCount", hops);
        return NodeExecutionResult.of(out);
    }

    private HttpRequest buildRequest(URI uri,
                                     String method,
                                     Map<String, String> headers,
                                     Object bodyObj,
                                     int timeoutMs) throws Exception {
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofMillis(timeoutMs));

        boolean hasContentType = false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            reqBuilder.header(entry.getKey(), entry.getValue());
            if ("content-type".equalsIgnoreCase(entry.getKey())) {
                hasContentType = true;
            }
        }

        HttpRequest.BodyPublisher bodyPublisher = buildBodyPublisher(bodyObj, hasContentType, reqBuilder);
        reqBuilder.method(method, bodyPublisher);
        return reqBuilder.build();
    }

    private Map<String, String> extractHeaders(Object headersObj) {
        Map<String, String> result = new LinkedHashMap<>();
        if (headersObj instanceof Map<?, ?> headerMap) {
            for (Map.Entry<?, ?> entry : headerMap.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                if (!key.isEmpty() && entry.getValue() != null) {
                    result.put(key, String.valueOf(entry.getValue()));
                }
            }
        }
        return result;
    }

    private Map<String, String> stripCrossOriginHeaders(Map<String, String> headers) {
        Map<String, String> cleaned = new LinkedHashMap<>();
        headers.forEach((k, v) -> {
            if (!CROSS_ORIGIN_SENSITIVE_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                cleaned.put(k, v);
            }
        });
        return cleaned;
    }

    private boolean sameOrigin(URI a, URI b) {
        return Objects.equals(a.getScheme(), b.getScheme())
                && Objects.equals(a.getHost(), b.getHost())
                && effectivePort(a) == effectivePort(b);
    }

    private int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[8192];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                            "HTTP response body exceeded max limit of " + maxBytes + " bytes");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // ignore close errors on redirect stream
            }
        }
    }

    private HttpRequest.BodyPublisher buildBodyPublisher(Object bodyObj,
                                                         boolean hasContentType,
                                                         HttpRequest.Builder reqBuilder) throws Exception {
        if (bodyObj == null) {
            return HttpRequest.BodyPublishers.noBody();
        }
        if (bodyObj instanceof String str) {
            if (str.isEmpty()) {
                return HttpRequest.BodyPublishers.noBody();
            }
            if (!hasContentType && (str.trim().startsWith("{") || str.trim().startsWith("["))) {
                reqBuilder.header("Content-Type", "application/json");
            }
            return HttpRequest.BodyPublishers.ofString(str);
        }
        if (bodyObj instanceof Map<?, ?> || bodyObj instanceof List<?>) {
            if (!hasContentType) {
                reqBuilder.header("Content-Type", "application/json");
            }
            return HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(bodyObj));
        }
        return HttpRequest.BodyPublishers.ofString(String.valueOf(bodyObj));
    }

    private Object tryParseJson(String raw) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                return objectMapper.readValue(trimmed, Object.class);
            } catch (Exception ignored) {
                return raw;
            }
        }
        return raw;
    }

    private int parseTimeout(Object raw) {
        if (raw instanceof Number num) {
            return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, num.intValue()));
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, Integer.parseInt(s.trim())));
            } catch (NumberFormatException ignored) {
                return DEFAULT_TIMEOUT_MS;
            }
        }
        return DEFAULT_TIMEOUT_MS;
    }

    private boolean parseBoolean(Object raw, boolean defaultVal) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            return Boolean.parseBoolean(s.trim());
        }
        return defaultVal;
    }

    private String truncate(String s, int maxLen) {
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
