package com.restaurant.ordering.hardware.command;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.contract.HardwareTypes.*;
import com.restaurant.ordering.hardware.device.*;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.hardware.security.*;
import com.restaurant.ordering.order.entity.OrderStatus;
import com.restaurant.ordering.order.repository.OrderRepository;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class CommandService {
    private final HardwareRepository repository;
    private final OrderRepository orders;
    private final HardwareProperties properties;
    private final HardwareSafetyService safety;
    private final HardwareRealtime realtime;
    private final HardwareRateLimiter limits;
    private final MeterRegistry metrics;
    private final Clock clock;
    private static final String UNRESOLVED =
            "(status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE') OR (status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL))";

    @Transactional
    public CommandView create(CreateCommand request, String username) {
        DeviceService.uuid(request.idempotencyKey());
        limits.check("command-staff:" + username, properties.getCommandPerMinute());
        long staff = repository.staff(username);
        String fingerprint = HardwareSecrets.hash(repository.json(request));
        repository
                .sql()
                .queryForList(
                        "SELECT pg_advisory_xact_lock(hashtextextended(?,0))",
                        "hardware-command:" + request.idempotencyKey());
        var replay =
                repository
                        .sql()
                        .queryForList(
                                "SELECT id,fingerprint,created_by FROM hardware_commands WHERE idempotency_key=?",
                                request.idempotencyKey());
        if (!replay.isEmpty()) {
            var previous = replay.getFirst();
            if (!fingerprint.equals(previous.get("fingerprint"))
                    || ((Number) previous.get("created_by")).longValue() != staff)
                throw ApiException.conflict(
                        "HARDWARE_COMMAND_CONFLICT",
                        "Idempotency key was used for different contents or staff identity");
            return repository.command((UUID) previous.get("id"), false);
        }
        Long orderId = null;
        Integer station = null;
        HardwareDevice device;
        if (request.action() == Action.MOVE_TO_TABLE) {
            if (request.orderId() == null)
                throw ApiException.badRequest(
                        "INVALID_REQUEST", "orderId is required for delivery");
            var order =
                    orders.lockById(request.orderId())
                            .orElseThrow(
                                    () ->
                                            ApiException.notFound(
                                                    "ORDER_NOT_FOUND", "Order does not exist"));
            if (order.getStatus() != OrderStatus.COMPLETED)
                throw ApiException.conflict(
                        "DELIVERY_NOT_ALLOWED", "Only COMPLETED kitchen orders can be sent");
            orderId = order.getId();
            var table =
                    repository
                            .sql()
                            .queryForList(
                                    "SELECT id,number,is_active FROM restaurant_tables WHERE id=? FOR SHARE",
                                    order.getTable().getId());
            if (table.isEmpty())
                throw ApiException.notFound("TABLE_NOT_FOUND", "Order table does not exist");
            if (!Boolean.TRUE.equals(table.getFirst().get("is_active")))
                throw ApiException.conflict("DELIVERY_NOT_ALLOWED", "Order table is inactive");
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_commands WHERE order_id=? AND action='MOVE_TO_TABLE' AND "
                                            + UNRESOLVED,
                                    Long.class,
                                    orderId)
                    > 0)
                throw ApiException.conflict(
                        "HARDWARE_COMMAND_CONFLICT", "Order already has an unresolved delivery");
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_deliveries WHERE order_id=? AND status IN ('ARRIVED','PICKED_UP')",
                                    Long.class,
                                    orderId)
                    > 0)
                throw ApiException.conflict(
                        "DELIVERY_NOT_ALLOWED",
                        "Order already arrived; repeat delivery needs a separate reviewed process");
            long tableId = ((Number) table.getFirst().get("id")).longValue();
            if (request.deviceId() != null) device = repository.device(request.deviceId(), true);
            else {
                var candidates =
                        repository
                                .sql()
                                .query(
                                        """
                    SELECT d.id FROM hardware_devices d JOIN hardware_station_mappings m ON m.device_id=d.id
                    WHERE m.table_id=? AND d.revoked_at IS NULL AND d.last_seen_at>? AND d.serial_connected AND d.arduino_detected
                    AND d.reported_safe AND d.fault_code IS NULL AND
                    (CASE WHEN d.capabilities @> '["TIMED_CONVEYOR"]'::jsonb
                        THEN d.home_confirmed AND d.conveyor_state='READY' AND d.current_position IS NULL AND d.estimated_position IS NULL
                        ELSE d.current_position IS NOT NULL END) AND d.active_command_id IS NULL AND NOT d.paused
                    AND NOT d.motion_blocked AND d.conveyor_state IN ('READY','ARRIVED') AND d.protocol_version=1
                    AND d.firmware_version ~ '^1[.]0[.][0-9]+$' AND d.capabilities @> '["CONVEYOR"]'::jsonb
                    AND NOT EXISTS(SELECT 1 FROM hardware_commands c WHERE c.device_id=d.id AND c.action='MOVE_TO_TABLE'
                        AND (c.status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE') OR(c.status='NEEDS_INSPECTION' AND c.inspection_resolved_at IS NULL)))
                    ORDER BY d.id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                    """,
                                        (r, n) -> r.getObject(1, UUID.class),
                                        tableId,
                                        clock.instant()
                                                .minusSeconds(properties.getOfflineSeconds()));
                if (candidates.isEmpty()) throw unavailableFor(tableId);
                device = repository.device(candidates.getFirst(), true);
            }
            requireReady(device);
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_commands WHERE device_id=? AND action='REQUEST_STOP' AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING')",
                                    Long.class,
                                    device.id())
                    > 0) throw ApiException.conflict("CONVEYOR_BUSY", "A stop request is pending");
            var mapping =
                    repository
                            .sql()
                            .query(
                                    "SELECT m.station FROM hardware_station_mappings m JOIN restaurant_tables t ON t.id=m.table_id WHERE m.device_id=? AND m.table_id=? AND t.is_active",
                                    (r, n) -> r.getInt(1),
                                    device.id(),
                                    tableId);
            if (mapping.isEmpty())
                throw ApiException.conflict(
                        "DELIVERY_NOT_ALLOWED",
                        "Device has no station mapping for the authoritative order table");
            if (repository.mappings(device.id()).size() != 6)
                throw ApiException.conflict(
                        "DEVICE_NOT_READY", "Configure all six physical stations before delivery");
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_commands WHERE device_id=? AND action='MOVE_TO_TABLE' AND "
                                            + UNRESOLVED,
                                    Long.class,
                                    device.id())
                    > 0)
                throw ApiException.conflict("CONVEYOR_BUSY", "Device has an unresolved motion");
            station = mapping.getFirst();
        } else {
            if (request.orderId() != null || request.deviceId() == null)
                throw ApiException.badRequest(
                        "INVALID_REQUEST", "Control requests require deviceId and no orderId");
            device = repository.device(request.deviceId(), true);
            requireOnline(device);
        }
        if (!device.actions().contains(request.action().wire()))
            throw ApiException.conflict(
                    "DEVICE_NOT_READY", "Gateway does not advertise this typed wire action");
        if (repository
                        .sql()
                        .queryForObject(
                                "SELECT count(*) FROM hardware_commands WHERE device_id=? AND action=? AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING')",
                                Long.class,
                                device.id(),
                                request.action().name())
                > 0)
            throw ApiException.conflict(
                    "HARDWARE_COMMAND_CONFLICT", "An equivalent command is already pending");
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_commands(id,device_id,order_id,action,target_station,status,idempotency_key,fingerprint,created_by,created_at,expires_at,timed_mode) VALUES(?,?,?,?,?,'QUEUED',?,?,?,?,?,?)",
                        id,
                        device.id(),
                        orderId,
                        request.action().name(),
                        station,
                        request.idempotencyKey(),
                        fingerprint,
                        staff,
                        now,
                        now.plusSeconds(60),
                        device.timed());
        if (orderId != null) {
            int attempt =
                    repository
                            .sql()
                            .queryForObject(
                                    "SELECT coalesce(max(attempt),0)+1 FROM hardware_deliveries WHERE order_id=?",
                                    Integer.class,
                                    orderId);
            repository
                    .sql()
                    .update(
                            "INSERT INTO hardware_deliveries(id,order_id,device_id,command_id,attempt,status,created_at,updated_at) VALUES(?,?,?,?,?,'QUEUED',?,?)",
                            UUID.randomUUID(),
                            orderId,
                            device.id(),
                            id,
                            attempt,
                            now,
                            now);
        }
        repository.audit(
                "STAFF", username, "COMMAND_CREATED", device.id(), id, request.action().name());
        metrics.counter("hardware_command_created", "action", request.action().name()).increment();
        var command = repository.command(id, false);
        realtime.command(command);
        return command;
    }

    private ApiException unavailableFor(long table) {
        var devices = repository.devicesMappedTo(table);
        if (devices.isEmpty())
            return ApiException.conflict(
                    "DELIVERY_NOT_ALLOWED", "No device mapping exists for this table");
        if (devices.stream()
                .noneMatch(d -> d.online(clock.instant(), properties.getOfflineSeconds())))
            return ApiException.conflict("DEVICE_OFFLINE", "No mapped device is online");
        if (devices.stream().anyMatch(HardwareDevice::blocked))
            return ApiException.conflict(
                    "COMMAND_REQUIRES_INSPECTION", "A mapped device requires inspection");
        if (devices.stream().anyMatch(d -> d.state() == ConveyorState.MOVING))
            return ApiException.conflict("CONVEYOR_BUSY", "Mapped conveyor is moving");
        return ApiException.conflict(
                "DEVICE_NOT_READY",
                "No available mapped device meets serial, firmware and readiness requirements");
    }

    private boolean timed(UUID command) {
        return Boolean.TRUE.equals(repository.sql().queryForObject(
                "SELECT timed_mode FROM hardware_commands WHERE id=?", Boolean.class, command));
    }

    private void requireOnline(HardwareDevice d) {
        if (d.revokedAt() != null)
            throw ApiException.conflict("DEVICE_REVOKED", "Device is revoked");
        if (!d.online(clock.instant(), properties.getOfflineSeconds()))
            throw ApiException.conflict("DEVICE_OFFLINE", "Device heartbeat is stale");
    }

    private void requireReady(HardwareDevice d) {
        requireOnline(d);
        if (d.blocked())
            throw ApiException.conflict(
                    "COMMAND_REQUIRES_INSPECTION", "Explicit safe inspection is required");
        if (d.state() == ConveyorState.FAULT || d.state() == ConveyorState.E_STOP)
            throw ApiException.conflict("CONVEYOR_FAULT", "Conveyor fault blocks motion");
        if (d.state() == ConveyorState.MOVING || d.activeCommand() != null)
            throw ApiException.conflict("CONVEYOR_BUSY", "Conveyor already has an active command");
        if (d.protocol() != null && !d.compatible())
            throw ApiException.conflict(
                    "INVALID_DEVICE_PROTOCOL", "Firmware/protocol is not compatible");
        if (!d.ready(clock.instant(), properties.getOfflineSeconds()))
            throw ApiException.conflict(
                    "DEVICE_NOT_READY",
                    "Serial, verified start, firmware, safe state and unpaused intake are required");
    }

    @Transactional(readOnly = true)
    public CommandView get(UUID id) {
        return repository.command(id, false);
    }

    @Transactional(readOnly = true)
    public List<CommandView> list(UUID device, int limit) {
        repository.device(device, false);
        return repository.commands(device, limit);
    }

    @Transactional
    public Optional<LeasedCommand> lease(DeviceAuthentication authentication) {
        if (!authentication.expiresAt().isAfter(clock.instant()))
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Device token expired while polling");
        UUID id = authentication.deviceId();
        var device = repository.device(id, true);
        requireOnline(device);
        if (device.credentialVersion() != authentication.credentialVersion())
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED,
                    "DEVICE_REVOKED",
                    "Credentials rotated while long polling");
        var pending =
                repository
                        .sql()
                        .query(
                                "SELECT * FROM hardware_commands WHERE device_id=? AND status='QUEUED' AND expires_at>? ORDER BY CASE action WHEN 'REQUEST_STOP' THEN 0 WHEN 'REQUEST_STATUS' THEN 1 ELSE 2 END,created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",
                                repository.commandMapper(),
                                id,
                                clock.instant().plusSeconds(2));
        if (pending.isEmpty()) return Optional.empty();
        var command = pending.getFirst();
        if (command.action() == Action.MOVE_TO_TABLE) {
            if (timed(command.commandId()) != device.timed()) {
                transition(command, CommandState.CANCELLED, "POSITION_MODE_CHANGED");
                return Optional.empty();
            }
            requireReady(device);
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_commands WHERE device_id=? AND action='REQUEST_STOP' AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING')",
                                    Long.class,
                                    id)
                    > 0) return Optional.empty();
            if (repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_commands WHERE device_id=? AND id<>? AND action='MOVE_TO_TABLE' AND "
                                            + UNRESOLVED,
                                    Long.class,
                                    id,
                                    command.commandId())
                    > 0) return Optional.empty();
        } else if (repository
                        .sql()
                        .queryForObject(
                                "SELECT count(*) FROM hardware_commands WHERE device_id=? AND action<>'MOVE_TO_TABLE' AND status IN ('LEASED','DISPATCHED','ACKNOWLEDGED','MOVING')",
                                Long.class,
                                id)
                > 0) return Optional.empty();
        if (!device.actions().contains(command.action().wire())) return Optional.empty();
        Instant now = clock.instant();
        String token = HardwareSecrets.random(32);
        repository
                .sql()
                .update(
                        "UPDATE hardware_commands SET status='LEASED',issued_at=?,lease_verifier=?,leased_serial_epoch=?,fencing_version=fencing_version+1,attempt=attempt+1,version=version+1 WHERE id=?",
                        now,
                        HardwareSecrets.hash(token),
                        device.epoch(),
                        command.commandId());
        var leased = repository.command(command.commandId(), false);
        repository.audit(
                "DEVICE",
                id.toString(),
                "COMMAND_LEASED",
                id,
                command.commandId(),
                "Lease issued once; no automatic motor replay");
        realtime.command(leased);
        return Optional.of(
                new LeasedCommand(
                        "hardware.v1",
                        leased.commandId(),
                        id,
                        leased.action().wire(),
                        leased.targetStation() == null ? 0 : leased.targetStation(),
                        leased.orderId() == null ? 0 : leased.orderId(),
                        leased.issuedAt(),
                        leased.expiresAt(),
                        token,
                        leased.attempt(),
                        1));
    }

    @Transactional
    public void ack(UUID deviceId, UUID id, Ack ack) {
        var device = repository.device(deviceId, true);
        var command = repository.command(id, true);
        ownership(deviceId, command);
        var evidence =
                repository
                        .sql()
                        .queryForList(
                                "SELECT lease_verifier,leased_serial_epoch FROM hardware_commands WHERE id=?",
                                id)
                        .getFirst();
        if (!command.expiresAt().isAfter(clock.instant())
                || !HardwareSecrets.matches(
                        ack.leaseToken(), (String) evidence.get("lease_verifier"))
                || !Objects.equals(device.epoch(), evidence.get("leased_serial_epoch")))
            throw ApiException.conflict(
                    "HARDWARE_COMMAND_EXPIRED", "Expired, superseded or invalid command lease");
        if (command.status() == CommandState.DISPATCHED
                || command.status() == CommandState.ACKNOWLEDGED
                || command.status() == CommandState.MOVING
                || command.status() == CommandState.TIMED_DONE
                || command.status() == CommandState.ARRIVED
                || command.status() == CommandState.SUCCEEDED) return;
        if (command.status() != CommandState.LEASED)
            throw ApiException.conflict(
                    "INVALID_COMMAND_TRANSITION", "Only the current lease can be acknowledged");
        if (command.action() == Action.MOVE_TO_TABLE) {
            requireReady(device);
            if (timed(id) != device.timed())
                throw ApiException.conflict("DEVICE_NOT_READY", "Positioning mode changed");
        }
        transition(command, CommandState.DISPATCHED, null);
        repository.audit(
                "DEVICE",
                deviceId.toString(),
                "COMMAND_DISPATCHED",
                deviceId,
                id,
                "Device acknowledged current fence before serial write");
    }

    @Transactional
    public void event(UUID deviceId, UUID id, CommandEvent event) {
        DeviceService.uuid(event.eventId());
        if (!id.equals(event.commandId()))
            throw ApiException.badRequest("INVALID_REQUEST", "Path and body commandId differ");
        limits.check("command-event:" + deviceId, 600);
        var device = repository.device(deviceId, true);
        var command = repository.command(id, true);
        ownership(deviceId, command);
        String fingerprint = HardwareSecrets.hash(repository.json(event));
        var duplicate =
                repository
                        .sql()
                        .queryForList(
                                "SELECT command_id,device_id,fingerprint FROM hardware_command_events WHERE event_id=?",
                                event.eventId());
        if (!duplicate.isEmpty()) {
            var old = duplicate.getFirst();
            if (!id.equals(old.get("command_id"))
                    || !deviceId.equals(old.get("device_id"))
                    || !fingerprint.equals(old.get("fingerprint")))
                throw ApiException.conflict(
                        "HARDWARE_COMMAND_CONFLICT",
                        "eventId already identifies different evidence");
            return;
        }
        Instant now = clock.instant();
        if (event.occurredAt().isAfter(now.plusSeconds(2))
                || event.occurredAt().isBefore(command.createdAt().minusSeconds(1))
                || command.issuedAt() != null
                        && event.occurredAt().isBefore(command.issuedAt().minusSeconds(2)))
            throw ApiException.badRequest("INVALID_REQUEST", "Invalid event timestamp");
        if ((event.kind() == EventKind.ARRIVED && timed(id))
                || (event.kind() == EventKind.TIMED_DONE && (!timed(id) || event.station() == null)))
            throw ApiException.conflict("INVALID_COMMAND_TRANSITION",
                    "Timed delivery requires a matching timer result and staff confirmation");
        if (command.action() == Action.MOVE_TO_TABLE
                && event.station() != null
                && !event.station().equals(command.targetStation()))
            throw ApiException.conflict(
                    "INVALID_COMMAND_TRANSITION", "Arrival station differs from server target");
        if (command.status().active() && command.status() != CommandState.QUEUED) {
            UUID epoch =
                    repository
                            .sql()
                            .queryForObject(
                                    "SELECT leased_serial_epoch FROM hardware_commands WHERE id=?",
                                    UUID.class,
                                    id);
            if (!Objects.equals(epoch, device.epoch()) || !command.expiresAt().isAfter(now)) {
                safety.inspect(deviceId, "LATE_EXECUTION_EVIDENCE");
                command = repository.command(id, false);
            }
        }
        if (event.kind() == EventKind.MOVING && command.status() == CommandState.DISPATCHED && timed(id))
            throw ApiException.conflict("INVALID_COMMAND_TRANSITION", "Timed motion requires serial ACK first");
        CommandState next =
                CommandTransitions.apply(command.status(), command.action(), event.kind());
        boolean applied = next != command.status();
        if (next == CommandState.NEEDS_INSPECTION && command.status().active()) {
            safety.inspect(
                    deviceId, event.errorCode() == null ? "HARDWARE_FAULT" : event.errorCode());
        } else if (applied) transition(command, next, event.errorCode());
        if (event.kind() == EventKind.STOPPED && command.action() == Action.REQUEST_STOP)
            safety.inspect(deviceId, "STOPPED_POSITION_UNKNOWN");
        if ((event.kind() == EventKind.FAULT || event.kind() == EventKind.NEEDS_INSPECTION)
                && !command.status().active())
            safety.inspect(
                    deviceId, event.errorCode() == null ? "HARDWARE_FAULT" : event.errorCode());
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_command_events(event_id,command_id,device_id,kind,fingerprint,occurred_at,received_at,applied) VALUES(?,?,?,?,?,?,?,?)",
                        event.eventId(),
                        id,
                        deviceId,
                        event.kind().name(),
                        fingerprint,
                        event.occurredAt(),
                        now,
                        applied);
    }

    private void ownership(UUID device, CommandView command) {
        if (!device.equals(command.deviceId()))
            throw new AccessDeniedException("Command belongs to another device");
    }

    private void transition(CommandView command, CommandState next, String error) {
        Instant now = clock.instant();
        String code =
                next == CommandState.FAILED ? (error == null ? "COMMAND_REJECTED" : error) : error;
        repository
                .sql()
                .update(
                        "UPDATE hardware_commands SET status=?,serial_ack_at=CASE WHEN ?='ACKNOWLEDGED' THEN coalesce(serial_ack_at,?) ELSE serial_ack_at END,started_at=CASE WHEN ?='MOVING' THEN coalesce(started_at,?) ELSE started_at END,finished_at=CASE WHEN ? THEN ? ELSE finished_at END,error_code=?,error_message=?,version=version+1 WHERE id=?",
                        next.name(),
                        next.name(),
                        now,
                        next.name(),
                        now,
                        !next.active(),
                        now,
                        code,
                        code == null ? null : "Hardware command requires review",
                        command.commandId());
        if (next == CommandState.TIMED_DONE)
            repository.sql().update("""
                UPDATE hardware_devices SET home_confirmed=false, reported_safe=false,
                conveyor_state='TIMED_DONE', estimated_position=?, active_command_id=NULL,
                updated_at=?, version=version+1 WHERE id=?
                """, command.targetStation(), now, command.deviceId());
        String delivery =
                switch (next) {
                    case DISPATCHED, ACKNOWLEDGED -> "DISPATCHED";
                    case MOVING -> "MOVING";
                    case TIMED_DONE -> "TIMED_DONE";
                    case ARRIVED -> "ARRIVED";
                    case FAILED, EXPIRED -> "FAILED";
                    case CANCELLED -> "CANCELLED";
                    case NEEDS_INSPECTION -> "NEEDS_INSPECTION";
                    default -> null;
                };
        if (delivery != null)
            repository
                    .sql()
                    .update(
                            "UPDATE hardware_deliveries SET status=?,updated_at=?,arrived_at=CASE WHEN ?='ARRIVED' THEN ? ELSE arrived_at END WHERE command_id=?",
                            delivery,
                            now,
                            delivery,
                            now,
                            command.commandId());
        if (!next.active()) {
            metrics.timer("hardware_command_duration")
                    .record(
                            Math.max(0, Duration.between(command.createdAt(), now).toMillis()),
                            TimeUnit.MILLISECONDS);
            if (next == CommandState.FAILED || next == CommandState.EXPIRED)
                metrics.counter("hardware_command_failed").increment();
        }
        realtime.command(repository.command(command.commandId(), false));
    }

    @Transactional
    public CommandView cancel(UUID id, String username) {
        var original = repository.command(id, false);
        repository.device(original.deviceId(), true);
        var command = repository.command(id, true);
        if (command.status() == CommandState.CANCELLED) return command;
        if (command.status() != CommandState.QUEUED)
            throw ApiException.conflict(
                    "COMMAND_REQUIRES_INSPECTION",
                    "Only unleased commands can be cancelled; use typed REQUEST_STOP for dispatched work");
        transition(command, CommandState.CANCELLED, null);
        repository.audit(
                "STAFF",
                username,
                "COMMAND_CANCELLED",
                command.deviceId(),
                id,
                "Cancelled before lease");
        return repository.command(id, false);
    }

    @Transactional
    public void expire(UUID deviceId) {
        repository.device(deviceId, true);
        Instant now = clock.instant();
        var expired =
                repository
                        .sql()
                        .query(
                                "SELECT * FROM hardware_commands WHERE device_id=? AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING') AND expires_at<=? ORDER BY id FOR UPDATE",
                                repository.commandMapper(),
                                deviceId,
                                now);
        for (var command : expired) {
            if (command.status() == CommandState.QUEUED)
                transition(command, CommandState.EXPIRED, "HARDWARE_COMMAND_EXPIRED");
            else if (command.action() == Action.REQUEST_STATUS) {
                if (command.status() == CommandState.LEASED && command.attempt() < 3) {
                    repository
                            .sql()
                            .update(
                                    "UPDATE hardware_commands SET status='QUEUED',issued_at=NULL,expires_at=?,lease_verifier=NULL,leased_serial_epoch=NULL,version=version+1 WHERE id=?",
                                    now.plusSeconds(60),
                                    command.commandId());
                    repository.audit(
                            "SYSTEM",
                            "hardware",
                            "SAFE_READ_RETRY",
                            deviceId,
                            command.commandId(),
                            "Unacknowledged read-only command; maximum three leases");
                } else transition(command, CommandState.FAILED, "STATUS_RESPONSE_TIMEOUT");
            } else {
                safety.inspect(deviceId, "LEASE_EXPIRED_UNKNOWN_EXECUTION");
                break;
            }
        }
    }
}
