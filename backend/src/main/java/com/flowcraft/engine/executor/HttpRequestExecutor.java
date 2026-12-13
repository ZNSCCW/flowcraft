package com.flowcraft.engine.executor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class HttpRequestExecutor implements NodeExecutor {

    private static final Set<String> ALLOWED_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD");
    private static final int DEFAULT_TIMEOUT_MS = 10_000;
    private static final int MIN_TIMEOUT_MS = 500;
    private static final int MAX_TIMEOUT_MS = 60_000;

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public HttpRequestExecutor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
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
    }

    @Override
    public NodeExecutionResult execute(NodeExecutionContext context) throws Exception {
        Map<String, Object> cfg = context.resolvedConfig();
        String url = String.valueOf(cfg.getOrDefault("url", "")).trim();
        if (url.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "HTTP_REQUEST node '" + context.node().id() + "' resolved url is blank");
        }

        URI uri = URI.create(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "HTTP_REQUEST only allows http/https URLs, got: " + scheme);
        }

        String method = String.valueOf(cfg.getOrDefault("method", "GET")).trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Unsupported HTTP method: " + method);
        }

        int timeoutMs = parseTimeout(cfg.get("timeoutMs"));
        boolean failOnHttpError = parseBoolean(cfg.get("failOnHttpError"), false);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(uri)
                .timeout(Duration.ofMillis(timeoutMs));

        boolean hasContentType = false;
        Object headersObj = cfg.get("headers");
        if (headersObj instanceof Map<?, ?> headerMap) {
            for (Map.Entry<?, ?> entry : headerMap.entrySet()) {
                String key = String.valueOf(entry.getKey()).trim();
                if (!key.isEmpty() && entry.getValue() != null) {
                    reqBuilder.header(key, String.valueOf(entry.getValue()));
                    if ("content-type".equalsIgnoreCase(key)) {
                        hasContentType = true;
                    }
                }
            }
        }

        HttpRequest.BodyPublisher bodyPublisher = buildBodyPublisher(cfg.get("body"), hasContentType, reqBuilder);
        reqBuilder.method(method, bodyPublisher);

        long startNanos = System.nanoTime();
        HttpResponse<String> response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;

        int status = response.statusCode();
        String rawBody = response.body() == null ? "" : response.body();
        Object parsedBody = tryParseJson(rawBody);

        if (failOnHttpError && status >= 400) {
            throw new IllegalStateException("HTTP request failed with status " + status + ": " + truncate(rawBody, 300));
        }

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
        out.put("rawBody", rawBody);
        out.put("durationMs", durationMs);
        return NodeExecutionResult.of(out);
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
