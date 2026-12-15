package com.restaurant.ordering.hardware.controlsession;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.device.HardwareRepository;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.realtime.security.StompSessions;

import lombok.RequiredArgsConstructor;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.Principal;
import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ControlSessionService implements HardwareSessionAccess {
    private final HardwareRepository repository;
    private final StompSessions sessions;
    private final HardwareProperties properties;
    private final Clock clock;

    @Transactional
    public ControlSession create(CreateControlSession request, String username) {
        var device = repository.device(request.deviceId(), true);
        long staff = repository.staff(username);
        Instant now = clock.instant();
        if (!device.online(now, properties.getOfflineSeconds()))
            throw ApiException.conflict("DEVICE_OFFLINE", "Device must be online before binding");
        String ws =
                sessions.findClient(username, request.browserClientInstanceId())
                        .orElseThrow(
                                () ->
                                        ApiException.conflict(
                                                "CONTROL_SESSION_EXPIRED",
                                                "Connect an authenticated STOMP session with browserClientInstanceId first"));
        var previous = active(device.id());
        if (previous.isPresent()) {
            var old = previous.get();
            if (old.staffUserId() == staff
                    && old.browserClientInstanceId().equals(request.browserClientInstanceId())
                    && old.boundWebSocketSessionId().equals(ws)) return old;
            throw ApiException.conflict(
                    "CONTROL_SESSION_BUSY",
                    "This controller is bound to another live browser session");
        }
        repository
                .sql()
                .update(
                        "UPDATE hardware_control_sessions SET ended_at=? WHERE device_id=? AND ended_at IS NULL",
                        now,
                        device.id());
        UUID id = UUID.randomUUID();
        Instant expiry = now.plusSeconds(properties.getControlSeconds());
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_control_sessions(id,device_id,staff_user_id,browser_client_instance_id,websocket_session_id,created_at,expires_at,last_renewed_at) VALUES(?,?,?,?,?,?,?,?)",
                        id,
                        device.id(),
                        staff,
                        request.browserClientInstanceId(),
                        ws,
                        now,
                        expiry,
                        now);
        repository.audit(
                "STAFF", username, "CONTROL_BOUND", device.id(), null, "One browser session bound");
        return new ControlSession(
                id, device.id(), staff, request.browserClientInstanceId(), ws, now, expiry, now);
    }

    @Transactional
    public ControlSession renew(UUID id, String username) {
        var initial = required(id);
        repository.device(initial.deviceId(), true);
        var control = required(id);
        long staff = repository.staff(username);
        if (control.staffUserId() != staff)
            throw new AccessDeniedException("Control session belongs to another staff user");
        if (repository
                        .sql()
                        .queryForObject(
                                "SELECT count(*) FROM hardware_control_sessions WHERE id=? AND ended_at IS NULL",
                                Long.class,
                                id)
                != 1)
            throw ApiException.conflict("CONTROL_SESSION_EXPIRED", "Control lease has ended");
        if (!live(control)
                || !sessions.subscribed(
                        control.boundWebSocketSessionId(), HardwareRealtime.CONTROL + id))
            throw ApiException.conflict(
                    "CONTROL_SESSION_EXPIRED", "Control subscription is no longer active");
        Instant now = clock.instant(), expiry = now.plusSeconds(properties.getControlSeconds());
        repository
                .sql()
                .update(
                        "UPDATE hardware_control_sessions SET expires_at=?,last_renewed_at=? WHERE id=? AND ended_at IS NULL",
                        expiry,
                        now,
                        id);
        return new ControlSession(
                id,
                control.deviceId(),
                staff,
                control.browserClientInstanceId(),
                control.boundWebSocketSessionId(),
                control.createdAt(),
                expiry,
                now);
    }

    @Transactional
    public void delete(UUID id, String username) {
        var initial = required(id);
        repository.device(initial.deviceId(), true);
        var control = required(id);
        if (control.staffUserId() != repository.staff(username))
            throw new AccessDeniedException("Control session belongs to another staff user");
        repository
                .sql()
                .update(
                        "UPDATE hardware_control_sessions SET ended_at=coalesce(ended_at,?) WHERE id=?",
                        clock.instant(),
                        id);
        repository.audit(
                "STAFF",
                username,
                "CONTROL_RELEASED",
                control.deviceId(),
                null,
                "Binding released");
    }

    @Transactional(readOnly = true)
    public ControlSession get(UUID id, String username) {
        var control = required(id);
        if (control.staffUserId() != repository.staff(username))
            throw new AccessDeniedException("Control session belongs to another staff user");
        return control;
    }

    public Optional<ControlSession> active(UUID device) {
        return activeBinding(device, null);
    }

    // Fetch the live staff identity with the binding on both sides of publication.
    // The only variable SQL fragment selects one of two indexed UUID columns.
    private Optional<ControlSession> activeBinding(UUID device, UUID sessionId) {
        String key = device != null ? "c.device_id" : "c.id";
        return repository.sql().query(
                        """
                        SELECT c.*, u.username AS owner_name
                        FROM hardware_control_sessions c JOIN staff_users u ON u.id=c.staff_user_id
                        WHERE c.ended_at IS NULL AND c.expires_at>?
                          AND u.enabled AND u.role IN ('ADMIN','KITCHEN') AND
                        """ + key + "=?",
                        (row, n) -> {
                            var control = mapper().mapRow(row, n);
                            return Map.entry(control, row.getString("owner_name"));
                        },
                        clock.instant(), device != null ? device : sessionId)
                .stream()
                .filter(entry -> {
                    var control = entry.getKey();
                    return control.expiresAt().isAfter(clock.instant())
                            && sessions.matchesOwner(control.boundWebSocketSessionId(),
                                    control.browserClientInstanceId(), entry.getValue());
                })
                .map(Map.Entry::getKey)
                .findFirst();
    }

    public boolean live(ControlSession control) {
        return control.expiresAt().isAfter(clock.instant())
                && sessions.matches(
                        control.boundWebSocketSessionId(),
                        control.browserClientInstanceId(),
                        control.staffUserId(),
                        repository.sql());
    }

    @Override
    public boolean owns(UUID id, String ws, Principal principal) {
        if (!(principal instanceof JwtAuthenticationToken token)
                || token.getToken().getExpiresAt() == null
                || !token.getToken().getExpiresAt().isAfter(clock.instant())) return false;
        var binding = activeBinding(null, id);
        if (binding.isEmpty()) return false;
        var control = binding.get();
        return control.boundWebSocketSessionId().equals(ws)
                && sessions.username(ws).filter(principal.getName()::equals).isPresent();
    }

    private ControlSession required(UUID id) {
        return repository
                .sql()
                .query("SELECT * FROM hardware_control_sessions WHERE id=?", mapper(), id)
                .stream()
                .findFirst()
                .orElseThrow(
                        () ->
                                ApiException.notFound(
                                        "CONTROL_SESSION_EXPIRED",
                                        "Control session does not exist"));
    }

    private org.springframework.jdbc.core.RowMapper<ControlSession> mapper() {
        return (r, n) ->
                new ControlSession(
                        r.getObject("id", UUID.class),
                        r.getObject("device_id", UUID.class),
                        r.getLong("staff_user_id"),
                        r.getObject("browser_client_instance_id", UUID.class),
                        r.getString("websocket_session_id"),
                        HardwareRepository.time(r, "created_at"),
                        HardwareRepository.time(r, "expires_at"),
                        HardwareRepository.time(r, "last_renewed_at"));
    }
}
