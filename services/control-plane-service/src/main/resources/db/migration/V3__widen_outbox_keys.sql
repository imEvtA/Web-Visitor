ALTER TABLE outbox_events
    ALTER COLUMN aggregate_id TYPE VARCHAR(260),
    ALTER COLUMN event_key TYPE VARCHAR(260);
