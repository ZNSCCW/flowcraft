-- FlowCraft M1 Core Schema (7 Tables)

CREATE TABLE IF NOT EXISTS sys_user (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL COMMENT 'Unique login username',
    password_hash VARCHAR(128) NOT NULL COMMENT 'BCrypt hashed password',
    nickname      VARCHAR(64)  NOT NULL COMMENT 'Display name',
    role          VARCHAR(32)  NOT NULL DEFAULT 'USER' COMMENT 'USER / ADMIN',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '1=enabled, 0=disabled',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_sys_user_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='System users';

CREATE TABLE IF NOT EXISTS wf_workflow (
    id                   BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    owner_id             BIGINT       NOT NULL COMMENT 'Creator user id',
    name                 VARCHAR(128) NOT NULL COMMENT 'Workflow name',
    description          VARCHAR(512) NULL     COMMENT 'Workflow description',
    status               VARCHAR(32)  NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT / PUBLISHED / DISABLED',
    draft_graph_json     JSON         NOT NULL COMMENT 'Editable canvas graph definition JSON',
    published_version_id BIGINT       NULL     COMMENT 'Active published version id',
    cron_expr            VARCHAR(64)  NULL     COMMENT 'Optional cron expression for schedule trigger',
    cron_enabled         TINYINT      NOT NULL DEFAULT 0 COMMENT '1=cron active, 0=inactive',
    webhook_token        VARCHAR(64)  NULL     COMMENT 'Unique token for webhook trigger URL',
    created_at           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at           DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_wf_workflow_owner (owner_id, updated_at),
    UNIQUE KEY uk_wf_workflow_webhook (webhook_token)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Workflow definitions';

CREATE TABLE IF NOT EXISTS wf_workflow_version (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workflow_id  BIGINT       NOT NULL COMMENT 'Reference to wf_workflow.id',
    version_no   INT          NOT NULL COMMENT 'Monotonically increasing version number',
    graph_json   JSON         NOT NULL COMMENT 'Immutable published DAG JSON snapshot',
    release_note VARCHAR(256) NULL     COMMENT 'Version release note',
    created_by   BIGINT       NOT NULL COMMENT 'Publisher user id',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_wf_version_wf_no (workflow_id, version_no),
    KEY idx_wf_version_wf (workflow_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Immutable workflow published versions';

CREATE TABLE IF NOT EXISTS wf_execution (
    id                  BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    workflow_id         BIGINT      NOT NULL COMMENT 'Workflow id',
    version_id          BIGINT      NULL     COMMENT 'Published version id (null if draft dry-run)',
    owner_id            BIGINT      NOT NULL COMMENT 'Owner user id',
    trigger_type        VARCHAR(32) NOT NULL COMMENT 'MANUAL / CRON / WEBHOOK / RESUME',
    parent_execution_id BIGINT      NULL     COMMENT 'Original execution id when resumed from failure',
    status              VARCHAR(32) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / RUNNING / SUCCESS / FAILED / CANCELED',
    trigger_payload     JSON        NULL     COMMENT 'Input payload from trigger',
    error_message       TEXT        NULL     COMMENT 'Top-level error summary if failed',
    started_at          DATETIME(3) NULL,
    finished_at         DATETIME(3) NULL,
    duration_ms         BIGINT      NULL,
    created_at          DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_wf_exec_wf_created (workflow_id, created_at),
    KEY idx_wf_exec_owner_status (owner_id, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Workflow execution instances';

CREATE TABLE IF NOT EXISTS wf_node_execution (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    execution_id  BIGINT       NOT NULL COMMENT 'Reference to wf_execution.id',
    node_id       VARCHAR(64)  NOT NULL COMMENT 'Node identifier in graph JSON',
    node_name     VARCHAR(128) NOT NULL COMMENT 'Display name snapshot',
    node_type     VARCHAR(64)  NOT NULL COMMENT 'Node executor type',
    status        VARCHAR(32)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / RUNNING / RETRYING / SUCCESS / FAILED / SKIPPED',
    attempt_count INT          NOT NULL DEFAULT 0 COMMENT 'Executed attempts count',
    reused        TINYINT      NOT NULL DEFAULT 0 COMMENT '1=reused from parent execution on resume',
    input_json    JSON         NULL     COMMENT 'Resolved node input snapshot',
    output_json   JSON         NULL     COMMENT 'Node output snapshot',
    error_message TEXT         NULL     COMMENT 'Failure reason if failed',
    started_at    DATETIME(3)  NULL,
    finished_at   DATETIME(3)  NULL,
    duration_ms   BIGINT       NULL,
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_wf_node_exec (execution_id, node_id),
    KEY idx_wf_node_exec_status (execution_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Per-node execution snapshots';

CREATE TABLE IF NOT EXISTS wf_credential (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    owner_id        BIGINT       NOT NULL COMMENT 'Owner user id',
    name            VARCHAR(128) NOT NULL COMMENT 'Credential display name',
    cred_type       VARCHAR(64)  NOT NULL COMMENT 'LLM_API_KEY / WEBHOOK_SECRET / HTTP_BEARER / SMTP',
    encrypted_value TEXT         NOT NULL COMMENT 'AES-256-GCM encrypted JSON payload',
    masked_preview  VARCHAR(128) NULL     COMMENT 'Masked hint for UI display',
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_wf_cred_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Encrypted external credentials';

CREATE TABLE IF NOT EXISTS wf_template (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code        VARCHAR(64)  NOT NULL COMMENT 'Unique template code',
    name        VARCHAR(128) NOT NULL COMMENT 'Template name',
    category    VARCHAR(64)  NOT NULL COMMENT 'AI / OPS / AUTOMATION',
    description VARCHAR(512) NULL     COMMENT 'Template description',
    graph_json  JSON         NOT NULL COMMENT 'Template graph JSON',
    sort_order  INT          NOT NULL DEFAULT 0,
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_wf_template_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='Built-in demo workflow templates';
