-- Append-only event store. One row per event; (stream_id, version) enforces optimistic concurrency.
CREATE TABLE IF NOT EXISTS events (
    stream_id    TEXT        NOT NULL,
    version      BIGINT      NOT NULL CHECK (version > 0),
    event_type   TEXT        NOT NULL,
    payload      JSONB       NOT NULL,
    recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    global_seq   BIGSERIAL   NOT NULL UNIQUE,
    PRIMARY KEY (stream_id, version)
);

-- Supports rebuilding projections in global order and audit queries by type.
CREATE INDEX IF NOT EXISTS events_type_idx ON events (event_type, recorded_at);

-- Events are facts: forbid updates and deletes at the database level.
CREATE OR REPLACE FUNCTION events_are_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'events table is append-only';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS events_no_update ON events;
CREATE TRIGGER events_no_update BEFORE UPDATE OR DELETE ON events
    FOR EACH ROW EXECUTE FUNCTION events_are_immutable();
