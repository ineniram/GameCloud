CREATE TABLE server_activity_events (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES accounts(id),
    server_id uuid NOT NULL REFERENCES servers(id),
    occurred_at timestamptz NOT NULL,
    kind varchar(32) NOT NULL,
    description text NOT NULL
);
CREATE INDEX server_activity_events_feed ON server_activity_events(owner_id, server_id, occurred_at DESC);
