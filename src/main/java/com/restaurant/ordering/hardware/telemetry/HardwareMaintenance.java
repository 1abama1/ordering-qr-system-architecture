package com.restaurant.ordering.hardware.telemetry;

import com.restaurant.ordering.hardware.command.CommandService;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.device.HardwareRepository;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.extern.slf4j.Slf4j;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.UUID;
import java.util.concurrent.atomic.*;

@Component
@Slf4j
public class HardwareMaintenance {
    private final HardwareRepository repository;
    private final CommandService commands;
    private final HardwareProperties properties;
    private final Clock clock;
    private final AtomicInteger online = new AtomicInteger(), bindings = new AtomicInteger();
    private final AtomicLong age = new AtomicLong();
    private final TransactionTemplate transaction;

    public HardwareMaintenance(
            HardwareRepository repository,
            CommandService commands,
            HardwareProperties properties,
            Clock clock,
            MeterRegistry metrics,
            PlatformTransactionManager manager) {
        this.repository = repository;
        this.commands = commands;
        this.properties = properties;
        this.clock = clock;
        transaction = new TransactionTemplate(manager);
        metrics.gauge("device_online_count", online);
        metrics.gauge("hardware_control_sessions_active", bindings);
        metrics.gauge("device_heartbeat_age", age);
    }

    @Scheduled(fixedDelay = 1000, scheduler = "hardwareScheduler")
    public void expire() {
        try {
            var devices =
                    repository
                            .sql()
                            .query(
                                    "SELECT DISTINCT device_id FROM hardware_commands WHERE status IN ('QUEUED','LEASED','DISPATCHED','ACKNOWLEDGED','MOVING') AND expires_at<=? LIMIT 200",
                                    (r, n) -> r.getObject(1, UUID.class),
                                    clock.instant());
            for (UUID device : devices) commands.expire(device);
            var current = repository.devices();
            online.set(
                    (int)
                            current.stream()
                                    .filter(
                                            d ->
                                                    d.online(
                                                            clock.instant(),
                                                            properties.getOfflineSeconds()))
                                    .count());
            age.set(
                    current.stream()
                            .filter(d -> d.lastSeenAt() != null && d.revokedAt() == null)
                            .mapToLong(
                                    d ->
                                            Math.max(
                                                    0,
                                                    Duration.between(
                                                                    d.lastSeenAt(), clock.instant())
                                                            .toSeconds()))
                            .max()
                            .orElse(0));
            bindings.set(
                    repository
                            .sql()
                            .queryForObject(
                                    "SELECT count(*) FROM hardware_control_sessions WHERE ended_at IS NULL AND expires_at>?",
                                    Integer.class,
                                    clock.instant()));
        } catch (RuntimeException e) {
            log.warn(
                    "Hardware maintenance could not complete; command state remains persistent, intake stays guarded",
                    e);
        }
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000, scheduler = "hardwareScheduler")
    public void retention() {
        transaction.executeWithoutResult(
                status -> {
                    var now = clock.instant();
                    repository
                            .sql()
                            .update(
                                    "DELETE FROM hardware_device_telemetry WHERE received_at<?",
                                    now.minus(
                                            Duration.ofDays(
                                                    properties.getTelemetryRetentionDays())));
                    repository
                            .sql()
                            .update(
                                    "DELETE FROM hardware_device_telemetry WHERE id IN (SELECT id FROM (SELECT id,row_number() OVER(PARTITION BY device_id ORDER BY received_at DESC,id DESC) AS position FROM hardware_device_telemetry) samples WHERE position>1000)");
                    repository
                            .sql()
                            .update(
                                    "DELETE FROM hardware_pairings WHERE expires_at<?",
                                    now.minus(Duration.ofDays(1)));
                    repository
                            .sql()
                            .update(
                                    "DELETE FROM hardware_control_sessions WHERE expires_at<?",
                                    now.minus(Duration.ofDays(7)));
                    repository
                            .sql()
                            .update(
                                    "DELETE FROM hardware_audit_log WHERE occurred_at<?",
                                    now.minus(Duration.ofDays(180)));
                });
    }
}
