package com.restaurant.ordering.hardware.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.DeviceToken;
import com.restaurant.ordering.hardware.device.HardwareRepository;

import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

import javax.crypto.spec.SecretKeySpec;

@Component
public class DeviceTokens {
    private final JwtEncoder encoder;
    private final NimbusJwtDecoder decoder;
    private final HardwareRepository repository;
    private final HardwareProperties properties;
    private final Clock clock;

    public DeviceTokens(HardwareProperties properties, HardwareRepository repository, Clock clock) {
        this.properties = properties;
        this.repository = repository;
        this.clock = clock;
        byte[] key = properties.getJwtSecret().getBytes(StandardCharsets.UTF_8);
        encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        decoder =
                NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                        .macAlgorithm(MacAlgorithm.HS256)
                        .build();
        OAuth2TokenValidator<Jwt> audience =
                jwt ->
                        jwt.getAudience().equals(List.of("ordering-device"))
                                        && "hardware.v1".equals(jwt.getClaimAsString("scope"))
                                ? OAuth2TokenValidatorResult.success()
                                : OAuth2TokenValidatorResult.failure(
                                        new OAuth2Error("invalid_token"));
        decoder.setJwtValidator(
                new DelegatingOAuth2TokenValidator<>(
                        new JwtTimestampValidator(Duration.ZERO),
                        new JwtIssuerValidator("restaurant-hardware"),
                        audience));
    }

    public JwtDecoder decoder() {
        return decoder;
    }

    public DeviceAuthentication authenticate(Jwt jwt) {
        try {
            UUID id = UUID.fromString(jwt.getSubject());
            var device = repository.device(id, false);
            Number version = jwt.getClaim("credentialVersion");
            if (device.revokedAt() != null
                    || version == null
                    || version.longValue() != device.credentialVersion()
                    || jwt.getExpiresAt() == null
                    || !jwt.getExpiresAt().isAfter(clock.instant()))
                throw new BadCredentialsException("Device revoked or expired");
            return new DeviceAuthentication(id, jwt.getExpiresAt(), version.longValue());
        } catch (RuntimeException e) {
            throw new BadCredentialsException("Device unavailable or revoked");
        }
    }

    public DeviceToken issue(UUID device, long version) {
        Instant now = clock.instant(), expiry = now.plusSeconds(properties.getTokenSeconds());
        var claims =
                JwtClaimsSet.builder()
                        .issuer("restaurant-hardware")
                        .audience(List.of("ordering-device"))
                        .subject(device.toString())
                        .issuedAt(now)
                        .expiresAt(expiry)
                        .id(UUID.randomUUID().toString())
                        .claim("scope", "hardware.v1")
                        .claim("credentialVersion", version)
                        .build();
        String token =
                encoder.encode(
                                JwtEncoderParameters.from(
                                        JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                        .getTokenValue();
        return new DeviceToken("hardware.v1", token, expiry, List.of("hardware.v1"));
    }
}
