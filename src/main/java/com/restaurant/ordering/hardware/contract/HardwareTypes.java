package com.restaurant.ordering.hardware.contract;

public final class HardwareTypes {
    private HardwareTypes() {}

    public static final String CONTRACT = "hardware.v1";

    public enum ConveyorState {
        DISCONNECTED,
        INITIALIZING,
        AWAITING_HOME,
        CALIBRATING,
        READY,
        MOVING,
        TIMED_DONE,
        ARRIVED,
        FAULT,
        E_STOP,
        NEEDS_INSPECTION
    }

    public enum Action {
        MOVE_TO_TABLE,
        REQUEST_STOP,
        REQUEST_STATUS;

        public String wire() {
            return switch (this) {
                case MOVE_TO_TABLE -> "MOVE_TO";
                case REQUEST_STOP -> "STOP";
                case REQUEST_STATUS -> "STATUS";
            };
        }
    }

    public enum CommandState {
        QUEUED,
        LEASED,
        DISPATCHED,
        ACKNOWLEDGED,
        MOVING,
        TIMED_DONE,
        ARRIVED,
        SUCCEEDED,
        FAILED,
        CANCELLED,
        EXPIRED,
        NEEDS_INSPECTION;

        public boolean active() {
            return this == QUEUED
                    || this == LEASED
                    || this == DISPATCHED
                    || this == ACKNOWLEDGED
                    || this == MOVING;
        }

        public boolean possiblySent() {
            return this == LEASED || this == DISPATCHED || this == ACKNOWLEDGED || this == MOVING;
        }
    }

    public enum DeliveryState {
        QUEUED,
        DISPATCHED,
        MOVING,
        TIMED_DONE,
        ARRIVED,
        PICKED_UP,
        FAILED,
        CANCELLED,
        NEEDS_INSPECTION
    }

    public enum Button {
        UP,
        DOWN,
        LEFT,
        RIGHT,
        YES,
        NO
    }

    public enum Edge {
        PRESS,
        RELEASE
    }

    public enum EventKind {
        RECEIVED,
        SENT,
        ACKNOWLEDGED,
        MOVING,
        TIMED_DONE,
        ARRIVED,
        FAULT,
        NEEDS_INSPECTION,
        REJECTED,
        STATUS,
        STOPPED
    }
}
