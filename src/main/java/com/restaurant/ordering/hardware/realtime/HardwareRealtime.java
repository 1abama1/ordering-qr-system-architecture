package com.restaurant.ordering.hardware.realtime;

import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.device.HardwareDevice;
import com.restaurant.ordering.realtime.event.OutboundEvent;

import lombok.RequiredArgsConstructor;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.*;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class HardwareRealtime {
    public static final String STATUS = "/topic/hardware/status";
    public static final String CONTROL = "/topic/hardware/control/";
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public record StatusPayload(
            String state,
            Instant updatedAt,
            UUID activeCommandId,
            String faultCode,
            String commandStatus) {}

    public void device(HardwareDevice device) {
        publish(
                STATUS,
                "DEVICE_STATUS",
                device.id(),
                new StatusPayload(
                        device.state().name(),
                        device.updatedAt(),
                        device.activeCommand(),
                        device.fault(),
                        null));
    }

    public void command(CommandView command) {
        publish(
                STATUS,
                "COMMAND_STATUS",
                command.deviceId(),
                new StatusPayload(
                        null,
                        clock.instant(),
                        command.commandId(),
                        command.errorCode(),
                        command.status().name()));
    }

    public void input(UUID eventId, UUID device, UUID control, InputPayload payload) {
        publish(eventId, CONTROL + control, "BUTTON_INPUT", device, payload);
    }

    private void publish(String destination, String type, UUID device, Object payload) {
        publish(UUID.randomUUID(), destination, type, device, payload);
    }

    private void publish(UUID eventId, String destination, String type, UUID device, Object payload) {
        events.publishEvent(
                new OutboundEvent(
                        destination,
                        new HardwareEvent(
                                eventId, type, clock.instant(), device, 1, payload),
                        payload instanceof InputPayload input ? input.expiresAt() : null));
    }
}
