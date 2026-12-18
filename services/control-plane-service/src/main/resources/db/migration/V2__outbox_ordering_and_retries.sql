ALTER TABLE outbox_events
    ADD COLUMN seq BIGSERIAL NOT NULL,
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0,
    ADD COLUMN last_error TEXT;

DROP INDEX IF EXISTS idx_outbox_pending;

CREATE INDEX idx_outbox_pending_seq
    ON outbox_events (seq)
    WHERE status = 'PENDING';
