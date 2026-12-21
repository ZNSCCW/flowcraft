package com.flowcraft.engine.expression;

import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.SpelEvaluationException;
import org.springframework.expression.spel.SpelNode;
import org.springframework.expression.spel.SpelParseException;
import org.springframework.expression.spel.ast.BooleanLiteral;
import org.springframework.expression.spel.ast.CompoundExpression;
import org.springframework.expression.spel.ast.Elvis;
import org.springframework.expression.spel.ast.FloatLiteral;
import org.springframework.expression.spel.ast.Indexer;
import org.springframework.expression.spel.ast.IntLiteral;
import org.springframework.expression.spel.ast.LongLiteral;
import org.springframework.expression.spel.ast.NullLiteral;
import org.springframework.expression.spel.ast.OpAnd;
import org.springframework.expression.spel.ast.OpDivide;
import org.springframework.expression.spel.ast.OpEQ;
import org.springframework.expression.spel.ast.OpGE;
import org.springframework.expression.spel.ast.OpGT;
import org.springframework.expression.spel.ast.OpLE;
import org.springframework.expression.spel.ast.OpLT;
import org.springframework.expression.spel.ast.OpMinus;
import org.springframework.expression.spel.ast.OpModulus;
import org.springframework.expression.spel.ast.OpMultiply;
import org.springframework.expression.spel.ast.OpNE;
import org.springframework.expression.spel.ast.OpOr;
import org.springframework.expression.spel.ast.OpPlus;
import org.springframework.expression.spel.ast.OperatorNot;
import org.springframework.expression.spel.ast.PropertyOrFieldReference;
import org.springframework.expression.spel.ast.RealLiteral;
import org.springframework.expression.spel.ast.StringLiteral;
import org.springframework.expression.spel.ast.Ternary;
import org.springframework.expression.spel.standard.SpelExpression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * Hardened read-only SpEL evaluator for {@code CONDITION_IF} nodes.
 * <p>
 * Security model (fail-closed AST whitelist):
 * 1) Expression length capped at 512 chars.
 * 2) Parsed SpEL AST is recursively inspected against a strict node whitelist:
 *    only property navigation, indexing, literals, comparisons, logical/arithmetic operators,
 *    and ternary/elvis are permitted. Type references, constructors, method calls, Bean refs,
 *    regex {@code matches} (ReDoS), power {@code ^}, inline lists/maps, selection/projection,
 *    and assignments are ALL rejected without false positives on normal strings or field names.
 * 3) AST depth (<= 16) and total node count (<= 64) are bounded.
 * 4) Runtime evaluation runs inside {@link SimpleEvaluationContext} with only
 *    {@link ReadOnlyMapAccessor} and zero method resolvers.
 */
@Component
public class SafeExpressionEvaluator {

    private static final int MAX_EXPRESSION_LENGTH = 512;
    private static final int MAX_AST_DEPTH = 16;
    private static final int MAX_AST_NODES = 64;

    private static final Set<Class<? extends SpelNode>> ALLOWED_AST_NODES = Set.of(
            CompoundExpression.class,
            PropertyOrFieldReference.class,
            Indexer.class,
            NullLiteral.class,
            BooleanLiteral.class,
            IntLiteral.class,
            LongLiteral.class,
            FloatLiteral.class,
            RealLiteral.class,
            StringLiteral.class,
            OpEQ.class,
            OpNE.class,
            OpGT.class,
            OpGE.class,
            OpLT.class,
            OpLE.class,
            OpAnd.class,
            OpOr.class,
            OperatorNot.class,
            OpPlus.class,
            OpMinus.class,
            OpMultiply.class,
            OpDivide.class,
            OpModulus.class,
            Ternary.class,
            Elvis.class
    );

    private final ExpressionParser parser = new SpelExpressionParser();
    private final ReadOnlyMapAccessor mapAccessor = new ReadOnlyMapAccessor();

    /**
     * Parses and validates expression syntax and AST safety without evaluating runtime data.
     * Used by {@code /validate} to reject malformed or unsafe expressions before execution.
     */
    public void validateSyntax(String rawExpression) {
        parseAndInspect(rawExpression);
    }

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
        Expression parsed = parseAndInspect(rawExpression);
        Map<String, Object> safeRoot = (context == null) ? Map.of() : context;
        SimpleEvaluationContext evalContext = SimpleEvaluationContext
                .forPropertyAccessors(mapAccessor)
                .withRootObject(safeRoot)
                .build();

        try {
            return parsed.getValue(evalContext);
        } catch (SpelEvaluationException ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression evaluation failed: " + ex.getMessage());
        }
    }

    private Expression parseAndInspect(String rawExpression) {
        String expr = normalize(rawExpression);
        if (expr.length() > MAX_EXPRESSION_LENGTH) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression exceeds max length of " + MAX_EXPRESSION_LENGTH);
        }

        Expression parsed;
        try {
            parsed = parser.parseExpression(expr);
        } catch (SpelParseException ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression syntax error: " + ex.getMessage());
        }

        if (!(parsed instanceof SpelExpression spelExpr)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Unsupported expression implementation");
        }
        SpelNode rootAst = spelExpr.getAST();
        if (rootAst == null) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Empty expression AST");
        }

        int[] nodeCounter = new int[]{0};
        inspectAst(rootAst, 1, nodeCounter);
        return parsed;
    }

    private void inspectAst(SpelNode node, int depth, int[] counter) {
        if (depth > MAX_AST_DEPTH) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression exceeds max AST depth of " + MAX_AST_DEPTH);
        }
        if (++counter[0] > MAX_AST_NODES) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Expression exceeds max AST node count of " + MAX_AST_NODES);
        }
        if (!ALLOWED_AST_NODES.contains(node.getClass())) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Disallowed construct in expression sandbox: " + node.getClass().getSimpleName());
        }
        int childCount = node.getChildCount();
        for (int i = 0; i < childCount; i++) {
            inspectAst(node.getChild(i), depth + 1, counter);
        }
    }

    private String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Condition expression cannot be blank");
        }
        String trimmed = raw.trim();
        // Only strip outer {{ ... }} when the entire expression is wrapped as a single block
        if (trimmed.startsWith("{{") && trimmed.endsWith("}}")
                && trimmed.indexOf("}}") == trimmed.length() - 2) {
            trimmed = trimmed.substring(2, trimmed.length() - 2).trim();
        }
        if (trimmed.isEmpty()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Condition expression cannot be blank");
        }
        return trimmed;
    }
}
