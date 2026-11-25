CREATE TABLE world_backups (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES accounts(id),
    server_id uuid NOT NULL REFERENCES servers(id),
    minecraft_version varchar(24) NOT NULL,
    hosting varchar(8) NOT NULL CHECK (hosting IN ('LOCAL','AWS')),
    object_key text NOT NULL UNIQUE,
    kind varchar(12) NOT NULL CHECK (kind IN ('MANUAL','SCHEDULED','SHUTDOWN')),
    state varchar(12) NOT NULL CHECK (state IN ('QUEUED','CREATING','READY','FAILED','DELETING','DELETED')),
    trigger_revision bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    size_bytes bigint NOT NULL DEFAULT 0 CHECK (size_bytes >= 0),
    raw_bytes bigint NOT NULL DEFAULT 0 CHECK (raw_bytes >= 0),
    checksum char(64),
    failure text
);
CREATE INDEX world_backup_owner ON world_backups(owner_id, created_at DESC);
CREATE UNIQUE INDEX world_backup_in_flight ON world_backups(server_id) WHERE state IN ('QUEUED','CREATING');
CREATE UNIQUE INDEX world_backup_shutdown ON world_backups(server_id,trigger_revision) WHERE kind = 'SHUTDOWN';

CREATE TABLE world_settings (
    server_id uuid PRIMARY KEY REFERENCES servers(id),
    interval_minutes integer CHECK (interval_minutes BETWEEN 5 AND 1440),
    next_backup_at timestamptz,
    prepared_at timestamptz
);
CREATE TABLE world_restores (
    id uuid PRIMARY KEY,
    server_id uuid NOT NULL UNIQUE REFERENCES servers(id),
    backup_id uuid NOT NULL REFERENCES world_backups(id),
    replace_world boolean NOT NULL,
    state varchar(12) NOT NULL CHECK (state IN ('QUEUED','APPLYING','READY','FAILED')),
    failure text,
    updated_at timestamptz NOT NULL DEFAULT now()
);
