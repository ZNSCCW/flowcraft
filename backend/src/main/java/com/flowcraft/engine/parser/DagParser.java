package com.flowcraft.engine.parser;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;
import com.flowcraft.engine.model.CompiledDag;
import com.flowcraft.engine.model.EdgeDef;
import com.flowcraft.engine.model.GraphDefinition;
import com.flowcraft.engine.model.NodeDef;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parses raw workflow canvas JSON into a validated {@link CompiledDag} using Kahn's algorithm.
 */
@Component
public class DagParser {

    private final ObjectMapper objectMapper;

    public DagParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public CompiledDag parseAndCompile(String graphJson) {
        if (graphJson == null || graphJson.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Workflow graph JSON is empty");
        }
        try {
            GraphDefinition graph = objectMapper.readValue(graphJson, GraphDefinition.class);
            return compile(graph);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Invalid graph JSON: " + ex.getMessage());
        }
    }

    public CompiledDag compile(GraphDefinition graph) {
        if (graph == null || graph.nodes().isEmpty()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Workflow must contain at least one node");
        }

        Map<String, NodeDef> nodesById = new LinkedHashMap<>();
        Map<String, List<EdgeDef>> outgoing = new LinkedHashMap<>();
        Map<String, List<EdgeDef>> incoming = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();

        for (NodeDef node : graph.nodes()) {
            if (node == null || node.id() == null || node.id().isBlank()) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Every node must have a non-blank id");
            }
            if (node.type() == null) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Node '" + node.id() + "' has missing or unsupported type");
            }
            if (nodesById.put(node.id(), node) != null) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Duplicate node id detected: " + node.id());
            }
            outgoing.put(node.id(), new ArrayList<>());
            incoming.put(node.id(), new ArrayList<>());
            inDegree.put(node.id(), 0);
        }

        Set<String> seenEdgeKeys = new HashSet<>();
        for (EdgeDef edge : graph.edges()) {
            if (edge == null || edge.source() == null || edge.target() == null) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Edge must specify both source and target");
            }
            if (!nodesById.containsKey(edge.source())) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Edge references unknown source node: " + edge.source());
            }
            if (!nodesById.containsKey(edge.target())) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Edge references unknown target node: " + edge.target());
            }
            if (edge.source().equals(edge.target())) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Self-loop detected on node: " + edge.source());
            }
            String edgeKey = edge.source() + "->" + edge.target() + "#" + String.valueOf(edge.sourceHandle());
            if (!seenEdgeKeys.add(edgeKey)) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Duplicate edge detected between " + edge.source() + " and " + edge.target());
            }

            outgoing.get(edge.source()).add(edge);
            incoming.get(edge.target()).add(edge);
            inDegree.put(edge.target(), inDegree.get(edge.target()) + 1);
        }

        // Kahn's algorithm for topological ordering and cycle detection
        Map<String, Integer> workingInDegree = new LinkedHashMap<>(inDegree);
        Deque<String> readyQueue = new ArrayDeque<>();
        List<String> entryNodes = new ArrayList<>();

        for (Map.Entry<String, Integer> entry : workingInDegree.entrySet()) {
            if (entry.getValue() == 0) {
                readyQueue.addLast(entry.getKey());
                entryNodes.add(entry.getKey());
            }
        }

        List<String> topoOrder = new ArrayList<>(nodesById.size());
        while (!readyQueue.isEmpty()) {
            String current = readyQueue.removeFirst();
            topoOrder.add(current);
            for (EdgeDef edge : outgoing.get(current)) {
                String next = edge.target();
                int remaining = workingInDegree.get(next) - 1;
                workingInDegree.put(next, remaining);
                if (remaining == 0) {
                    readyQueue.addLast(next);
                }
            }
        }

        if (topoOrder.size() != nodesById.size()) {
            List<String> cyclicNodes = workingInDegree.entrySet().stream()
                    .filter(e -> e.getValue() > 0)
                    .map(Map.Entry::getKey)
                    .toList();
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "Cycle detected in workflow graph involving nodes: " + cyclicNodes);
        }

        Map<String, List<EdgeDef>> immutableOut = new LinkedHashMap<>();
        outgoing.forEach((k, v) -> immutableOut.put(k, List.copyOf(v)));
        Map<String, List<EdgeDef>> immutableIn = new LinkedHashMap<>();
        incoming.forEach((k, v) -> immutableIn.put(k, List.copyOf(v)));

        return new CompiledDag(
                Collections.unmodifiableMap(nodesById),
                Collections.unmodifiableMap(immutableOut),
                Collections.unmodifiableMap(immutableIn),
                Collections.unmodifiableMap(inDegree),
                List.copyOf(topoOrder),
                List.copyOf(entryNodes)
        );
    }
}
