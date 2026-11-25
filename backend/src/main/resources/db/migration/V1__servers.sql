CREATE TABLE server_inventory_lock (
    id integer PRIMARY KEY CHECK (id = 1)
);
INSERT INTO server_inventory_lock VALUES (1);

CREATE TABLE servers (
    id uuid PRIMARY KEY,
    name varchar(48) NOT NULL,
    game varchar(24) NOT NULL CHECK (game = 'MINECRAFT_JAVA'),
    version varchar(24) NOT NULL,
    memory_mib integer NOT NULL CHECK (memory_mib IN (1024, 2048, 3072, 4096)),
    max_players integer NOT NULL CHECK (max_players BETWEEN 1 AND 20),
    eula_accepted boolean NOT NULL CHECK (eula_accepted),
    state varchar(16) NOT NULL CHECK (state IN (
        'CREATED', 'PROVISIONING', 'STARTING', 'RUNNING', 'STOPPING',
        'STOPPED', 'FAILED', 'DELETING', 'DELETED'
    )),
    pending_operation varchar(12) CHECK (pending_operation IN ('START', 'STOP', 'RESTART', 'DELETE')),
    infrastructure_id text,
    port integer CHECK (port BETWEEN 1 AND 65535),
    failure text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    revision bigint NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX servers_live_port ON servers(port) WHERE port IS NOT NULL;
