ALTER TABLE hardware_devices
    ADD COLUMN home_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN estimated_position SMALLINT CHECK (estimated_position BETWEEN 1 AND 6),
    DROP CONSTRAINT hardware_devices_conveyor_state_check,
    ADD CONSTRAINT hardware_devices_conveyor_state_check CHECK (conveyor_state IN
        ('DISCONNECTED','INITIALIZING','AWAITING_HOME','READY','MOVING','CALIBRATING',
         'TIMED_DONE','ARRIVED','FAULT','E_STOP','NEEDS_INSPECTION'));
ALTER TABLE hardware_commands
    ADD COLUMN timed_mode BOOLEAN NOT NULL DEFAULT FALSE,
    DROP CONSTRAINT hardware_commands_status_check,
    ADD CONSTRAINT hardware_commands_status_check CHECK (status IN
        ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE','ARRIVED',
         'SUCCEEDED','FAILED','CANCELLED','EXPIRED','NEEDS_INSPECTION'));
ALTER TABLE hardware_deliveries
    DROP CONSTRAINT hardware_deliveries_status_check,
    ADD CONSTRAINT hardware_deliveries_status_check CHECK (status IN
        ('QUEUED','DISPATCHED','MOVING','TIMED_DONE','ARRIVED','PICKED_UP','FAILED','CANCELLED','NEEDS_INSPECTION'));

-- Waiting for a human keeps both reservations but has no motor lease deadline.
DROP INDEX hardware_one_unresolved_motion;
DROP INDEX hardware_one_order_motion;
CREATE UNIQUE INDEX hardware_one_unresolved_motion ON hardware_commands(device_id)
 WHERE action='MOVE_TO_TABLE' AND (status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE') OR (status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL));
CREATE UNIQUE INDEX hardware_one_order_motion ON hardware_commands(order_id)
 WHERE action='MOVE_TO_TABLE' AND (status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE') OR (status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL));
