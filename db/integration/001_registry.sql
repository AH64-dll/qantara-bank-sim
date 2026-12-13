CREATE SCHEMA integration;
CREATE TABLE integration.run (
    id uuid PRIMARY KEY,
    entity text NOT NULL CHECK (entity <> ''),
    calendar text NOT NULL CHECK (calendar = 'Africa/Cairo'),
    policy text NOT NULL CHECK (policy <> ''),
    fixture_digest text NOT NULL CHECK (fixture_digest ~ '^[a-f0-9]{64}$'),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE integration.outbox (
    run uuid REFERENCES integration.run(id),
    id uuid NOT NULL,
    aggregate uuid NOT NULL,
    kind text NOT NULL CHECK (kind <> ''),
    aggregate_version bigint NOT NULL CHECK (aggregate_version > 0),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    occurred timestamptz NOT NULL,
    published timestamptz,
    PRIMARY KEY (run,id),
    UNIQUE (run,aggregate,aggregate_version,kind)
);
CREATE INDEX pending_delivery ON integration.outbox (run,occurred,id) WHERE published IS NULL;
CREATE TABLE integration.consumer_inbox (
    run uuid REFERENCES integration.run(id),
    consumer text NOT NULL CHECK (consumer <> ''),
    event uuid NOT NULL,
    processed timestamptz NOT NULL,
    PRIMARY KEY (run,consumer,event),
    FOREIGN KEY (run,event) REFERENCES integration.outbox(run,id)
);
CREATE TABLE integration.request_result (
    run uuid REFERENCES integration.run(id),
    principal uuid NOT NULL,
    operation text NOT NULL CHECK (operation <> ''),
    request_key text NOT NULL CHECK (request_key <> ''),
    input_hash text NOT NULL CHECK (input_hash ~ '^[a-f0-9]{64}$'),
    status int NOT NULL CHECK (status BETWEEN 100 AND 599),
    result jsonb NOT NULL CHECK (jsonb_typeof(result) = 'object'),
    completed timestamptz NOT NULL,
    PRIMARY KEY (run,principal,operation,request_key)
);
