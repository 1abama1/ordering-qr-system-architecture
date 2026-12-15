package com.restaurant.ordering.hardware.input;

import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.contract.HardwareTypes.*;
import com.restaurant.ordering.hardware.controlsession.ControlSessionService;
import com.restaurant.ordering.hardware.device.*;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.hardware.security.HardwareRateLimiter;
import com.restaurant.ordering.realtime.security.StompSessions;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

@Service
@RequiredArgsConstructor
public class HardwareInputService {
    private final HardwareRepository repository;
    private final HardwareProperties properties;
    private final ControlSessionService controls;
    private final StompSessions sessions;
    private final HardwareRealtime realtime;
    private final HardwareRateLimiter limits;
    private final MeterRegistry metrics;
    private final Clock clock;

    @Transactional
    public void accept(UUID deviceId, ButtonEvent event) {
        DeviceService.identity(deviceId, event.deviceId());
        DeviceService.uuid(event.eventId());
        DeviceService.uuid(event.sessionId());
        limits.check("buttons:" + deviceId, 6000);
        var d = repository.device(deviceId, true);
        Instant now = clock.instant();
        metrics.counter("hardware_button_events").increment();
        if (!d.online(now, properties.getOfflineSeconds())
                || !d.serialConnected()
                || !d.arduinoDetected()
                || !d.buttonsOnline()
                || d.protocol() == null
                || d.protocol() != 1
                || d.firmware() == null
                || !d.firmware().matches("1\\.0\\.[0-9]+")
                || !d.capabilities().contains("BUTTONS")) {
            drop(deviceId, "inactive_device");
            return;
        }
        if (!event.sessionId().equals(d.epoch())) {
            drop(deviceId, "epoch_mismatch");
            return;
        }
        var cursor =
                repository
                        .sql()
                        .queryForList(
                                "SELECT * FROM hardware_input_cursors WHERE device_id=? FOR UPDATE",
                                deviceId);
        if (cursor.isEmpty()
                || !event.sessionId().equals(cursor.getFirst().get("serial_epoch"))
                || event.seq() <= ((Number) cursor.getFirst().get("last_seq")).longValue()) {
            drop(deviceId, "duplicate");
            return;
        }
        // Consume even expired sequence numbers: a later timestamp must not revive old input.
        repository
                .sql()
                .update(
                        "UPDATE hardware_input_cursors SET last_seq=? WHERE device_id=?",
                        event.seq(),
                        deviceId);
        Duration lifetime = Duration.between(event.occurredAt(), event.expiresAt());
        if (!event.expiresAt().isAfter(now)
                || event.occurredAt().isAfter(now.plusMillis(250))
                || lifetime.isNegative()
                || lifetime.isZero()
                || lifetime.compareTo(Duration.ofMillis(properties.getButtonTtlMillis())) > 0
                || event.occurredAt().isBefore(now.minusMillis(properties.getButtonTtlMillis()))) {
            drop(deviceId, "expired");
            return;
        }
        var pressed =
                new HashSet<>(
                        repository.strings(cursor.getFirst().get("pressed_buttons").toString()));
        boolean changed =
                event.edge() == Edge.PRESS
                        ? pressed.add(event.button().name())
                        : pressed.remove(event.button().name());
        repository
                .sql()
                .update(
                        "UPDATE hardware_input_cursors SET last_seq=?,pressed_buttons=?::jsonb WHERE device_id=?",
                        event.seq(),
                        repository.json(pressed.stream().sorted().toList()),
                        deviceId);
        if (!changed) {
            drop(deviceId, "duplicate_edge");
            return;
        }
        var bound = controls.active(deviceId);
        if (bound.isEmpty()) {
            drop(deviceId, "unbound");
            return;
        }
        var binding = bound.get();
        if (!binding.controlSessionId().equals(event.browserSessionId())) {
            drop(deviceId, "binding_mismatch");
            return;
        }
        if (!sessions.subscribed(
                binding.boundWebSocketSessionId(),
                HardwareRealtime.CONTROL + binding.controlSessionId())) {
            drop(deviceId, "no_subscription");
            return;
        }
        repository
                .sql()
                .update(
                        "UPDATE hardware_devices SET button_accepted=button_accepted+1 WHERE id=?",
                        deviceId);
        realtime.input(
                deviceId,
                binding.controlSessionId(),
                new InputPayload(
                        binding.controlSessionId(),
                        event.sessionId(),
                        event.seq(),
                        event.button(),
                        event.edge(),
                        event.expiresAt()));
    }

    private void drop(UUID id, String reason) {
        repository
                .sql()
                .update(
                        "UPDATE hardware_devices SET button_dropped=button_dropped+1,last_button_drop_reason=? WHERE id=?",
                        reason,
                        id);
        metrics.counter("hardware_button_dropped", "reason", reason).increment();
    }
}
