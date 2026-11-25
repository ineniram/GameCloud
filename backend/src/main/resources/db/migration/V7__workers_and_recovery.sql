ALTER TABLE servers ADD COLUMN operation_id uuid;
UPDATE servers SET operation_id=gen_random_uuid() WHERE pending_operation IS NOT NULL;
ALTER TABLE servers DROP CONSTRAINT servers_pending_operation_check;
ALTER TABLE servers ADD CHECK (pending_operation IN ('START','STOP','RESTART','DELETE','HIBERNATE','RECOVER'));

CREATE TABLE worker_nodes (
    id uuid PRIMARY KEY,
    heartbeat_at timestamptz NOT NULL
);
CREATE TABLE worker_claims (
    server_id uuid PRIMARY KEY REFERENCES servers(id),
    worker_id uuid,
    token uuid,
    operation_id uuid,
    expires_at timestamptz,
    attempts integer NOT NULL DEFAULT 0,
    next_at timestamptz
);
CREATE TABLE operation_history (
    id uuid PRIMARY KEY,
    server_id uuid NOT NULL REFERENCES servers(id),
    owner_id uuid NOT NULL REFERENCES accounts(id),
    kind varchar(32) NOT NULL,
    status varchar(16) NOT NULL,
    worker_id uuid NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    retries integer NOT NULL DEFAULT 0,
    recoveries integer NOT NULL DEFAULT 0,
    failure_category varchar(40),
    retry_at timestamptz
);
CREATE INDEX operation_history_feed ON operation_history(owner_id,server_id,started_at DESC);

CREATE TABLE recovery_policy (
    server_id uuid PRIMARY KEY REFERENCES servers(id),
    enabled boolean NOT NULL DEFAULT false,
    max_attempts integer NOT NULL DEFAULT 2 CHECK(max_attempts BETWEEN 1 AND 3),
    attempts integer NOT NULL DEFAULT 0,
    candidate boolean NOT NULL DEFAULT false,
    consecutive_failures integer NOT NULL DEFAULT 0,
    next_at timestamptz,
    last_attempt_at timestamptz,
    last_backup_id uuid
);
CREATE TABLE alert_deliveries (
    alert_id uuid PRIMARY KEY REFERENCES operational_alerts(id),
    state varchar(12) NOT NULL DEFAULT 'PENDING',
    attempts integer NOT NULL DEFAULT 0,
    next_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    token uuid
);

CREATE TABLE spring_session (
    primary_id char(36) PRIMARY KEY,
    session_id char(36) NOT NULL UNIQUE,
    creation_time bigint NOT NULL,
    last_access_time bigint NOT NULL,
    max_inactive_interval integer NOT NULL,
    expiry_time bigint NOT NULL,
    principal_name varchar(100)
);
CREATE INDEX spring_session_expiry ON spring_session(expiry_time);
CREATE INDEX spring_session_principal ON spring_session(principal_name);
CREATE TABLE spring_session_attributes (
    session_primary_id char(36) NOT NULL REFERENCES spring_session(primary_id) ON DELETE CASCADE,
    attribute_name varchar(200) NOT NULL,
    attribute_bytes bytea NOT NULL,
    PRIMARY KEY(session_primary_id,attribute_name)
);
