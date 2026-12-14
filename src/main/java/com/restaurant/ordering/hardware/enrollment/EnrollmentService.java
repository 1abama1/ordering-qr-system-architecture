package com.restaurant.ordering.hardware.enrollment;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.command.HardwareSafetyService;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.device.HardwareRepository;
import com.restaurant.ordering.hardware.security.*;

import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class EnrollmentService {
    @io.swagger.v3.oas.annotations.media.Schema(name = "HardwareV1PairingProgress")
    public record PairingProgress(UUID deviceId, Instant expiresAt, boolean completed) {}
    private final HardwareRepository repository;
    private final HardwareProperties properties;
    private final HardwareSafetyService safety;
    private final DeviceTokens tokens;
    private final HardwareRateLimiter limits;
    private final Clock clock;

    @Transactional(readOnly = true)
    public PairingProgress progress(UUID id, String username) {
        return repository.sql().query("""
                SELECT device_id,expires_at,used_at IS NOT NULL AND device_id IS NOT NULL AS completed
                FROM hardware_pairings WHERE id=? AND created_by=?
                """, (r, n) -> new PairingProgress(r.getObject("device_id", UUID.class),
                HardwareRepository.time(r, "expires_at"), r.getBoolean("completed")),
                id, repository.staff(username)).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("PAIRING_INVALID", "Pairing does not exist"));
    }

    @Transactional
    public PairingResponse create(PairingRequest request, String username) {
        limits.check("pairing-staff:" + username, properties.getPairingPerMinute());
        long staff = repository.staff(username);
        if (request.deviceId() != null) {
            var device = repository.device(request.deviceId(), true);
            if (device.revokedAt() == null
                    && (!device.paused()
                            || device.activeCommand() != null
                            || device.state()
                                    == com.restaurant.ordering.hardware.contract.HardwareTypes
                                            .ConveyorState.MOVING))
                throw ApiException.conflict(
                        "CONVEYOR_BUSY", "Pause intake and stop motion before credential rotation");
        }
        UUID id = UUID.randomUUID();
        String code = HardwareSecrets.random(12);
        Instant now = clock.instant(), expires = now.plusSeconds(properties.getPairingSeconds());
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_pairings(id,verifier,name,device_id,created_by,expires_at,created_at) VALUES(?,?,?,?,?,?,?)",
                        id,
                        HardwareSecrets.hash(code),
                        request.name().trim(),
                        request.deviceId(),
                        staff,
                        expires,
                        now);
        repository.audit(
                "STAFF",
                username,
                "PAIRING_CREATED",
                request.deviceId(),
                null,
                "One-time pairing issued");
        return new PairingResponse(id, code, expires);
    }

    @Transactional
    public Enrolled enroll(Enroll request) {
        String verifier = HardwareSecrets.hash(request.pairingCode().toLowerCase(Locale.ROOT));
        // Match revoke/rotation lock order: device first, then its pairing rows.
        var target =
                repository
                        .sql()
                        .queryForList(
                                "SELECT device_id FROM hardware_pairings WHERE verifier=?",
                                verifier);
        if (!target.isEmpty() && target.getFirst().get("device_id") instanceof UUID deviceId)
            repository.device(deviceId, true);
        var found =
                repository
                        .sql()
                        .queryForList(
                                "SELECT * FROM hardware_pairings WHERE verifier=? FOR UPDATE",
                                verifier);
        if (found.isEmpty())
            throw ApiException.badRequest("PAIRING_INVALID", "Invalid pairing code");
        var row = found.getFirst();
        Instant now = clock.instant();
        if (row.get("used_at") != null)
            throw ApiException.conflict("PAIRING_INVALID", "Pairing code already used");
        if (!((java.sql.Timestamp) row.get("expires_at")).toInstant().isAfter(now))
            throw new ApiException(HttpStatus.GONE, "PAIRING_EXPIRED", "Pairing code expired");
        UUID device = (UUID) row.get("device_id");
        long version = 1;
        if (device == null) {
            repository
                    .sql()
                    .queryForObject("SELECT pg_advisory_xact_lock(731994018)", Object.class);
            if (repository.sql().queryForObject("SELECT count(*) FROM hardware_devices", Long.class)
                    >= 200)
                throw ApiException.conflict(
                        "HARDWARE_COMMAND_CONFLICT", "Device inventory limit reached");
            device = UUID.randomUUID();
            repository
                    .sql()
                    .update(
                            "INSERT INTO hardware_devices(id,name,created_at,updated_at) VALUES(?,?,?,?)",
                            device,
                            row.get("name"),
                            now,
                            now);
        } else {
            var existing = repository.device(device, true);
            if (existing.revokedAt() == null
                    && (!existing.paused()
                            || existing.activeCommand() != null
                            || existing.state()
                                    == com.restaurant.ordering.hardware.contract.HardwareTypes
                                            .ConveyorState.MOVING))
                throw ApiException.conflict(
                        "CONVEYOR_BUSY", "Device must be paused and stationary for rotation");
            safety.inspect(device, "CREDENTIAL_ROTATED");
            version = existing.credentialVersion() + 1;
            repository
                    .sql()
                    .update(
                            "UPDATE hardware_devices SET credential_version=?,revoked_at=NULL,last_seen_at=NULL,serial_epoch=NULL,conveyor_state='DISCONNECTED',serial_connected=false,arduino_detected=false,reported_safe=false,current_position=NULL,home_confirmed=false,estimated_position=NULL,active_command_id=NULL,paused=true,updated_at=?,version=version+1 WHERE id=?",
                            version,
                            now,
                            device);
            repository
                    .sql()
                    .update(
                            "UPDATE hardware_control_sessions SET ended_at=? WHERE device_id=? AND ended_at IS NULL",
                            now,
                            device);
        }
        String secret = HardwareSecrets.random(32);
        repository
                .sql()
                .update(
                        "INSERT INTO hardware_device_credentials(device_id,verifier,version,created_at) VALUES(?,?,?,?) ON CONFLICT(device_id) DO UPDATE SET verifier=excluded.verifier,version=excluded.version,revoked_at=NULL,created_at=excluded.created_at",
                        device,
                        HardwareSecrets.hash(secret),
                        version,
                        now);
        repository
                .sql()
                .update(
                        "UPDATE hardware_pairings SET used_at=?,device_id=? WHERE id=?",
                        now,
                        device,
                        row.get("id"));
        repository
                .sql()
                .update(
                        "UPDATE hardware_pairings SET used_at=? WHERE device_id=? AND id<>? AND used_at IS NULL",
                        now,
                        device,
                        row.get("id"));
        repository.audit(
                "DEVICE",
                device.toString(),
                "ENROLLED",
                device,
                null,
                "Device credentials provisioned; verifier only stored");
        return new Enrolled("hardware.v1", device, secret);
    }

    @Transactional(readOnly = true)
    public DeviceToken authenticate(Authenticate request) {
        limits.check("token-device:" + request.deviceId(), 30);
        var rows =
                repository
                        .sql()
                        .queryForList(
                                "SELECT c.verifier,c.version,c.revoked_at,d.revoked_at AS device_revoked FROM hardware_device_credentials c JOIN hardware_devices d ON d.id=c.device_id WHERE c.device_id=?",
                                request.deviceId());
        if (rows.isEmpty()
                || !HardwareSecrets.matches(
                        request.deviceSecret(), (String) rows.getFirst().get("verifier")))
            throw new BadCredentialsException("Invalid device credentials");
        var credential = rows.getFirst();
        if (credential.get("revoked_at") != null || credential.get("device_revoked") != null)
            throw new ApiException(
                    HttpStatus.UNAUTHORIZED, "DEVICE_REVOKED", "Device credentials revoked");
        return tokens.issue(request.deviceId(), ((Number) credential.get("version")).longValue());
    }

    @Transactional
    public void revoke(UUID device, String username) {
        repository.device(device, true);
        safety.inspect(device, "DEVICE_REVOKED");
        Instant now = clock.instant();
        repository
                .sql()
                .update(
                        "UPDATE hardware_devices SET revoked_at=?,credential_version=credential_version+1,paused=true,updated_at=?,version=version+1 WHERE id=?",
                        now,
                        now,
                        device);
        repository
                .sql()
                .update(
                        "UPDATE hardware_device_credentials SET revoked_at=? WHERE device_id=?",
                        now,
                        device);
        repository
                .sql()
                .update(
                        "UPDATE hardware_control_sessions SET ended_at=? WHERE device_id=? AND ended_at IS NULL",
                        now,
                        device);
        repository
                .sql()
                .update(
                        "UPDATE hardware_pairings SET used_at=? WHERE device_id=? AND used_at IS NULL",
                        now,
                        device);
        repository
                .sql()
                .update(
                        "UPDATE hardware_commands SET status='CANCELLED',finished_at=?,error_code='DEVICE_REVOKED',version=version+1 WHERE device_id=? AND status='QUEUED'",
                        now,
                        device);
        repository.audit(
                "STAFF",
                username,
                "DEVICE_REVOKED",
                device,
                null,
                "Credentials and active bindings revoked");
    }
}
