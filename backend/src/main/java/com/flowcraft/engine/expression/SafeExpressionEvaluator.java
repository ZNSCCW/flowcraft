package com.flowcraft.engine.expression;

import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelParseException;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Sandboxed SpEL evaluator for {@code CONDITION_IF} nodes.
 * <p>
 * Defense in depth:
 * 1) Pre-parse guard blocks type references ({@code T(...)}), constructors ({@code new ...}),
 *    Spring bean refs ({@code @bean}), reflection tokens, and oversized expressions.
 * 2) Evaluation runs strictly inside {@link SimpleEvaluationContext} with only
 *    {@link ReadOnlyMapAccessor} and NO instance/static method resolvers.
 */
@Component
public class SafeExpressionEvaluator {

    private static final int MAX_EXPRESSION_LENGTH = 512;
    private static final Pattern FORBIDDEN_TOKENS = Pattern.compile(
            "(?i)(?:\\bT\\s*\\(|\\bnew\\s+[a-zA-Z]|\\bgetClass\\b|\\bclassLoader\\b|\\bRuntime\\b|\\bProcessBuilder\\b|@[a-zA-Z_])"
    );

    private final ExpressionParser parser = new SpelExpressionParser();
    private final ReadOnlyMapAccessor mapAccessor = new ReadOnlyMapAccessor();

    public boolean evaluateBoolean(String rawExpression, Map<String, Object> context) {
        Object result = evaluate(rawExpression, context);
        if (result == null) {
            return false;
        }
        if (result instanceof Boolean b) {
            return b;
        }
        if (result instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (result instanceof String s) {
            String trimmed = s.trim();
            return !trimmed.isEmpty() && !"false".equalsIgnoreCase(trimmed) && !"0".equals(trimmed);
        }
        return true;
    }

    public Object evaluate(String rawExpression, Map<String, Object> context) {
        String expr = normalize(rawExpression);
        validateSafety(expr);

        Map<String, Object> safeRoot = (context == null) ? Map.of() : context;
        SimpleEvaluationContext evalContext = SimpleEvaluationContext
                .forPropertyAccessors(mapAccessor)
                .withRootObject(safeRoot)
                .build();

        try {
            Expression parsed = parser.parseExpression(expr);
            return parsed.getValue(evalContext);
        } catch (SpelParseException | SpelEvaluationException ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression evaluation failed: " + ex.getMessage());
        }
    }

    private String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Condition expression cannot be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{{") && trimmed.endsWith("}}")) {
            trimmed = trimmed.substring(2, trimmed.length() - 2).trim();
        }
        if (trimmed.isEmpty()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Condition expression cannot be blank");
        }
        return trimmed;
    }

    private void validateSafety(String expr) {
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression exceeds max length of " + MAX_EXPRESSION_LENGTH);
        }
        if (FORBIDDEN_TOKENS.matcher(expr).find()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Forbidden construct detected in expression sandbox");
        }
    }
}
