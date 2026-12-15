package com.restaurant.ordering.hardware.device;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.contract.HardwareTypes.*;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Repository
@RequiredArgsConstructor
public class HardwareRepository {
    private final HardwareSql jdbc;
    private final ObjectMapper json;

    public HardwareSql sql() {
        return jdbc;
    }

    public String json(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot encode hardware data", e);
        }
    }

    public List<String> strings(String raw) {
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Invalid stored hardware data", e);
        }
    }

    public HardwareDevice device(UUID id, boolean lock) {
        return jdbc
                .query(
                        "SELECT * FROM hardware_devices WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                        deviceMapper(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(
                        () -> ApiException.notFound("DEVICE_NOT_FOUND", "Device does not exist"));
    }

    public List<HardwareDevice> devices() {
        return jdbc.query(
                "SELECT * FROM hardware_devices ORDER BY created_at,id LIMIT 200", deviceMapper());
    }

    public List<HardwareDevice> devicesMappedTo(long tableId) {
        return jdbc.query(
                "SELECT d.* FROM hardware_devices d JOIN hardware_station_mappings m ON m.device_id=d.id WHERE m.table_id=?",
                deviceMapper(),
                tableId);
    }

    private RowMapper<HardwareDevice> deviceMapper() {
        return (r, n) ->
                new HardwareDevice(
                        r.getObject("id", UUID.class),
                        r.getString("name"),
                        time(r, "revoked_at"),
                        r.getLong("credential_version"),
                        time(r, "last_seen_at"),
                        r.getObject("serial_epoch", UUID.class),
                        r.getLong("connection_generation"),
                        ConveyorState.valueOf(r.getString("conveyor_state")),
                        r.getBoolean("serial_connected"),
                        r.getBoolean("arduino_detected"),
                        r.getString("firmware_version"),
                        (Integer) r.getObject("protocol_version"),
                        r.getBoolean("reported_safe"),
                        (Integer) r.getObject("current_position"),
                        (Integer) r.getObject("estimated_position"),
                        r.getBoolean("home_confirmed"),
                        r.getObject("active_command_id", UUID.class),
                        r.getBoolean("button_controller_online"),
                        r.getBoolean("paused"),
                        r.getString("fault_code"),
                        strings(r.getString("capabilities")),
                        strings(r.getString("supported_actions")),
                        r.getBoolean("motion_blocked"),
                        r.getLong("button_accepted"),
                        r.getLong("button_dropped"),
                        r.getString("last_button_drop_reason"),
                        time(r, "updated_at"));
    }

    public List<Mapping> mappings(UUID id) {
        return jdbc.query(
                "SELECT t.number,m.station FROM hardware_station_mappings m JOIN restaurant_tables t ON t.id=m.table_id WHERE m.device_id=? ORDER BY t.number",
                (r, n) -> new Mapping(r.getInt(1), r.getInt(2)),
                id);
    }

    public long staff(String username) {
        return jdbc
                .query(
                        "SELECT id FROM staff_users WHERE username=? AND enabled AND role IN ('ADMIN','KITCHEN')",
                        (r, n) -> r.getLong(1),
                        username)
                .stream()
                .findFirst()
                .orElseThrow(
                        () ->
                                new org.springframework.security.authentication
                                        .BadCredentialsException("Staff unavailable"));
    }

    public void audit(
            String actorType,
            String actor,
            String action,
            UUID device,
            UUID command,
            String detail) {
        jdbc.update(
                "INSERT INTO hardware_audit_log(actor_type,actor_id,action,device_id,command_id,detail) VALUES(?,?,?,?,?,?)",
                actorType,
                actor,
                action,
                device,
                command,
                detail);
    }

    public CommandView command(UUID id, boolean lock) {
        return jdbc
                .query(
                        "SELECT * FROM hardware_commands WHERE id=?" + (lock ? " FOR UPDATE" : ""),
                        commandMapper(),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(
                        () ->
                                ApiException.notFound(
                                        "HARDWARE_COMMAND_NOT_FOUND", "Command does not exist"));
    }

    public List<CommandView> commands(UUID device, int limit) {
        return jdbc.query(
                "SELECT * FROM hardware_commands WHERE device_id=? ORDER BY created_at DESC,id LIMIT ?",
                commandMapper(),
                device,
                limit);
    }

    public RowMapper<CommandView> commandMapper() {
        return (r, n) ->
                new CommandView(
                        r.getObject("id", UUID.class),
                        r.getObject("device_id", UUID.class),
                        (Long) r.getObject("order_id"),
                        Action.valueOf(r.getString("action")),
                        (Integer) r.getObject("target_station"),
                        CommandState.valueOf(r.getString("status")),
                        r.getObject("idempotency_key", UUID.class),
                        time(r, "created_at"),
                        time(r, "issued_at"),
                        time(r, "expires_at"),
                        r.getInt("attempt"),
                        r.getLong("fencing_version"),
                        time(r, "serial_ack_at"),
                        time(r, "started_at"),
                        time(r, "finished_at"),
                        r.getString("error_code"),
                        r.getString("error_message"),
                        time(r, "inspection_resolved_at"),
                        r.getLong("version"));
    }

    public List<DeliveryView> deliveries(long order) {
        return jdbc.query(
                "SELECT * FROM hardware_deliveries WHERE order_id=? ORDER BY attempt DESC",
                deliveryMapper(),
                order);
    }

    public RowMapper<DeliveryView> deliveryMapper() {
        return (r, n) ->
                new DeliveryView(
                        r.getObject("id", UUID.class),
                        r.getLong("order_id"),
                        r.getObject("device_id", UUID.class),
                        r.getObject("command_id", UUID.class),
                        r.getInt("attempt"),
                        DeliveryState.valueOf(r.getString("status")),
                        time(r, "created_at"),
                        time(r, "updated_at"),
                        time(r, "arrived_at"),
                        time(r, "picked_up_at"),
                        time(r, "inspection_resolved_at"));
    }

    public static Instant time(ResultSet row, String column) throws SQLException {
        var time = row.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }
}
