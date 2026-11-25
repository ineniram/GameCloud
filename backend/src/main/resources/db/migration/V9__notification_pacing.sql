CREATE TABLE alert_delivery_pace (
    id integer PRIMARY KEY CHECK (id=1),
    next_at timestamptz NOT NULL
);
INSERT INTO alert_delivery_pace VALUES (1,clock_timestamp());
