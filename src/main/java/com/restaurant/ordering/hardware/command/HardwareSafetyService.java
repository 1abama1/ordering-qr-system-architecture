package com.restaurant.ordering.hardware.command;

import com.restaurant.ordering.hardware.device.HardwareRepository;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class HardwareSafetyService {
    private final HardwareRepository repository;
    private final HardwareRealtime realtime;
    private final MeterRegistry metrics;
    private final Clock clock;

    /**
     * All writers lock device first, then command rows: never hold a lock during long-poll wait.
     */
    @Transactional
    public void inspect(UUID device, String code) {
        repository.device(device, true);
        var now = clock.instant();
        repository
                .sql()
                .update(
                        "UPDATE hardware_devices SET motion_blocked=true,home_confirmed=false,estimated_position=NULL,updated_at=?,version=version+1 WHERE id=?",
                        now,
                        device);
        var commands =
                repository
                        .sql()
                        .query(
                                "SELECT * FROM hardware_commands WHERE device_id=? AND status IN ('LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE') ORDER BY id FOR UPDATE",
                                repository.commandMapper(),
                                device);
        for (var command : commands) {
            repository
                    .sql()
                    .update(
                            "UPDATE hardware_commands SET status='NEEDS_INSPECTION',finished_at=?,error_code=?,error_message='Execution outcome requires physical inspection',version=version+1 WHERE id=?",
                            now,
                            code,
                            command.commandId());
            repository
                    .sql()
                    .update(
                            "UPDATE hardware_deliveries SET status='NEEDS_INSPECTION',updated_at=? WHERE command_id=?",
                            now,
                            command.commandId());
            repository.audit(
                    "SYSTEM", "hardware", "NEEDS_INSPECTION", device, command.commandId(), code);
            metrics.counter("hardware_command_needs_inspection").increment();
            realtime.command(repository.command(command.commandId(), false));
        }
        repository
                .sql()
                .update(
                        "UPDATE hardware_commands SET status='CANCELLED',finished_at=?,error_code=?,error_message='Cancelled before lease because hardware is unavailable',version=version+1 WHERE device_id=? AND action='MOVE_TO_TABLE' AND status='QUEUED'",
                        now,
                        code,
                        device);
        repository
                .sql()
                .update(
                        "UPDATE hardware_deliveries SET status='CANCELLED',updated_at=? WHERE device_id=? AND status='QUEUED' AND command_id IN (SELECT id FROM hardware_commands WHERE status='CANCELLED')",
                        now,
                        device);
    }
}
