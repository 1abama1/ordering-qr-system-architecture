package com.restaurant.ordering.hardware.device;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.command.HardwareSafetyService;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.contract.HardwareTypes.ConveyorState;
import com.restaurant.ordering.hardware.controlsession.ControlSessionService;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.hardware.security.HardwareRateLimiter;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class DeviceService {
    @io.swagger.v3.oas.annotations.media.Schema(name = "HardwareV1Diagnostics")
    public record Diagnostics(String controllerStaff, Instant controllerExpiresAt, List<AuditEntry> audit) {}
    @io.swagger.v3.oas.annotations.media.Schema(name = "HardwareV1AuditEntry")
    public record AuditEntry(long id, Instant occurredAt, String actorType, String actorId,
                             String action, UUID commandId, String detail) {}

    @Transactional(readOnly = true)
    public Diagnostics diagnostics(UUID deviceId) {
        repository.device(deviceId, false);
        var binding = controls.active(deviceId).orElse(null);
        var staff = binding == null ? null : repository.sql().queryForObject(
                "SELECT username FROM staff_users WHERE id=?", String.class, binding.staffUserId());
        var audit = repository.sql().query("""
                SELECT id,occurred_at,actor_type,actor_id,action,command_id,detail
                FROM hardware_audit_log WHERE device_id=? ORDER BY id DESC LIMIT 50
                """, (r, n) -> new AuditEntry(r.getLong("id"), HardwareRepository.time(r, "occurred_at"),
                r.getString("actor_type"), r.getString("actor_id"), r.getString("action"),
                r.getObject("command_id", UUID.class), r.getString("detail")), deviceId);
        return new Diagnostics(staff, binding == null ? null : binding.expiresAt(), audit);
    }
    private final HardwareRepository repository;
    private final HardwareProperties properties;
    private final HardwareSafetyService safety;
    private final HardwareRealtime realtime;
    private final ControlSessionService controls;
    private final HardwareRateLimiter limits;
    private final Clock clock;

    public static void identity(UUID authenticated, UUID claimed) {
        if (claimed != null && !authenticated.equals(claimed))
            throw new AccessDeniedException("Device identity must match verified token");
    }

    public static void uuid(UUID value) {
        if (value == null || value.equals(new UUID(0, 0)))
            throw ApiException.badRequest("INVALID_REQUEST", "Non-nil UUID required");
    }

    @Transactional
    public void heartbeat(UUID id, Heartbeat heartbeat) {
        identity(id, heartbeat.deviceId());
        uuid(heartbeat.sessionId());
        limits.check("heartbeat:" + id, 120);
        var previous = repository.device(id, true);
        Instant now = clock.instant();
        if (previous.revokedAt() != null)
            throw new ApiException(HttpStatus.UNAUTHORIZED, "DEVICE_REVOKED", "Device revoked");
        boolean changed = !heartbeat.sessionId().equals(previous.epoch());
        boolean unresolved =
                repository
                                .sql()
                                .queryForObject(
                                        "SELECT count(*) FROM hardware_commands WHERE device_id=? AND status IN ('LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE')",
                                        Long.class,
                                        id)
                        > 0;
        boolean timed = heartbeat.capabilities() != null && heartbeat.capabilities().contains("TIMED_CONVEYOR");
        boolean home = Boolean.TRUE.equals(heartbeat.homeConfirmed());
        boolean calibration = heartbeat.state() == ConveyorState.CALIBRATING;
        if ((timed && (heartbeat.currentPosition() != null || heartbeat.state() == ConveyorState.ARRIVED))
                || (home && (!timed || heartbeat.state() != ConveyorState.READY || heartbeat.activeCommandId() != null))
                || (heartbeat.estimatedPosition() != null && (!timed || heartbeat.state() != ConveyorState.TIMED_DONE))
                || (!timed && Set.of(ConveyorState.TIMED_DONE, ConveyorState.AWAITING_HOME).contains(heartbeat.state())))
            throw ApiException.badRequest("INVALID_REQUEST", "Inconsistent positioning observations");
        if (calibration && (!timed || !heartbeat.paused() || heartbeat.activeCommandId() == null || unresolved))
            safety.inspect(id, "UNOWNED_MOTION");
        boolean fault =
                Set.of(ConveyorState.FAULT, ConveyorState.E_STOP, ConveyorState.NEEDS_INSPECTION)
                        .contains(heartbeat.state());
        if (fault
                || unresolved
                        && (changed || timed != previous.timed()
                                || !Boolean.TRUE.equals(heartbeat.serialConnected())
                                || !Boolean.TRUE.equals(heartbeat.arduinoDetected())))
            safety.inspect(id, fault ? "CONVEYOR_FAULT" : "SERIAL_SESSION_CHANGED");
        if (heartbeat.state() == ConveyorState.MOVING) {
            boolean owned =
                    heartbeat.activeCommandId() != null
                            && repository
                                            .sql()
                                            .queryForObject(
                                                    "SELECT count(*) FROM hardware_commands WHERE id=? AND device_id=? AND status IN ('DISPATCHED','ACKNOWLEDGED','MOVING')",
                                                    Long.class,
                                                    heartbeat.activeCommandId(),
                                                    id)
                                    == 1;
            if (!owned) safety.inspect(id, "UNOWNED_MOTION");
        }
        var capabilities =
                heartbeat.capabilities() == null
                        ? List.<String>of()
                        : heartbeat.capabilities().stream().distinct().toList();
        var actions =
                heartbeat.supportedActions() == null
                        ? List.of("MOVE_TO")
                        : heartbeat.supportedActions().stream().distinct().toList();
        repository
                .sql()
                .update(
                        """
            UPDATE hardware_devices SET last_seen_at=?,serial_epoch=?,connection_generation=connection_generation+?,
            conveyor_state=?,serial_connected=?,arduino_detected=?,firmware_version=?,protocol_version=?,
            reported_safe=? AND NOT EXISTS (SELECT 1 FROM hardware_commands c
                WHERE c.device_id=hardware_devices.id AND c.status='TIMED_DONE'),
            current_position=?,estimated_position=?,home_confirmed=?,active_command_id=?,button_controller_online=?,paused=?,fault_code=?,capabilities=?::jsonb,
            supported_actions=?::jsonb,last_state=?::jsonb,updated_at=?,version=version+1 WHERE id=?
            """,
                        now,
                        heartbeat.sessionId(),
                        changed ? 1 : 0,
                        heartbeat.state().name(),
                        Boolean.TRUE.equals(heartbeat.serialConnected()),
                        Boolean.TRUE.equals(heartbeat.arduinoDetected()),
                        heartbeat.firmwareVersion(),
                        heartbeat.protocolVersion(),
                        heartbeat.full() && Boolean.TRUE.equals(heartbeat.safe()),
                        heartbeat.currentPosition(),
                        heartbeat.estimatedPosition(),
                        home,
                        heartbeat.activeCommandId(),
                        Boolean.TRUE.equals(heartbeat.buttonControllerOnline()),
                        heartbeat.paused(),
                        heartbeat.faultCode(),
                        repository.json(capabilities),
                        repository.json(actions),
                        repository.json(heartbeat),
                        now,
                        id);
        if (changed)
            repository
                    .sql()
                    .update(
                            "INSERT INTO hardware_input_cursors(device_id,serial_epoch,last_seq) VALUES(?,?,-1) ON CONFLICT(device_id) DO UPDATE SET serial_epoch=excluded.serial_epoch,last_seq=-1,pressed_buttons='[]'",
                            id,
                            heartbeat.sessionId());
        realtime.device(repository.device(id, false));
    }

    @Transactional
    public void telemetry(UUID id, Telemetry telemetry) {
        identity(id, telemetry.deviceId());
        limits.check("telemetry:" + id, 120);
        repository.device(id, true);
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_device_telemetry(device_id,received_at,state) VALUES(?,?,?::jsonb)",
                        id,
                        clock.instant(),
                        repository.json(telemetry));
        if (Set.of(ConveyorState.FAULT, ConveyorState.E_STOP, ConveyorState.NEEDS_INSPECTION)
                .contains(telemetry.state())) safety.inspect(id, "CONVEYOR_FAULT");
    }

    @Transactional(readOnly = true)
    public DeviceConfig config(UUID id, boolean includeTables) {
        repository.device(id, false);
        var binding = controls.active(id);
        var mapping = repository.mappings(id);
        List<Integer> stations =
                mapping.size() == 6
                        ? mapping.stream().map(Mapping::station).toList()
                        : List.of(1, 2, 3, 4, 5, 6);
        return new DeviceConfig(
                "hardware.v1",
                id,
                stations,
                includeTables && mapping.size() == 6
                        ? mapping.stream().map(Mapping::tableNumber).toList() : null,
                binding.map(ControlSession::controlSessionId).orElse(null),
                binding.map(ControlSession::expiresAt).orElse(null));
    }

    @Transactional(readOnly = true)
    public DeviceView get(UUID id) {
        return view(repository.device(id, false), repository.mappings(id));
    }

    @Transactional(readOnly = true)
    public List<DeviceView> list() {
        var devices = repository.devices();
        var mappings = new HashMap<UUID, List<Mapping>>();
        repository
                .sql()
                .query(
                        "SELECT m.device_id,t.number,m.station FROM hardware_station_mappings m JOIN restaurant_tables t ON t.id=m.table_id ORDER BY m.device_id,t.number",
                        (r, n) -> {
                            mappings.computeIfAbsent(
                                            r.getObject(1, UUID.class), k -> new ArrayList<>())
                                    .add(new Mapping(r.getInt(2), r.getInt(3)));
                            return 0;
                        });
        return devices.stream()
                .map(d -> view(d, mappings.getOrDefault(d.id(), List.of())))
                .toList();
    }

    private DeviceView view(HardwareDevice d, List<Mapping> mappings) {
        Instant now = clock.instant();
        boolean online = d.online(now, properties.getOfflineSeconds());
        String connection =
                d.revokedAt() != null
                        ? "REVOKED"
                        : d.lastSeenAt() == null ? "OFFLINE" : online ? "ONLINE" : "STALE";
        boolean physical =
                d.serialConnected()
                        && d.arduinoDetected()
                        && d.compatible()
                        && d.reportedSafe()
                        && d.verifiedStart()
                        && d.activeCommand() == null
                        && (d.state() == ConveyorState.READY || d.state() == ConveyorState.ARRIVED);
        return new DeviceView(
                d.id(),
                d.name(),
                connection,
                d.lastSeenAt(),
                d.epoch(),
                d.generation(),
                d.state(),
                d.serialConnected(),
                d.arduinoDetected(),
                d.firmware(),
                d.protocol(),
                d.compatible(),
                physical,
                d.ready(now, properties.getOfflineSeconds()) && mappings.size() == 6,
                d.position(),
                online && d.serialConnected() && d.arduinoDetected() ? d.estimate() : null,
                online && d.homeConfirmed() && d.serialConnected() && d.arduinoDetected(),
                d.activeCommand(),
                d.buttonsOnline(),
                d.paused(),
                d.fault(),
                d.capabilities(),
                d.actions(),
                d.blocked(),
                d.revokedAt() != null,
                d.credentialVersion(),
                mappings,
                d.accepted(),
                d.dropped(),
                d.lastButtonDropReason(),
                d.updatedAt());
    }

    @Transactional
    public DeviceView mappings(UUID id, Mappings request, String username) {
        var d = repository.device(id, true);
        if (!d.paused() || d.activeCommand() != null || d.state() == ConveyorState.MOVING)
            throw ApiException.conflict("CONVEYOR_BUSY", "Pause intake before changing mapping");
        if (repository
                        .sql()
                        .queryForObject(
                                "SELECT count(*) FROM hardware_commands WHERE device_id=? AND status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE')",
                                Long.class,
                                id)
                > 0)
            throw ApiException.conflict(
                    "HARDWARE_COMMAND_CONFLICT", "Commands must be resolved before remapping");
        if (request.mappings().stream().map(Mapping::station).distinct().count() != 6
                || request.mappings().stream().map(Mapping::tableNumber).distinct().count() != 6)
            throw ApiException.badRequest(
                    "INVALID_REQUEST",
                    "Six unique tables and six unique physical stations required");
        var ids = new ArrayList<Long>();
        for (var mapping : request.mappings()) {
            var table =
                    repository
                            .sql()
                            .queryForList(
                                    "SELECT id,is_active FROM restaurant_tables WHERE number=? FOR SHARE",
                                    mapping.tableNumber());
            if (table.isEmpty())
                throw ApiException.notFound("TABLE_NOT_FOUND", "Mapped table does not exist");
            if (!Boolean.TRUE.equals(table.getFirst().get("is_active")))
                throw ApiException.conflict("TABLE_INACTIVE", "Mapped table is inactive");
            ids.add(((Number) table.getFirst().get("id")).longValue());
        }
        repository.sql().update("DELETE FROM hardware_station_mappings WHERE device_id=?", id);
        for (int i = 0; i < ids.size(); i++)
            repository
                    .sql()
                    .update(
                            "INSERT INTO hardware_station_mappings VALUES(?,?,?)",
                            id,
                            ids.get(i),
                            request.mappings().get(i).station());
        repository.audit(
                "STAFF",
                username,
                "MAPPING_UPDATED",
                id,
                null,
                "Six authoritative table-to-station mappings updated");
        return get(id);
    }

    @Transactional
    public DeviceView inspect(UUID id, String username) {
        var d = repository.device(id, true);
        Instant now = clock.instant();
        if (!d.online(now, properties.getOfflineSeconds())
                || !d.serialConnected()
                || !d.arduinoDetected()
                || !d.compatible()
                || !d.reportedSafe()
                || !d.verifiedStart() || d.fault() != null
                || d.activeCommand() != null
                || !d.paused()
                || !(d.state() == ConveyorState.READY || d.state() == ConveyorState.ARRIVED))
            throw ApiException.conflict(
                    "DEVICE_NOT_READY",
                    "Inspection needs a fresh verified start, compatible firmware, released fault and paused intake");
        if (repository
                        .sql()
                        .queryForObject(
                                "SELECT count(*) FROM hardware_commands WHERE device_id=? AND status IN ('LEASED','DISPATCHED','ACKNOWLEDGED','MOVING','TIMED_DONE')",
                                Long.class,
                                id)
                > 0)
            throw ApiException.conflict(
                    "HARDWARE_COMMAND_CONFLICT",
                    "Active execution must first become uncertain or finish");
        repository
                .sql()
                .update(
                        "UPDATE hardware_devices SET motion_blocked=false,updated_at=?,version=version+1 WHERE id=?",
                        now,
                        id);
        repository
                .sql()
                .update(
                        "UPDATE hardware_commands SET inspection_resolved_at=?,version=version+1 WHERE device_id=? AND status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL",
                        now,
                        id);
        repository
                .sql()
                .update(
                        "UPDATE hardware_deliveries SET inspection_resolved_at=?,updated_at=? WHERE device_id=? AND status='NEEDS_INSPECTION' AND inspection_resolved_at IS NULL",
                        now,
                        now,
                        id);
        repository.audit(
                "STAFF",
                username,
                "INSPECTION_CONFIRMED",
                id,
                null,
                "Operator confirmed inspection; historical outcomes remain uncertain");
        return get(id);
    }
}
