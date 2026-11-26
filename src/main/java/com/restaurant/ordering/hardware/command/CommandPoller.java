package com.restaurant.ordering.hardware.command;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareDtos.LeasedCommand;
import com.restaurant.ordering.hardware.security.*;

import jakarta.annotation.PreDestroy;

import org.springframework.http.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** A bounded async wait registry; PostgreSQL, not this map, owns command state. */
@Component
public class CommandPoller {
    private final CommandService commands;
    private final HardwareRateLimiter limits;
    private final Clock clock;
    private final Semaphore capacity;
    private final ConcurrentHashMap<UUID, Pending> pending = new ConcurrentHashMap<>();

    private record Pending(
            DeviceAuthentication authentication,
            DeferredResult<ResponseEntity<LeasedCommand>> response,
            Instant deadline,
            AtomicBoolean released,
            AtomicBoolean processing) {}

    public CommandPoller(
            CommandService commands,
            HardwareRateLimiter limits,
            HardwareProperties properties,
            Clock clock) {
        this.commands = commands;
        this.limits = limits;
        this.clock = clock;
        capacity = new Semaphore(properties.getMaxPendingPolls());
    }

    public DeferredResult<ResponseEntity<LeasedCommand>> next(
            DeviceAuthentication authentication, int seconds) {
        limits.check("poll:" + authentication.deviceId(), 600);
        if (!capacity.tryAcquire())
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Long-poll capacity reached");
        var result = new DeferredResult<ResponseEntity<LeasedCommand>>((seconds * 1000L) + 1000);
        var item =
                new Pending(
                        authentication,
                        result,
                        clock.instant().plusSeconds(seconds),
                        new AtomicBoolean(),
                        new AtomicBoolean());
        if (pending.putIfAbsent(authentication.deviceId(), item) != null) {
            capacity.release();
            throw ApiException.conflict(
                    "HARDWARE_COMMAND_CONFLICT",
                    "Only one outstanding long poll per device is allowed");
        }
        result.onCompletion(() -> release(item));
        result.onError(e -> release(item));
        result.onTimeout(
                () -> {
                    result.setResult(ResponseEntity.noContent().build());
                    release(item);
                });
        attempt(item);
        return result;
    }

    private void release(Pending item) {
        if (item.released().compareAndSet(false, true)) {
            pending.remove(item.authentication().deviceId(), item);
            capacity.release();
        }
    }

    private void attempt(Pending item) {
        if (item.released().get() || !item.processing().compareAndSet(false, true)) return;
        try {
            if (!item.authentication().expiresAt().isAfter(clock.instant()))
                throw new ApiException(
                        HttpStatus.UNAUTHORIZED,
                        "UNAUTHORIZED",
                        "Device token expired during wait");
            var command = commands.lease(item.authentication());
            if (command.isPresent()) {
                item.response().setResult(ResponseEntity.ok(command.get()));
                release(item);
            } else if (!item.deadline().isAfter(clock.instant())) {
                item.response().setResult(ResponseEntity.noContent().build());
                release(item);
            }
        } catch (RuntimeException failure) {
            item.response().setErrorResult(failure);
            release(item);
        } finally {
            item.processing().set(false);
        }
    }

    @Scheduled(fixedDelay = 250, scheduler = "hardwareScheduler")
    public void tick() {
        pending.values().forEach(this::attempt);
    }

    @PreDestroy
    public void shutdown() {
        pending.values()
                .forEach(
                        item -> {
                            item.response()
                                    .setErrorResult(
                                            new ApiException(
                                                    HttpStatus.SERVICE_UNAVAILABLE,
                                                    "DEVICE_OFFLINE",
                                                    "Backend is shutting down"));
                            release(item);
                        });
    }
}
