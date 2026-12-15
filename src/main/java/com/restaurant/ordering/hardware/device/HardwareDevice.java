package com.restaurant.ordering.hardware.device;

import com.restaurant.ordering.hardware.contract.HardwareTypes.ConveyorState;

import java.time.Instant;
import java.util.*;

/** Reported observations, never a certification of physical safety. */
public record HardwareDevice(
        UUID id,
        String name,
        Instant revokedAt,
        long credentialVersion,
        Instant lastSeenAt,
        UUID epoch,
        long generation,
        ConveyorState state,
        boolean serialConnected,
        boolean arduinoDetected,
        String firmware,
        Integer protocol,
        boolean reportedSafe,
        Integer position,
        Integer estimate,
        boolean homeConfirmed,
        UUID activeCommand,
        boolean buttonsOnline,
        boolean paused,
        String fault,
        List<String> capabilities,
        List<String> actions,
        boolean blocked,
        long accepted,
        long dropped,
        String lastButtonDropReason,
        Instant updatedAt) {
    public boolean online(Instant now, int seconds) {
        return revokedAt == null
                && lastSeenAt != null
                && lastSeenAt.isAfter(now.minusSeconds(seconds));
    }

    public boolean compatible() {
        return protocol != null
                && protocol == 1
                && firmware != null
                && firmware.matches("1\\.0\\.[0-9]+")
                && capabilities.contains("CONVEYOR");
    }

    public boolean timed() {
        return capabilities.contains("TIMED_CONVEYOR");
    }

    public boolean verifiedStart() {
        return timed() ? homeConfirmed && state == ConveyorState.READY && position == null && estimate == null
                       : position != null && (state == ConveyorState.READY || state == ConveyorState.ARRIVED);
    }

    public boolean ready(Instant now, int seconds) {
        return online(now, seconds)
                && serialConnected
                && arduinoDetected
                && compatible()
                && reportedSafe
                && verifiedStart()
                && activeCommand == null
                && !paused
                && !blocked
                && fault == null;
    }
}
