package com.restaurant.ordering.hardware.security;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.HexFormat;

public final class HardwareSecrets {
    private static final SecureRandom RANDOM = new SecureRandom();

    private HardwareSecrets() {}

    public static String random(int bytes) {
        var raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }

    public static String hash(String secret) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static boolean matches(String secret, String verifier) {
        return verifier != null
                && MessageDigest.isEqual(
                        hash(secret).getBytes(StandardCharsets.US_ASCII),
                        verifier.getBytes(StandardCharsets.US_ASCII));
    }
}
