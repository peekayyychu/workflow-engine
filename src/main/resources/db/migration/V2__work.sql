CREATE TABLE activity_task (
    workflow_id varchar(255) NOT NULL REFERENCES workflow_instance(workflow_id),
    step_id varchar(255) NOT NULL,
    attempt integer NOT NULL CHECK (attempt > 0),
    activity_type varchar(255) NOT NULL,
    input_json text NOT NULL,
    idempotency_key varchar(36) NOT NULL,
    available_at timestamptz NOT NULL,
    lease_token varchar(36),
    lease_until timestamptz,
    success boolean,
    retryable boolean,
    payload text,
    finished_at timestamptz,
    PRIMARY KEY (workflow_id, step_id, attempt),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    CHECK ((success IS NULL) = (payload IS NULL) AND (success IS NULL) = (retryable IS NULL))
);

CREATE INDEX activity_available ON activity_task (available_at) WHERE finished_at IS NULL;

CREATE TABLE workflow_timer (
    workflow_id varchar(255) NOT NULL REFERENCES workflow_instance(workflow_id),
    step_id varchar(255) NOT NULL,
    deadline timestamptz NOT NULL,
    fired_at timestamptz,
    PRIMARY KEY (workflow_id, step_id)
);

CREATE INDEX timer_due ON workflow_timer (deadline) WHERE fired_at IS NULL;
