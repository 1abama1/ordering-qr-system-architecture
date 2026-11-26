package com.restaurant.ordering.realtime.event;

public record OutboundEvent(String destination, Object payload, java.time.Instant expiresAt) {
    public static final String EXPIRY_HEADER = "serverEventExpiresAt";

    public OutboundEvent(String destination, Object payload) {
        this(destination, payload, null);
    }
}
