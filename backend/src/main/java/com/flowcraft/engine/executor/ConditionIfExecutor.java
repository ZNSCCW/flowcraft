package com.flowcraft.engine.executor;

import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.expression.SafeExpressionEvaluator;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class ConditionIfExecutor implements NodeExecutor {

    private final SafeExpressionEvaluator expressionEvaluator;

    public ConditionIfExecutor(SafeExpressionEvaluator expressionEvaluator) {
        this.expressionEvaluator = expressionEvaluator;
    }

    @Override
    public NodeType supportedType() {
        return NodeType.CONDITION_IF;
    }

    @Override
    public void validateConfig(NodeDef node) {
        Object expr = node.config().get("expression");
        if (!(expr instanceof String s) || s.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "CONDITION_IF node '" + node.id() + "' requires a non-blank 'expression'");
        }
        expressionEvaluator.validateSyntax(s);
    }

    @Override
    public NodeExecutionResult execute(NodeExecutionContext context) {
        validateConfig(context.node());
        // Evaluate raw expression directly against typed runtimeVariables inside the SpEL sandbox
        String rawExpression = String.valueOf(context.node().config().get("expression"));
        boolean matched = expressionEvaluator.evaluateBoolean(rawExpression, context.runtimeVariables());
        String branch = matched ? "true" : "false";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("expression", rawExpression);
        out.put("matched", matched);
        out.put("branch", branch);
        return NodeExecutionResult.branch(out, branch);
    }
}
