package com.flowcraft.engine;

import com.flowcraft.common.BusinessException;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.expression.TemplateResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExpressionEngineTest {

    private TemplateResolver templateResolver;
    private SafeExpressionEvaluator evaluator;
    private Map<String, Object> sampleContext;

    @BeforeEach
    void setUp() {
        templateResolver = new TemplateResolver();
        evaluator = new SafeExpressionEvaluator();
        sampleContext = Map.of(
                "trigger", Map.of(
                        "user", "ZNSCCW",
                        "body", Map.of("repo", "flowcraft", "threshold", 100)
                ),
                "http_1", Map.of(
                        "status", 200,
                        "body", Map.of(
                                "stars", 256,
                                "msg", "service timeout detected",
                                "items", List.of(
                                        Map.of("name", "alpha", "price", 40),
                                        Map.of("name", "beta", "price", 180)
                                )
                        )
                )
        );
    }

    @Test
    void templateResolverPreservesTypesForExactPlaceholder() {
        Object stars = templateResolver.resolveString("{{http_1.body.stars}}", sampleContext);
        assertThat(stars).isInstanceOf(Integer.class).isEqualTo(256);

        Object itemName = templateResolver.resolveString("{{http_1.body.items[1].name}}", sampleContext);
        assertThat(itemName).isEqualTo("beta");
    }

    @Test
    void templateResolverInterpolatesMixedStringsAndNestedMaps() {
        Map<String, Object> rawConfig = Map.of(
                "url", "https://api.example.com/repos/{{trigger.user}}/{{trigger.body.repo}}",
                "headers", Map.of("X-Stars", "{{http_1.body.stars}}"),
                "tags", List.of("{{http_1.body.items[0].name}}", "missing={{http_1.body.nonexistent}}")
        );

        Map<String, Object> resolved = templateResolver.resolveMap(rawConfig, sampleContext);

        assertThat(resolved.get("url")).isEqualTo("https://api.example.com/repos/ZNSCCW/flowcraft");
        assertThat(resolved.get("headers")).isEqualTo(Map.of("X-Stars", 256));
        assertThat(resolved.get("tags")).isEqualTo(List.of("alpha", "missing="));
    }

    @Test
    void sandboxEvaluatesValidConditionsAndRegex() {
        assertThat(evaluator.evaluateBoolean(
                "http_1.status == 200 && http_1.body.stars > trigger.body.threshold", sampleContext))
                .isTrue();

        assertThat(evaluator.evaluateBoolean(
                "http_1.body.items[1].price >= 180 && http_1.body.msg matches '.*timeout.*'", sampleContext))
                .isTrue();

        assertThat(evaluator.evaluateBoolean("{{ http_1.status == 500 }}", sampleContext))
                .isFalse();
    }

    @Test
    void sandboxBlocksRceAndUnsafeReflectionPayloads() {
        List<String> attacks = List.of(
                "T(java.lang.Runtime).getRuntime().exec('calc')",
                "new java.lang.ProcessBuilder('whoami').start()",
                "trigger.getClass().forName('java.lang.Runtime')",
                "@workflowService.delete(1L, 1L)",
                "http_1.body.msg.substring(0, 3)"
        );

        for (String attack : attacks) {
            assertThatThrownBy(() -> evaluator.evaluateBoolean(attack, sampleContext))
                    .as("Attack payload must be blocked: " + attack)
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void sandboxBlocksOversizedExpression() {
        String huge = "1 == 1 && ".repeat(70) + "true";
        assertThatThrownBy(() -> evaluator.evaluateBoolean(huge, sampleContext))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("max length");
    }
}
