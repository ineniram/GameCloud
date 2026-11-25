ALTER TABLE servers ADD COLUMN hosting_generation integer NOT NULL DEFAULT 0 CHECK (hosting_generation >= 0);
ALTER TABLE servers DROP CONSTRAINT servers_pending_operation_check;
ALTER TABLE servers ADD CHECK (pending_operation IN ('START','STOP','RESTART','DELETE','HIBERNATE'));

CREATE TABLE server_activity (
    server_id uuid PRIMARY KEY REFERENCES servers(id),
    idle_enabled boolean NOT NULL DEFAULT false,
    idle_minutes integer NOT NULL DEFAULT 15 CHECK (idle_minutes BETWEEN 1 AND 120),
    idle_action varchar(10) NOT NULL DEFAULT 'STOP' CHECK (idle_action IN ('STOP','TERMINATE')),
    suspended_until timestamptz,
    observed_at timestamptz,
    last_active_at timestamptz,
    zero_since timestamptz,
    ready_since timestamptz,
    online integer,
    capacity integer,
    failures integer NOT NULL DEFAULT 0,
    gate_pending boolean NOT NULL DEFAULT false,
    shutdown_committed boolean NOT NULL DEFAULT false
);

CREATE TABLE compute_sessions (
    id uuid PRIMARY KEY,
    server_id uuid NOT NULL REFERENCES servers(id),
    owner_id uuid NOT NULL REFERENCES accounts(id),
    hosting varchar(8) NOT NULL,
    instance_type varchar(24),
    memory_mib integer NOT NULL,
    generation integer NOT NULL,
    provisioned_at timestamptz NOT NULL,
    compute_at timestamptz,
    last_compute_at timestamptz,
    ended_at timestamptz,
    active_ms bigint NOT NULL DEFAULT 0,
    idle_ms bigint NOT NULL DEFAULT 0,
    reason varchar(24)
);
CREATE UNIQUE INDEX compute_session_open ON compute_sessions(server_id) WHERE ended_at IS NULL;
CREATE INDEX compute_sessions_owner ON compute_sessions(owner_id, provisioned_at DESC);

CREATE TABLE operational_alerts (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES accounts(id),
    scope_id uuid NOT NULL,
    server_id uuid,
    kind varchar(40) NOT NULL,
    severity varchar(12) NOT NULL,
    description text NOT NULL,
    opened_at timestamptz NOT NULL,
    resolved_at timestamptz
);
CREATE UNIQUE INDEX operational_alert_open ON operational_alerts(scope_id, kind) WHERE resolved_at IS NULL;
CREATE INDEX operational_alert_owner ON operational_alerts(owner_id, opened_at DESC);
