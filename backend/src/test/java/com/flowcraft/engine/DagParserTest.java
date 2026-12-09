package com.flowcraft.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.EdgeDef;
import com.flowcraft.engine.model.GraphDefinition;
import com.flowcraft.engine.model.NodeDef;
import com.flowcraft.engine.model.NodeType;
import com.flowcraft.engine.parser.DagParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DagParserTest {

    private DagParser parser;

    @BeforeEach
    void setUp() {
        parser = new DagParser(new ObjectMapper());
    }

    @Test
    void compilesDiamondParallelAndJoinGraph() {
        GraphDefinition graph = new GraphDefinition(
                List.of(
                        node("trigger", NodeType.MANUAL_TRIGGER),
                        node("http_a", NodeType.HTTP_REQUEST),
                        node("http_b", NodeType.HTTP_REQUEST),
                        node("notify", NodeType.NOTIFY)
                ),
                List.of(
                        edge("e1", "trigger", "http_a"),
                        edge("e2", "trigger", "http_b"),
                        edge("e3", "http_a", "notify"),
                        edge("e4", "http_b", "notify")
                )
        );

        CompiledDag dag = parser.compile(graph);

        assertThat(dag.entryNodeIds()).containsExactly("trigger");
        assertThat(dag.initialInDegree()).containsEntry("trigger", 0)
                .containsEntry("http_a", 1)
                .containsEntry("http_b", 1)
                .containsEntry("notify", 2);
        assertThat(dag.topologicalOrder().getFirst()).isEqualTo("trigger");
        assertThat(dag.topologicalOrder().getLast()).isEqualTo("notify");
        assertThat(dag.topologicalOrder()).containsExactlyInAnyOrder("trigger", "http_a", "http_b", "notify");
    }

    @Test
    void parsesRawCanvasJson() {
        String json = """
                {
                  "nodes": [
                    {"id":"n1","type":"MANUAL_TRIGGER","label":"手动","position":{"x":0,"y":0},"config":{}},
                    {"id":"n2","type":"CONDITION_IF","label":"判断","position":{"x":200,"y":0},"config":{"expression":"true"}}
                  ],
                  "edges": [
                    {"id":"e1","source":"n1","target":"n2"}
                  ]
                }
                """;

        CompiledDag dag = parser.parseAndCompile(json);

        assertThat(dag.topologicalOrder()).containsExactly("n1", "n2");
        assertThat(dag.getNode("n2").config()).containsEntry("expression", "true");
    }

    @Test
    void rejectsMultiNodeCycle() {
        GraphDefinition cyclic = new GraphDefinition(
                List.of(
                        node("start", NodeType.MANUAL_TRIGGER),
                        node("a", NodeType.HTTP_REQUEST),
                        node("b", NodeType.HTTP_REQUEST),
                        node("c", NodeType.HTTP_REQUEST)
                ),
                List.of(
                        edge("e1", "start", "a"),
                        edge("e2", "a", "b"),
                        edge("e3", "b", "c"),
                        edge("e4", "c", "a")
                )
        );

        assertThatThrownBy(() -> parser.compile(cyclic))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.WORKFLOW_INVALID_GRAPH);
    }

    @Test
    void rejectsSelfLoop() {
        GraphDefinition selfLoop = new GraphDefinition(
                List.of(node("a", NodeType.HTTP_REQUEST)),
                List.of(edge("e1", "a", "a"))
        );

        assertThatThrownBy(() -> parser.compile(selfLoop))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Self-loop");
    }

    @Test
    void rejectsDanglingEdgeAndDuplicateNodeIds() {
        GraphDefinition dangling = new GraphDefinition(
                List.of(node("a", NodeType.MANUAL_TRIGGER)),
                List.of(edge("e1", "a", "missing_node"))
        );
        assertThatThrownBy(() -> parser.compile(dangling))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("unknown target node");

        GraphDefinition duplicate = new GraphDefinition(
                List.of(node("dup", NodeType.MANUAL_TRIGGER), node("dup", NodeType.HTTP_REQUEST)),
                List.of()
        );
        assertThatThrownBy(() -> parser.compile(duplicate))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Duplicate node id");
    }

    @Test
    void rejectsEmptyGraph() {
        assertThatThrownBy(() -> parser.compile(new GraphDefinition(List.of(), List.of())))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("at least one node");
    }

    private NodeDef node(String id, NodeType type) {
        return new NodeDef(id, type, id, new NodeDef.Position(0, 0), Map.of());
    }

    private EdgeDef edge(String id, String source, String target) {
        return new EdgeDef(id, source, target, null, null, null);
    }
}
