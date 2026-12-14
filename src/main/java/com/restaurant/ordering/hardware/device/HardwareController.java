package com.restaurant.ordering.hardware.device;

import com.restaurant.ordering.hardware.command.CommandService;
import com.restaurant.ordering.hardware.contract.HardwareDtos.*;
import com.restaurant.ordering.hardware.controlsession.ControlSessionService;
import com.restaurant.ordering.hardware.delivery.DeliveryService;
import com.restaurant.ordering.hardware.delivery.DeliveryBoard;
import com.restaurant.ordering.hardware.enrollment.EnrollmentService;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import lombok.RequiredArgsConstructor;

import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.*;

@RestController
@RequestMapping("/api/hardware")
@RequiredArgsConstructor
@Validated
@Tag(name = "hardware.v1 Staff API")
@SecurityRequirement(name = "bearerAuth")
public class HardwareController {
    private final EnrollmentService enrollment;
    private final DeviceService devices;
    private final CommandService commands;
    private final ControlSessionService controls;
    private final DeliveryService deliveries;
    private final DeliveryBoard board;

    @PostMapping("/pairings")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<PairingResponse> pairing(
            Principal staff, @Valid @RequestBody PairingRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(enrollment.create(body, staff.getName()));
    }

    @GetMapping("/pairings/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<EnrollmentService.PairingProgress> pairingProgress(
            Principal staff, @PathVariable UUID id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(enrollment.progress(id, staff.getName()));
    }

    @GetMapping("/devices")
    public List<DeviceView> devices() {
        return devices.list();
    }

    @GetMapping("/devices/{id}")
    public DeviceView device(@PathVariable UUID id) {
        return devices.get(id);
    }

    @GetMapping("/devices/{id}/diagnostics")
    @PreAuthorize("hasRole('ADMIN')")
    public DeviceService.Diagnostics diagnostics(@PathVariable UUID id) {
        return devices.diagnostics(id);
    }

    @PostMapping("/devices/{id}/revoke")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(Principal staff, @PathVariable UUID id) {
        enrollment.revoke(id, staff.getName());
    }

    @PutMapping("/devices/{id}/mappings")
    @PreAuthorize("hasRole('ADMIN')")
    public DeviceView mappings(
            Principal staff, @PathVariable UUID id, @Valid @RequestBody Mappings body) {
        return devices.mappings(id, body, staff.getName());
    }

    @PostMapping("/devices/{id}/inspection")
    @PreAuthorize("hasRole('ADMIN')")
    public DeviceView inspect(
            Principal staff, @PathVariable UUID id, @Valid @RequestBody Confirmation confirmation) {
        return devices.inspect(id, staff.getName());
    }

    @PostMapping("/commands")
    @ResponseStatus(HttpStatus.CREATED)
    public CommandView create(Principal staff, @Valid @RequestBody CreateCommand body) {
        return commands.create(body, staff.getName());
    }

    @GetMapping("/commands/{id}")
    public CommandView command(@PathVariable UUID id) {
        return commands.get(id);
    }

    @GetMapping("/commands")
    public List<CommandView> commands(
            @RequestParam UUID deviceId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit) {
        return commands.list(deviceId, limit);
    }

    @PostMapping("/commands/{id}/cancel")
    public CommandView cancel(Principal staff, @PathVariable UUID id) {
        return commands.cancel(id, staff.getName());
    }

    @PostMapping("/control-sessions")
    @ResponseStatus(HttpStatus.CREATED)
    public ControlSession control(Principal staff, @Valid @RequestBody CreateControlSession body) {
        return controls.create(body, staff.getName());
    }

    @GetMapping("/control-sessions/{id}")
    public ControlSession control(Principal staff, @PathVariable UUID id) {
        return controls.get(id, staff.getName());
    }

    @PutMapping("/control-sessions/{id}/lease")
    public ControlSession renew(Principal staff, @PathVariable UUID id) {
        return controls.renew(id, staff.getName());
    }

    @DeleteMapping("/control-sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void release(Principal staff, @PathVariable UUID id) {
        controls.delete(id, staff.getName());
    }

    @GetMapping("/deliveries")
    public List<DeliveryView> deliveries(@RequestParam @Positive long orderId) {
        return deliveries.list(orderId);
    }

    @GetMapping("/deliveries/eligible")
    public List<DeliveryBoard.Order> eligible(
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before,
            @RequestParam(defaultValue = "30") @Min(1) @Max(50) int limit) {
        return board.list(DeliveryBoard.View.READY, before, limit);
    }

    @GetMapping("/deliveries/board")
    public List<DeliveryBoard.Order> deliveryBoard(
            @RequestParam DeliveryBoard.View view,
            @RequestParam(defaultValue = "9223372036854775807") @Positive long before,
            @RequestParam(defaultValue = "30") @Min(1) @Max(50) int limit) {
        return board.list(view, before, limit);
    }

    @PostMapping("/deliveries/{id}/arrival")
    public DeliveryView arrival(
            Principal staff, @PathVariable UUID id, @Valid @RequestBody Confirmation confirmation) {
        return deliveries.arrival(id, staff.getName());
    }

    @PostMapping("/deliveries/{id}/pickup")
    public DeliveryView pickup(
            Principal staff, @PathVariable UUID id, @Valid @RequestBody Confirmation confirmation) {
        return deliveries.pickup(id, staff.getName());
    }
}
