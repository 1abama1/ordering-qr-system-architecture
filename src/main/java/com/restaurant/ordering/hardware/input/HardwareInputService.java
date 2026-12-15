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

@lombok.extern.slf4j.Slf4j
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
        long start = System.nanoTime();
        DeviceService.identity(deviceId, event.deviceId());
        DeviceService.uuid(event.eventId());
        DeviceService.uuid(event.sessionId());
        limits.check("buttons:" + deviceId, 6000);
        var d = repository.device(deviceId, true);
        long locked = System.nanoTime();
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
        Duration lifetime = Duration.between(event.occurredAt(), event.expiresAt());
        boolean expired = !event.expiresAt().isAfter(now)
                || event.occurredAt().isAfter(now.plusMillis(250))
                || lifetime.isNegative()
                || lifetime.isZero()
                || lifetime.compareTo(Duration.ofMillis(properties.getButtonTtlMillis())) > 0
                || event.occurredAt().isBefore(now.minusMillis(properties.getButtonTtlMillis()));
        // Retain device -> cursor lock order. Consume expired/duplicate edges without
        // mutating the pressed set. Older sequence numbers never advance the cursor.
        String button = event.button().name();
        boolean press = event.edge() == Edge.PRESS;
        var consumed = repository.sql().query(
                """
                WITH prior AS (
                    SELECT device_id, jsonb_exists(pressed_buttons, ?) AS held
                    FROM hardware_input_cursors
                    WHERE device_id=? AND serial_epoch=? AND last_seq<?
                    FOR UPDATE
                )
                UPDATE hardware_input_cursors c
                SET last_seq=?, pressed_buttons=CASE
                    WHEN ? OR prior.held=? THEN c.pressed_buttons
                    WHEN ? THEN c.pressed_buttons || jsonb_build_array(CAST(? AS text))
                    ELSE c.pressed_buttons - CAST(? AS text)
                END
                FROM prior WHERE c.device_id=prior.device_id
                RETURNING prior.held
                """,
                (row, n) -> row.getBoolean(1),
                button, deviceId, event.sessionId(), event.seq(), event.seq(),
                expired, press, press, button, button);
        if (consumed.isEmpty()) {
            drop(deviceId, "duplicate");
            return;
        }
        if (expired) {
            drop(deviceId, "expired");
            return;
        }
        if (consumed.getFirst() == press) {
            drop(deviceId, "duplicate_edge");
            return;
        }
        long cursorUpdated = System.nanoTime();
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
        log.debug("BTN id={} seq={} identityAndLockUs={} validationAndCursorUs={} bindingAndCounterUs={}",
                event.eventId(), event.seq(), (locked - start) / 1000,
                (cursorUpdated - locked) / 1000, (System.nanoTime() - cursorUpdated) / 1000);
        realtime.input(
                event.eventId(),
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
