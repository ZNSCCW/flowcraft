package com.flowcraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.engine.executor.ConditionIfExecutor;
import com.flowcraft.engine.executor.HttpRequestExecutor;
import com.flowcraft.engine.executor.ManualTriggerExecutor;
import com.flowcraft.engine.executor.NodeExecutionContext;
import com.flowcraft.engine.executor.NodeExecutionResult;
import com.flowcraft.engine.executor.NodeExecutorRegistry;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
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
    void conditionIfSelectsTrueOrFalseBranchHandle() {
        ConditionIfExecutor executor = new ConditionIfExecutor(new SafeExpressionEvaluator());
        NodeDef node = new NodeDef("if_1", NodeType.CONDITION_IF, "星标判断", null,
                Map.of("expression", "http_1.status == 200 && http_1.body.stars >= 500"));

        NodeExecutionResult yes = executor.execute(new NodeExecutionContext(
                1L, node, node.config(), Map.of("http_1", Map.of("status", 200, "body", Map.of("stars", 520)))));
        assertThat(yes.selectedHandle()).isEqualTo("true");
        assertThat(yes.output()).containsEntry("matched", true);

        NodeExecutionResult no = executor.execute(new NodeExecutionContext(
                1L, node, node.config(), Map.of("http_1", Map.of("status", 200, "body", Map.of("stars", 10)))));
        assertThat(no.selectedHandle()).isEqualTo("false");
        assertThat(no.output()).containsEntry("matched", false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpExecutorHandlesGetPostJsonAndFailureModes() throws Exception {
        HttpRequestExecutor executor = new HttpRequestExecutor(MAPPER);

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

        // 3) 500 error with failOnHttpError=false vs true
        Map<String, Object> softFailCfg = Map.of("method", "GET", "url", baseUrl + "/api/fail", "failOnHttpError", false);
        NodeExecutionResult softRes = executor.execute(new NodeExecutionContext(1L, getNode, softFailCfg, Map.of()));
        assertThat(softRes.output()).containsEntry("status", 500).containsEntry("ok", false);

        Map<String, Object> hardFailCfg = Map.of("method", "GET", "url", baseUrl + "/api/fail", "failOnHttpError", true);
        assertThatThrownBy(() -> executor.execute(new NodeExecutionContext(1L, getNode, hardFailCfg, Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");

        // 4) Non-HTTP scheme rejected
        Map<String, Object> fileCfg = Map.of("method", "GET", "url", "file:///etc/passwd");
        assertThatThrownBy(() -> executor.execute(new NodeExecutionContext(1L, getNode, fileCfg, Map.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("only allows http/https");
    }
}
