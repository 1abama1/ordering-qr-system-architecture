package com.restaurant.ordering.hardware.contract;

import static com.restaurant.ordering.hardware.contract.HardwareTypes.*;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.util.*;

public final class HardwareDtos {
    private HardwareDtos() {}

    @Schema(name = "HardwareV1PairingRequest")
    public record PairingRequest(@NotBlank @Size(max = 100) String name, UUID deviceId) {}

    @Schema(name = "HardwareV1PairingResponse")
    public record PairingResponse(UUID pairingId, String pairingCode, Instant expiresAt) {}

    @Schema(name = "HardwareV1Enroll")
    public record Enroll(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            @NotBlank @Pattern(regexp = "[a-zA-Z0-9-]{6,64}") String pairingCode) {
        @Override
        public String toString() {
            return "Enroll[REDACTED]";
        }
    }

    @Schema(name = "HardwareV1Enrolled")
    public record Enrolled(String contract, UUID deviceId, String deviceSecret) {
        @Override
        public String toString() {
            return "Enrolled[REDACTED]";
        }
    }

    @Schema(name = "HardwareV1Authenticate")
    public record Authenticate(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            @NotNull UUID deviceId,
            @NotBlank @Size(min = 16, max = 512) String deviceSecret) {
        @Override
        public String toString() {
            return "Authenticate[REDACTED]";
        }
    }

    @Schema(name = "HardwareV1DeviceToken")
    public record DeviceToken(
            String contract, String accessToken, Instant expiresAt, List<String> scopes) {
        @Override
        public String toString() {
            return "DeviceToken[REDACTED]";
        }
    }

    @Schema(name = "HardwareV1Mapping")
    public record Mapping(@Min(1) @Max(10000) int tableNumber, @Min(1) @Max(6) int station) {}

    @Schema(name = "HardwareV1Mappings")
    public record Mappings(@NotNull @Size(min = 6, max = 6) List<@Valid Mapping> mappings) {}

    @Schema(name = "HardwareV1DeviceConfig")
    public record DeviceConfig(
            String contract,
            UUID deviceId,
            List<Integer> stationMapping,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            List<Integer> tableNumbers,
            UUID browserSessionId,
            Instant browserSessionExpiresAt) {}

    @Schema(name = "HardwareV1Heartbeat")
    public record Heartbeat(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            UUID deviceId,
            @NotNull UUID sessionId,
            @NotNull ConveyorState state,
            @NotNull Boolean paused,
            @NotNull @AssertFalse Boolean simulation,
            Boolean serialConnected,
            Boolean arduinoDetected,
            @Size(max = 32) String firmwareVersion,
            @Min(1) @Max(1) Integer protocolVersion,
            Boolean safe,
            @Min(1) @Max(6) Integer currentPosition,
            @Min(1) @Max(6) Integer estimatedPosition,
            Boolean homeConfirmed,
            UUID activeCommandId,
            Boolean buttonControllerOnline,
            @Pattern(regexp = "[A-Z0-9_]{1,64}") String faultCode,
            @Size(max = 16) List<@Pattern(regexp = "[A-Z0-9_]{1,32}") String> capabilities,
            @Size(max = 3) List<@Pattern(regexp = "MOVE_TO|STOP|STATUS") String> supportedActions) {
        @JsonIgnore
        public boolean full() {
            return serialConnected != null
                    && arduinoDetected != null
                    && firmwareVersion != null
                    && protocolVersion != null
                    && safe != null
                    && buttonControllerOnline != null
                    && capabilities != null;
        }
    }

    @Schema(name = "HardwareV1Telemetry")
    public record Telemetry(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            UUID deviceId,
            @NotNull ConveyorState state,
            @NotNull @AssertFalse Boolean simulation) {}

    @Schema(name = "HardwareV1DeviceView")
    public record DeviceView(
            UUID deviceId,
            String name,
            String connectionStatus,
            Instant lastSeenAt,
            UUID serialEpoch,
            long connectionGeneration,
            ConveyorState conveyorState,
            boolean serialConnected,
            boolean arduinoDetected,
            String firmwareVersion,
            Integer protocolVersion,
            boolean firmwareCompatible,
            boolean conveyorReady,
            boolean safeToAcceptCommands,
            Integer currentPosition,
            @Min(1) @Max(6) Integer estimatedPosition,
            Boolean homeConfirmed,
            UUID activeCommandId,
            boolean buttonControllerOnline,
            boolean paused,
            String faultCode,
            List<String> capabilities,
            List<String> supportedActions,
            boolean needsInspection,
            boolean revoked,
            long credentialVersion,
            List<Mapping> mappings,
            long buttonAccepted,
            long buttonDropped,
            String lastButtonDropReason,
            Instant updatedAt) {}

