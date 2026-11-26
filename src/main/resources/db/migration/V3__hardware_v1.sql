CREATE TABLE hardware_devices (
 id UUID PRIMARY KEY, name VARCHAR(100) NOT NULL CHECK(length(trim(name))>0),
 revoked_at TIMESTAMPTZ, credential_version BIGINT NOT NULL DEFAULT 1 CHECK(credential_version>0),
 last_seen_at TIMESTAMPTZ, serial_epoch UUID, connection_generation BIGINT NOT NULL DEFAULT 0,
 conveyor_state VARCHAR(24) NOT NULL DEFAULT 'DISCONNECTED' CHECK(conveyor_state IN ('DISCONNECTED','INITIALIZING','READY','MOVING','ARRIVED','FAULT','E_STOP','NEEDS_INSPECTION')),
 serial_connected BOOLEAN NOT NULL DEFAULT FALSE, arduino_detected BOOLEAN NOT NULL DEFAULT FALSE,
 firmware_version VARCHAR(32), protocol_version INTEGER, reported_safe BOOLEAN NOT NULL DEFAULT FALSE,
 current_position SMALLINT CHECK(current_position BETWEEN 1 AND 6), active_command_id UUID,
 button_controller_online BOOLEAN NOT NULL DEFAULT FALSE, paused BOOLEAN NOT NULL DEFAULT TRUE,
 fault_code VARCHAR(64), capabilities JSONB NOT NULL DEFAULT '[]', supported_actions JSONB NOT NULL DEFAULT '["MOVE_TO"]',
 motion_blocked BOOLEAN NOT NULL DEFAULT FALSE, last_state JSONB NOT NULL DEFAULT '{}',
 button_accepted BIGINT NOT NULL DEFAULT 0, button_dropped BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMPTZ NOT NULL DEFAULT now(), updated_at TIMESTAMPTZ NOT NULL DEFAULT now(), version BIGINT NOT NULL DEFAULT 0,
 CHECK(jsonb_typeof(capabilities)='array'), CHECK(jsonb_typeof(supported_actions)='array')
);
CREATE TABLE hardware_device_credentials (
 device_id UUID PRIMARY KEY REFERENCES hardware_devices(id), verifier CHAR(64) NOT NULL,
 version BIGINT NOT NULL, revoked_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE hardware_pairings (
 id UUID PRIMARY KEY, verifier CHAR(64) NOT NULL UNIQUE, name VARCHAR(100) NOT NULL,
 device_id UUID REFERENCES hardware_devices(id), created_by BIGINT NOT NULL REFERENCES staff_users(id),
 expires_at TIMESTAMPTZ NOT NULL, used_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 CHECK(expires_at>created_at)
);
CREATE INDEX hardware_pairings_expiry ON hardware_pairings(expires_at) WHERE used_at IS NULL;
CREATE TABLE hardware_station_mappings (
 device_id UUID NOT NULL REFERENCES hardware_devices(id), table_id BIGINT NOT NULL REFERENCES restaurant_tables(id),
 station SMALLINT NOT NULL CHECK(station BETWEEN 1 AND 6), PRIMARY KEY(device_id,table_id), UNIQUE(device_id,station)
);
CREATE TABLE hardware_control_sessions (
 id UUID PRIMARY KEY, device_id UUID NOT NULL REFERENCES hardware_devices(id), staff_user_id BIGINT NOT NULL REFERENCES staff_users(id),
 browser_client_instance_id UUID NOT NULL, websocket_session_id VARCHAR(128) NOT NULL,
 created_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL, last_renewed_at TIMESTAMPTZ NOT NULL, ended_at TIMESTAMPTZ,
 CHECK(expires_at>created_at)
);
CREATE UNIQUE INDEX hardware_control_one_binding ON hardware_control_sessions(device_id) WHERE ended_at IS NULL;
CREATE INDEX hardware_control_ws ON hardware_control_sessions(websocket_session_id) WHERE ended_at IS NULL;
CREATE TABLE hardware_commands (
 id UUID PRIMARY KEY, device_id UUID NOT NULL REFERENCES hardware_devices(id), order_id BIGINT REFERENCES orders(id),
 action VARCHAR(24) NOT NULL CHECK(action IN ('MOVE_TO_TABLE','REQUEST_STOP','REQUEST_STATUS')),
 target_station SMALLINT CHECK(target_station BETWEEN 1 AND 6),
 status VARCHAR(24) NOT NULL CHECK(status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','ARRIVED','SUCCEEDED','FAILED','CANCELLED','EXPIRED','NEEDS_INSPECTION')),
 idempotency_key UUID NOT NULL UNIQUE, fingerprint CHAR(64) NOT NULL, created_by BIGINT NOT NULL REFERENCES staff_users(id),
 created_at TIMESTAMPTZ NOT NULL, issued_at TIMESTAMPTZ, expires_at TIMESTAMPTZ NOT NULL,
 lease_verifier CHAR(64), leased_serial_epoch UUID, fencing_version BIGINT NOT NULL DEFAULT 0, attempt INTEGER NOT NULL DEFAULT 0 CHECK(attempt>=0),
 serial_ack_at TIMESTAMPTZ, started_at TIMESTAMPTZ, finished_at TIMESTAMPTZ, inspection_resolved_at TIMESTAMPTZ,
 error_code VARCHAR(64), error_message VARCHAR(200), version BIGINT NOT NULL DEFAULT 0,
 CHECK((action='MOVE_TO_TABLE')=(target_station IS NOT NULL)),
 CHECK(action<>'MOVE_TO_TABLE' OR order_id IS NOT NULL), CHECK(expires_at>created_at),
 CHECK((status IN ('QUEUED','CANCELLED','EXPIRED')) OR issued_at IS NOT NULL)
);
CREATE UNIQUE INDEX hardware_one_unresolved_motion ON hardware_commands(device_id)
 WHERE action='MOVE_TO_TABLE' AND (status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING') OR (status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL));
CREATE UNIQUE INDEX hardware_one_order_motion ON hardware_commands(order_id)
 WHERE action='MOVE_TO_TABLE' AND (status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING') OR (status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL));
CREATE INDEX hardware_command_queue ON hardware_commands(device_id,created_at,id) WHERE status='QUEUED';
CREATE UNIQUE INDEX hardware_one_pending_control ON hardware_commands(device_id,action)
 WHERE action IN ('REQUEST_STOP','REQUEST_STATUS') AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING');
CREATE INDEX hardware_command_deadlines ON hardware_commands(expires_at) WHERE status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING');
CREATE TABLE hardware_command_events (
 event_id UUID PRIMARY KEY, command_id UUID NOT NULL REFERENCES hardware_commands(id), device_id UUID NOT NULL REFERENCES hardware_devices(id),
 kind VARCHAR(32) NOT NULL, fingerprint CHAR(64) NOT NULL, occurred_at TIMESTAMPTZ NOT NULL, received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 applied BOOLEAN NOT NULL, UNIQUE(command_id,event_id)
);
CREATE INDEX hardware_events_command ON hardware_command_events(command_id,received_at);
CREATE TABLE hardware_deliveries (
 id UUID PRIMARY KEY, order_id BIGINT NOT NULL REFERENCES orders(id), device_id UUID NOT NULL REFERENCES hardware_devices(id),
 command_id UUID NOT NULL UNIQUE REFERENCES hardware_commands(id), attempt INTEGER NOT NULL CHECK(attempt>0),
 status VARCHAR(24) NOT NULL CHECK(status IN ('QUEUED','DISPATCHED','MOVING','ARRIVED','PICKED_UP','FAILED','CANCELLED','NEEDS_INSPECTION')),
 created_at TIMESTAMPTZ NOT NULL, updated_at TIMESTAMPTZ NOT NULL, arrived_at TIMESTAMPTZ, picked_up_at TIMESTAMPTZ,
 inspection_resolved_at TIMESTAMPTZ, UNIQUE(order_id,attempt)
);
CREATE INDEX hardware_deliveries_order ON hardware_deliveries(order_id,attempt DESC);
CREATE TABLE hardware_input_cursors (
 device_id UUID PRIMARY KEY REFERENCES hardware_devices(id), serial_epoch UUID NOT NULL,
 last_seq BIGINT NOT NULL DEFAULT -1 CHECK(last_seq BETWEEN -1 AND 4294967295), pressed_buttons JSONB NOT NULL DEFAULT '[]'
);
CREATE TABLE hardware_device_telemetry (
 id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, device_id UUID NOT NULL REFERENCES hardware_devices(id),
 received_at TIMESTAMPTZ NOT NULL DEFAULT now(), state JSONB NOT NULL
);
CREATE INDEX hardware_telemetry_retention ON hardware_device_telemetry(device_id,received_at DESC);
CREATE TABLE hardware_audit_log (
 id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 actor_type VARCHAR(12) NOT NULL, actor_id VARCHAR(128) NOT NULL, action VARCHAR(64) NOT NULL,
 device_id UUID REFERENCES hardware_devices(id), command_id UUID REFERENCES hardware_commands(id), detail VARCHAR(200) NOT NULL
);
CREATE INDEX hardware_audit_time ON hardware_audit_log(occurred_at);
