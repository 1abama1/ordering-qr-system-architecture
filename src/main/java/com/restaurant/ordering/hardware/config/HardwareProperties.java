package com.restaurant.ordering.hardware.config;

import jakarta.validation.constraints.*;

import lombok.Getter;
import lombok.Setter;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@ConfigurationProperties("app.hardware")
@Validated
@Getter
@Setter
public class HardwareProperties {
    @NotBlank
    @Size(min = 32, max = 256)
    private String jwtSecret;

    @Min(30)
    @Max(3600)
    private int tokenSeconds = 600;

    @Min(10)
    @Max(300)
    private int offlineSeconds = 15;

    @Min(30)
    @Max(600)
    private int pairingSeconds = 300;

    @Min(10)
    @Max(60)
    private int controlSeconds = 30;

    @Min(100)
    @Max(2000)
    private int buttonTtlMillis = 1500;

    @Min(1)
    @Max(256)
    private int maxPendingPolls = 64;

    @Min(1)
    @Max(365)
    private int telemetryRetentionDays = 7;

    @Min(1)
    @Max(100000)
    private int enrollPerMinute = 10;

    @Min(1)
    @Max(100000)
    private int authPerMinute = 30;

    @Min(1)
    @Max(100000)
    private int pairingPerMinute = 10;

    @Min(1)
    @Max(100000)
    private int commandPerMinute = 60;
}
