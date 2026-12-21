-- FlowCraft V2: Execution graph snapshot & per-node config fingerprint / branch handle lineage

ALTER TABLE wf_execution
    ADD COLUMN graph_json JSON NULL COMMENT 'Graph JSON snapshot captured at execution time' AFTER trigger_payload;

ALTER TABLE wf_node_execution
    ADD COLUMN config_hash VARCHAR(64) NULL COMMENT 'SHA-256 fingerprint of node type, config, and incoming edges' AFTER node_type,
    ADD COLUMN selected_handle VARCHAR(64) NULL COMMENT 'Branch handle selected by this node (e.g. true/false)' AFTER reused;
