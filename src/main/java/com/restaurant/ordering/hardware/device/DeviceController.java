package com.restaurant.ordering.hardware.device;

import com.restaurant.ordering.hardware.command.*;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.enrollment.EnrollmentService;
import com.restaurant.ordering.hardware.input.HardwareInputService;
import com.restaurant.ordering.hardware.security.DeviceAuthentication;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import lombok.RequiredArgsConstructor;

import org.springframework.http.*;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.UUID;

@lombok.extern.slf4j.Slf4j
@RestController
@RequestMapping("/api/device")
@RequiredArgsConstructor
@Validated
@Tag(name = "hardware.v1 Device API")
public class DeviceController {
    private final EnrollmentService enrollment;
    private final DeviceService devices;
    private final CommandService commands;
    private final CommandPoller poller;
    private final HardwareInputService input;

    @PostMapping("/enroll")
    public ResponseEntity<Enrolled> enroll(@Valid @RequestBody Enroll body) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(enrollment.enroll(body));
    }

    @PostMapping("/auth/token")
    public ResponseEntity<DeviceToken> token(@Valid @RequestBody Authenticate body) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(enrollment.authenticate(body));
    }

    @GetMapping("/config")
    @SecurityRequirement(name = "deviceBearerAuth")
    public DeviceConfig config(DeviceAuthentication device,
            @RequestHeader(name = "X-Dastor-Table-Numbers", defaultValue = "0") String tables) {
        return devices.config(device.deviceId(), "1".equals(tables));
    }

    @PostMapping("/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "deviceBearerAuth")
    public void heartbeat(DeviceAuthentication device, @Valid @RequestBody Heartbeat body) {
        devices.heartbeat(device.deviceId(), body);
    }

    @PostMapping("/telemetry")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "deviceBearerAuth")
    public void telemetry(DeviceAuthentication device, @Valid @RequestBody Telemetry body) {
        devices.telemetry(device.deviceId(), body);
    }

    @GetMapping("/commands/next")
    @SecurityRequirement(name = "deviceBearerAuth")
    public DeferredResult<ResponseEntity<LeasedCommand>> next(
            DeviceAuthentication device,
            @RequestParam(defaultValue = "20") @Min(0) @Max(20) int waitSeconds) {
        return poller.next(device, waitSeconds);
    }

    @PostMapping("/commands/{id}/ack")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "deviceBearerAuth")
    public void ack(
            DeviceAuthentication device, @PathVariable UUID id, @Valid @RequestBody Ack body) {
        commands.ack(device.deviceId(), id, body);
    }

    @PostMapping("/commands/{id}/events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "deviceBearerAuth")
    public void event(
            DeviceAuthentication device,
            @PathVariable UUID id,
            @Valid @RequestBody CommandEvent body) {
        commands.event(device.deviceId(), id, body);
    }

    @PostMapping("/buttons/events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "deviceBearerAuth")
    public void button(DeviceAuthentication device, @Valid @RequestBody ButtonEvent body,
            jakarta.servlet.http.HttpServletRequest request) {
        long start = System.nanoTime();
        input.accept(device.deviceId(), body);
        if (request.getAttribute("buttonStart") instanceof Long received)
            log.debug("BTN id={} seq={} authAndDecodeUs={} transactionUs={}",
                    body.eventId(), body.seq(), (start - received) / 1000,
                    (System.nanoTime() - start) / 1000);
    }
}
