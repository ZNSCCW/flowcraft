package com.flowcraft.engine.model;

import java.util.List;
import java.util.Map;

/**
 * Validated, pre-indexed DAG representation ready for topological scheduling.
 */
public record CompiledDag(
        Map<String, NodeDef> nodesById,
        Map<String, List<EdgeDef>> outgoingEdges,
        Map<String, List<EdgeDef>> incomingEdges,
        Map<String, Integer> initialInDegree,
        List<String> topologicalOrder,
        List<String> entryNodeIds
) {

    public NodeDef getNode(String nodeId) {
        return nodesById.get(nodeId);
    }

    public List<EdgeDef> getOutgoing(String nodeId) {
        return outgoingEdges.getOrDefault(nodeId, List.of());
    }

    public List<EdgeDef> getIncoming(String nodeId) {
        return incomingEdges.getOrDefault(nodeId, List.of());
    }
}
