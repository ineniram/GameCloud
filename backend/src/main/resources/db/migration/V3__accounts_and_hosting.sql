CREATE TABLE accounts (
    id uuid PRIMARY KEY,
    username varchar(32) NOT NULL UNIQUE,
    password_hash varchar(100) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE servers ADD COLUMN owner_id uuid REFERENCES accounts(id),
                    ADD COLUMN hosting varchar(8) NOT NULL DEFAULT 'LOCAL' CHECK (hosting IN ('LOCAL','AWS')),
                    ADD COLUMN region varchar(20),
                    ADD COLUMN instance_type varchar(20),
                    ADD COLUMN players text NOT NULL DEFAULT '',
                    ADD COLUMN expires_at timestamptz,
                    ADD CONSTRAINT server_hosting_config CHECK (
                        (hosting = 'LOCAL' AND region IS NULL AND instance_type IS NULL AND expires_at IS NULL)
                        OR (hosting = 'AWS' AND region IS NOT NULL AND instance_type IS NOT NULL AND players <> '')
                    );
CREATE INDEX servers_owner ON servers(owner_id);