    @Schema(name = "HardwareV1CreateCommand")
    public record CreateCommand(
            @Positive Long orderId,
            @NotNull Action action,
            @NotNull UUID idempotencyKey,
            UUID deviceId) {}

    @Schema(name = "HardwareV1CommandView")
    public record CommandView(
            UUID commandId,
            UUID deviceId,
            Long orderId,
            Action action,
            Integer targetStation,
            CommandState status,
            UUID idempotencyKey,
            Instant createdAt,
            Instant issuedAt,
            Instant expiresAt,
            int attempt,
            long fencingVersion,
            Instant serialAckAt,
            Instant startedAt,
            Instant finishedAt,
            String errorCode,
            String errorMessage,
            Instant inspectionResolvedAt,
            long version) {}

    @Schema(name = "HardwareV1LeasedCommand")
    public record LeasedCommand(
            String contract,
            UUID commandId,
            UUID deviceId,
            String action,
            int targetStation,
            long orderId,
            Instant issuedAt,
            Instant expiresAt,
            String leaseToken,
            int attempt,
            int version) {
        @Override
        public String toString() {
            return "LeasedCommand[commandId=" + commandId + ", leaseToken=REDACTED]";
        }
    }

    @Schema(name = "HardwareV1Ack")
    public record Ack(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            @NotBlank @Size(max = 512) String leaseToken,
            @Min(1) @Max(1) int version) {
        @Override
        public String toString() {
            return "Ack[REDACTED]";
        }
    }

    @Schema(name = "HardwareV1CommandEvent")
    public record CommandEvent(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            @NotNull UUID eventId,
            @NotNull UUID commandId,
            @Min(1) @Max(1) int version,
            @NotNull EventKind kind,
            @NotNull Instant occurredAt,
            @Min(1) @Max(6) Integer station,
            @Pattern(regexp = "[A-Z0-9_]{1,64}") String errorCode) {}

    @Schema(name = "HardwareV1ButtonEvent")
    public record ButtonEvent(
            @NotNull @Pattern(regexp = "hardware\\.v1") String contract,
            @NotNull UUID eventId,
            UUID deviceId,
            @NotNull UUID sessionId,
            @NotNull @Min(0) @Max(4294967295L) Long seq,
            @NotNull Button button,
            @NotNull Edge edge,
            @NotNull Instant occurredAt,
            @NotNull Instant expiresAt,
            UUID browserSessionId,
            @NotNull @AssertFalse Boolean simulation) {}

    @Schema(name = "HardwareV1CreateControlSession")
    public record CreateControlSession(
            @NotNull UUID deviceId, @NotNull UUID browserClientInstanceId) {}

    @Schema(name = "HardwareV1ControlSession")
    public record ControlSession(
            UUID controlSessionId,
            UUID deviceId,
            long staffUserId,
            UUID browserClientInstanceId,
            String boundWebSocketSessionId,
            Instant createdAt,
            Instant expiresAt,
            Instant lastRenewedAt) {}

    @Schema(name = "HardwareV1Confirmation")
    public record Confirmation(@AssertTrue @NotNull Boolean confirmed) {}

    @Schema(name = "HardwareV1DeliveryView")
    public record DeliveryView(
            UUID deliveryId,
            long orderId,
            UUID deviceId,
            UUID commandId,
            int attempt,
            DeliveryState state,
            Instant createdAt,
            Instant updatedAt,
            Instant arrivedAt,
            Instant pickedUpAt,
            Instant inspectionResolvedAt) {}

    @Schema(name = "HardwareV1HardwareEvent")
    public record HardwareEvent(
            UUID eventId,
            String type,
            Instant occurredAt,
            UUID deviceId,
            int protocolVersion,
            Object payload) {}

    @Schema(name = "HardwareV1InputPayload")
    public record InputPayload(
            UUID controlSessionId,
            UUID serialEpoch,
            long seq,
            Button button,
            Edge edge,
            Instant expiresAt) {}
}
