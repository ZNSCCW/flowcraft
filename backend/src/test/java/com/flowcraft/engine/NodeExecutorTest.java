package com.flowcraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.HttpRequestExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.executor.UrlSecurityGuard;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeExecutorTest {

    private static HttpServer server;
    private static String baseUrl;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void startMockHttpServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/repo", exchange -> {
            byte[] resp = "{\"repo\":\"flowcraft\",\"stars\":520}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/echo", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String token = exchange.getRequestHeaders().getFirst("X-Demo-Token");
            String json = "{\"method\":\"" + exchange.getRequestMethod()
                    + "\",\"token\":\"" + (token == null ? "" : token)
                    + "\",\"received\":" + (reqBody.isBlank() ? "\"\"" : reqBody) + "}";
            byte[] resp = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/fail", exchange -> {
            byte[] resp = "{\"error\":\"upstream boom\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/api/redirect-ok", exchange -> {
            exchange.getResponseHeaders().add("Location", "/api/repo");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/api/redirect-ssrf", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/api/huge", exchange -> {
            byte[] resp = "x".repeat(12_000).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopMockHttpServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void registryDiscoversExecutorsAndRejectsUnsupportedType() {
        NodeExecutorRegistry registry = new NodeExecutorRegistry(List.of(
                new ManualTriggerExecutor(),
                new ConditionIfExecutor(new SafeExpressionEvaluator()),
                new HttpRequestExecutor(MAPPER)
        ));

        assertThat(registry.supports(NodeType.MANUAL_TRIGGER)).isTrue();
        assertThat(registry.supports(NodeType.CONDITION_IF)).isTrue();
        assertThat(registry.supports(NodeType.HTTP_REQUEST)).isTrue();
        assertThat(registry.supports(NodeType.LLM_CHAT)).isFalse();

        assertThatThrownBy(() -> registry.getRequired(NodeType.LLM_CHAT))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("No executor registered");
    }

    @Test
    void manualTriggerPassesRuntimePayloadOrFallsBackToDefault() {
        ManualTriggerExecutor executor = new ManualTriggerExecutor();
        NodeDef node = new NodeDef("trigger_1", NodeType.MANUAL_TRIGGER, "手动", null,
                Map.of("defaultPayload", Map.of("env", "dev")));

        NodeExecutionResult withRuntime = executor.execute(new NodeExecutionContext(
                1L, node, node.config(), Map.of("trigger", Map.of("env", "prod", "user", "alice"))));
        assertThat(withRuntime.output()).containsEntry("env", "prod").containsEntry("user", "alice");
        assertThat(withRuntime.selectedHandle()).isNull();

        NodeExecutionResult withDefault = executor.execute(new NodeExecutionContext(
                2L, node, node.config(), Map.of()));
        assertThat(withDefault.output()).containsEntry("env", "dev").containsKey("triggeredAt");
    }

    @Test
    void conditionIfSelectsTrueOrFalseAndValidatesExpressionSyntax() {
        ConditionIfExecutor executor = new ConditionIfExecutor(new SafeExpressionEvaluator());
        NodeDef node = new NodeDef("if_1", NodeType.CONDITION_IF, "星标判断", null,
                Map.of("expression", "http_1.status == 200 && http_1.body.stars >= 500"));

        executor.validateConfig(node);

        NodeExecutionResult yes = executor.execute(new NodeExecutionContext(
                1L, node, node.config(), Map.of("http_1", Map.of("status", 200, "body", Map.of("stars", 520)))));
        assertThat(yes.selectedHandle()).isEqualTo("true");
        assertThat(yes.output()).containsEntry("matched", true);

        NodeExecutionResult no = executor.execute(new NodeExecutionContext(
                1L, node, node.config(), Map.of("http_1", Map.of("status", 200, "body", Map.of("stars", 10)))));
        assertThat(no.selectedHandle()).isEqualTo("false");
        assertThat(no.output()).containsEntry("matched", false);

        NodeDef badIf = new NodeDef("if_bad", NodeType.CONDITION_IF, "坏表达式", null,
                Map.of("expression", "http_1.msg matches '(a+)+$'"));
        assertThatThrownBy(() -> executor.validateConfig(badIf))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Disallowed construct");
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpExecutorHandlesGetPostRedirectAndFailureModes() throws Exception {
        HttpRequestExecutor executor = new HttpRequestExecutor(MAPPER, new UrlSecurityGuard(true), 3, 1_048_576);

        // 1) GET + auto JSON parsing
        NodeDef getNode = new NodeDef("http_get", NodeType.HTTP_REQUEST, "GET", null,
                Map.of("method", "GET", "url", baseUrl + "/api/repo"));
        NodeExecutionResult getRes = executor.execute(new NodeExecutionContext(1L, getNode, getNode.config(), Map.of()));
        assertThat(getRes.output()).containsEntry("status", 200).containsEntry("ok", true);
        Map<String, Object> body = (Map<String, Object>) getRes.output().get("body");
        assertThat(body).containsEntry("repo", "flowcraft").containsEntry("stars", 520);

        // 2) POST + JSON body + custom header
        Map<String, Object> postCfg = Map.of(
                "method", "POST",
                "url", baseUrl + "/api/echo",
                "headers", Map.of("X-Demo-Token", "secret-42"),
                "body", Map.of("action", "ping")
        );
        NodeDef postNode = new NodeDef("http_post", NodeType.HTTP_REQUEST, "POST", null, postCfg);
        NodeExecutionResult postRes = executor.execute(new NodeExecutionContext(1L, postNode, postCfg, Map.of()));
        assertThat(postRes.output()).containsEntry("status", 201).containsEntry("ok", true);
        Map<String, Object> echoBody = (Map<String, Object>) postRes.output().get("body");
        assertThat(echoBody).containsEntry("method", "POST").containsEntry("token", "secret-42");

        // 3) Valid 302 redirect followed manually
        Map<String, Object> redirCfg = Map.of("method", "GET", "url", baseUrl + "/api/redirect-ok");
        NodeExecutionResult redirRes = executor.execute(new NodeExecutionContext(1L, getNode, redirCfg, Map.of()));
        assertThat(redirRes.output()).containsEntry("status", 200).containsEntry("redirectCount", 1);

        // 4) 500 error with failOnHttpError=false vs true
        Map<String, Object> softFailCfg = Map.of("method", "GET", "url", baseUrl + "/api/fail", "failOnHttpError", false);
        NodeExecutionResult softRes = executor.execute(new NodeExecutionContext(1L, getNode, softFailCfg, Map.of()));
        assertThat(softRes.output()).containsEntry("status", 500).containsEntry("ok", false);

        Map<String, Object> hardFailCfg = Map.of("method", "GET", "url", baseUrl + "/api/fail", "failOnHttpError", true);
        assertThatThrownBy(() -> executor.execute(new NodeExecutionContext(1L, getNode, hardFailCfg, Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");

        // 5) Malformed URL & non-HTTP scheme wrapped as deterministic BusinessException
        assertThatThrownBy(() -> executor.execute(new NodeExecutionContext(1L, getNode,
                Map.of("method", "GET", "url", "http://bad host:abc"), Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Malformed HTTP URL");

        assertThatThrownBy(() -> executor.execute(new NodeExecutionContext(1L, getNode,
                Map.of("method", "GET", "url", "file:///etc/passwd"), Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("only allows http/https");
    }

    @Test
    void urlSecurityGuardBlocksPrivateCloudMetadataAnd302SsrfAndOversizedResponse() throws Exception {
        UrlSecurityGuard strictGuard = new UrlSecurityGuard(false);

        List<String> blockedIps = List.of(
                "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.10",
                "169.254.169.254", "100.100.100.200", "0.0.0.0", "224.0.0.1",
                "::1", "fc00::1", "fe80::1"
        );
        for (String ip : blockedIps) {
            assertThat(UrlSecurityGuard.isBlockedAddress(InetAddress.getByName(ip)))
                    .as("IP must be blocked: " + ip)
                    .isTrue();
        }
        assertThat(UrlSecurityGuard.isBlockedAddress(InetAddress.getByName("93.184.216.34"))).isFalse();

        // Direct private request blocked by default HttpRequestExecutor
        HttpRequestExecutor defaultExecutor = new HttpRequestExecutor(MAPPER);
        NodeDef node = new NodeDef("ssrf", NodeType.HTTP_REQUEST, "SSRF", null, Map.of());
        assertThatThrownBy(() -> defaultExecutor.execute(new NodeExecutionContext(
                1L, node, Map.of("method", "GET", "url", baseUrl + "/api/repo"), Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Blocked outbound request");

        // 302 Redirect SSRF bypass test: allow hop 1 mock server, enforce strict check on hop 2 (169.254.169.254)
        UrlSecurityGuard hopCheckingGuard = new UrlSecurityGuard(false) {
            @Override
            public void validateUri(URI uri) {
                if ("127.0.0.1".equals(uri.getHost()) && uri.getPort() == server.getAddress().getPort()) {
                    return;
                }
                super.validateUri(uri);
            }
        };
        HttpRequestExecutor redirectGuardExecutor = new HttpRequestExecutor(MAPPER, hopCheckingGuard, 3, 4096);
        assertThatThrownBy(() -> redirectGuardExecutor.execute(new NodeExecutionContext(
                1L, node, Map.of("method", "GET", "url", baseUrl + "/api/redirect-ssrf"), Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Blocked outbound request");

        // Streaming bounded body read aborts oversized 12KB response when cap is 4096 bytes
        assertThatThrownBy(() -> redirectGuardExecutor.execute(new NodeExecutionContext(
                1L, node, Map.of("method", "GET", "url", baseUrl + "/api/huge"), Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("exceeded max limit");
    }
}
