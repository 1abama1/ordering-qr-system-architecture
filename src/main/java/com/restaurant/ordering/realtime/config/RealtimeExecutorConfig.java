package com.restaurant.ordering.realtime.config;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
@Configuration
public class RealtimeExecutorConfig {
    // One FIFO publisher preserves the committed order of the device input stream.
    @Bean public ThreadPoolTaskExecutor buttonExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(128);
        executor.setThreadNamePrefix("buttons-");
        return executor;
    }
    @Bean public ThreadPoolTaskExecutor realtimeExecutor() {
        var e = new ThreadPoolTaskExecutor(); e.setCorePoolSize(2); e.setMaxPoolSize(4); e.setQueueCapacity(256);
        e.setThreadNamePrefix("realtime-"); e.setWaitForTasksToCompleteOnShutdown(true); e.setAwaitTerminationSeconds(10); return e;
    }
}
