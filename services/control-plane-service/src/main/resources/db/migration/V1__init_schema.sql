CREATE TABLE targets (
    id VARCHAR(128) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    status VARCHAR(32) NOT NULL,
    policy JSONB NOT NULL,
    output_schema JSONB NOT NULL,
    lock_version INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_targets_policy_gin ON targets USING GIN (policy);

CREATE TABLE endpoint_graphs (
    id UUID PRIMARY KEY,
    target_id VARCHAR(128) NOT NULL REFERENCES targets(id),
    version INT NOT NULL,
    is_active BOOLEAN NOT NULL,
    graph_definition JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_graph_target_version UNIQUE (target_id, version)
);

CREATE UNIQUE INDEX uq_active_graph_per_target
    ON endpoint_graphs (target_id)
    WHERE is_active = TRUE;

CREATE TABLE strategies (
    id UUID PRIMARY KEY,
    target_id VARCHAR(128) NOT NULL REFERENCES targets(id),
    node_id VARCHAR(128) NOT NULL,
    version INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    language VARCHAR(16) NOT NULL DEFAULT 'JS',
    script_body TEXT NOT NULL,
    created_by VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_strategy_target_node_version UNIQUE (target_id, node_id, version)
);

CREATE UNIQUE INDEX uq_active_strategy_per_node
    ON strategies (target_id, node_id)
    WHERE status = 'ACTIVE';

CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(255) NOT NULL,
    topic VARCHAR(128) NOT NULL,
    event_key VARCHAR(255) NOT NULL,
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ
);

CREATE INDEX idx_outbox_pending
    ON outbox_events (status, created_at)
    WHERE status = 'PENDING';
