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
                        "email", "alice@example.com",
                        "label", "new user",
                        "body", Map.of("repo", "flowcraft", "threshold", 100)
                ),
                "http_1", Map.of(
                        "status", 200,
                        "body", Map.of(
                                "stars", 256,
                                "runtime", "java21",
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

        // Overflowed index must safely return null instead of throwing NumberFormatException
        assertThat(templateResolver.extractPath("http_1.body.items[999999999999].name", sampleContext)).isNull();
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
    void astSandboxEvaluatesValidConditionsWithoutRegexFalsePositives() {
        assertThat(evaluator.evaluateBoolean(
                "http_1.status == 200 && http_1.body.stars > trigger.body.threshold", sampleContext))
                .isTrue();

        assertThat(evaluator.evaluateBoolean(
                "http_1.body.items[1].price >= 180 && http_1.body.runtime == 'java21'", sampleContext))
                .isTrue();

        // Strings containing '@', 'new ', or field named 'runtime' must NOT be false-positived
        assertThat(evaluator.evaluateBoolean(
                "trigger.email == 'alice@example.com' && trigger.label == 'new user'", sampleContext))
                .isTrue();

        assertThat(evaluator.evaluateBoolean("{{ http_1.status == 500 }}", sampleContext))
                .isFalse();
    }

    @Test
    void astSandboxBlocksRceRedosAndCollectionExplosionPayloads() {
        List<String> attacks = List.of(
                "T(java.lang.Runtime).getRuntime().exec('calc')",
                "new java.lang.ProcessBuilder('whoami').start()",
                "trigger.getClass().forName('java.lang.Runtime')",
                "@workflowService.delete(1L, 1L)",
                "http_1.body.msg.substring(0, 3)",
                // ReDoS via matches operator
                "'aaaaaaaaaaaaaaaaaaaaaaaaaaaa!' matches '(a+)+$'",
                // Inline collection / selection / projection / power DoS
                "{1, 2, 3}[0] == 1",
                "{a: 1}['a'] == 1",
                "http_1.body.items.?[price > 10]",
                "http_1.body.items.![name]",
                "2 ^ 30 > 0",
                // Broken double-placeholder wrapper must not silently corrupt expression
                "{{http_1.status}} == {{trigger.body.threshold}}"
        );

        for (String attack : attacks) {
            assertThatThrownBy(() -> evaluator.evaluateBoolean(attack, sampleContext))
                    .as("Attack or disallowed payload must be blocked: " + attack)
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void astSandboxEnforcesLengthAndNodeCountBoundsAndSyntaxValidation() {
        String huge = "1 == 1 && ".repeat(70) + "true";
        assertThatThrownBy(() -> evaluator.validateSyntax(huge))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("max length");

        assertThatThrownBy(() -> evaluator.validateSyntax("http_1.status === 200"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("syntax error");

        evaluator.validateSyntax("http_1.status == 200 && trigger.body.threshold >= 10");
    }
}
