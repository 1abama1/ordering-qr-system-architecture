package com.restaurant.ordering.hardware.config;

import com.restaurant.ordering.common.config.AppProperties;

import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Clock;

@Configuration
@EnableScheduling
public class HardwareConfig {
    @Bean
    public Clock hardwareClock() {
        return Clock.systemUTC();
    }

    @Bean
    public ThreadPoolTaskScheduler hardwareScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("hardware-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(3);
        return scheduler;
    }

    @Bean
    public Object independentHardwareKey(HardwareProperties hardware, AppProperties staff) {
        if (hardware.getJwtSecret().equals(staff.jwtSecret())
                || hardware.getJwtSecret().equals(staff.qrSecret()))
            throw new IllegalStateException(
                    "Device JWT key must be independent from staff and QR keys");
        return new Object();
    }
}
