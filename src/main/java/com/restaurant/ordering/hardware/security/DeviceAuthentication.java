package com.restaurant.ordering.hardware.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.time.Instant;
import java.util.*;

public final class DeviceAuthentication extends AbstractAuthenticationToken {
    private final UUID deviceId;
    private final Instant expiresAt;
    private final long credentialVersion;

    public DeviceAuthentication(UUID deviceId, Instant expiresAt, long credentialVersion) {
        super(List.of(new SimpleGrantedAuthority("SCOPE_hardware.v1")));
        this.deviceId = deviceId;
        this.expiresAt = expiresAt;
        this.credentialVersion = credentialVersion;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public UUID getPrincipal() {
        return deviceId;
    }

    public UUID deviceId() {
        return deviceId;
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    public long credentialVersion() {
        return credentialVersion;
    }
}
