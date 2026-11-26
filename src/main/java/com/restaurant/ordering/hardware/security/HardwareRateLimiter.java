package com.restaurant.ordering.hardware.security;

import com.restaurant.ordering.common.exception.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.*;

@Component
public class HardwareRateLimiter {
    private final Clock clock;

    private record Window(long minute, int count) {}

    private final Map<String, Window> windows = new HashMap<>();

    public HardwareRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public synchronized void check(String key, int maximum) {
        long minute = clock.millis() / 60000;
        if (windows.size() >= 10000)
            windows.entrySet().removeIf(e -> e.getValue().minute() != minute);
        Window previous = windows.get(key);
        int count = previous == null || previous.minute() != minute ? 0 : previous.count();
        if (count >= maximum || previous == null && windows.size() >= 10000)
            throw new ApiException(
                    HttpStatus.TOO_MANY_REQUESTS,
                    "RATE_LIMITED",
                    "Hardware rate limit exceeded; retry later");
        windows.put(key, new Window(minute, count + 1));
    }
}
