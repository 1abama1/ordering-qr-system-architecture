package com.restaurant.ordering.realtime.publisher;

import com.restaurant.ordering.realtime.event.OutboundEvent;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.extern.slf4j.Slf4j;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.*;

import java.util.concurrent.Executor;

@Component
@Slf4j
public class RealtimePublisher {
    private final SimpMessagingTemplate messaging;
    private final Executor executor;
    private final Executor buttonExecutor;
    private final MeterRegistry metrics;

    public RealtimePublisher(
            SimpMessagingTemplate messaging,
            @Qualifier("realtimeExecutor") Executor executor,
            @Qualifier("buttonExecutor") Executor buttonExecutor,
            MeterRegistry metrics) {
        this.messaging = messaging;
        this.executor = executor;
        this.buttonExecutor = buttonExecutor;
        this.metrics = metrics;
        this.messaging.setSendTimeout(1000);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void afterCommit(OutboundEvent event) {
        var context = MDC.getCopyOfContextMap();
        try {
            long queued = System.nanoTime();
            var publisher = event.expiresAt() == null ? executor : buttonExecutor;
            publisher.execute(
                    () -> {
                        long started = System.nanoTime();
                        if (context != null) MDC.setContextMap(context);
                        try {
                            if (event.expiresAt() != null
                                    && !event.expiresAt().isAfter(java.time.Instant.now())) return;
                            if (event.expiresAt() == null)
                                messaging.convertAndSend(event.destination(), event.payload());
                            else {
                                var headers =
                                        org.springframework.messaging.simp.SimpMessageHeaderAccessor
                                                .create(
                                                        org.springframework.messaging.simp
                                                                .SimpMessageType.MESSAGE);
                                headers.setHeader(OutboundEvent.EXPIRY_HEADER, event.expiresAt());
                                headers.setLeaveMutable(true);
                                messaging.convertAndSend(
                                        event.destination(),
                                        event.payload(),
                                        headers.getMessageHeaders());
                            }
                            if (event.payload() instanceof com.restaurant.ordering.hardware.contract.HardwareDtos.HardwareEvent hardware
                                    && hardware.payload() instanceof com.restaurant.ordering.hardware.contract.HardwareDtos.InputPayload input)
                                log.debug("BTN id={} seq={} queueUs={} publishUs={}",
                                        hardware.eventId(), input.seq(), (started - queued) / 1000,
                                        (System.nanoTime() - started) / 1000);
                            metrics.counter("ordering.realtime.published").increment();
                        } catch (Exception e) {
                            failed(event, e);
                        } finally {
                            MDC.clear();
                        }
                    });
        } catch (RuntimeException e) {
            failed(event, e);
        }
    }

    private void failed(OutboundEvent event, Exception e) {
        metrics.counter("ordering.realtime.failed").increment();
        log.error(
                "WebSocket publication failed destination={}; clients must resync using REST",
                event.destination(),
                e);
    }
}
