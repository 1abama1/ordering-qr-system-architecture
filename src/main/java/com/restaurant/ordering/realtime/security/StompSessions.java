package com.restaurant.ordering.realtime.security;

import com.restaurant.ordering.hardware.controlsession.HardwareSessionAccess;
import com.restaurant.ordering.hardware.device.HardwareSql;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.realtime.event.Events;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class StompSessions {
    private final ConcurrentHashMap<String, JwtAuthenticationToken> staff =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UUID> clients = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> subscriptions =
            new ConcurrentHashMap<>();

    @Autowired(required = false)
    private ObjectProvider<HardwareSessionAccess> hardware;

    public void register(String sessionId, JwtAuthenticationToken authentication) {
        if (sessionId == null) throw new IllegalArgumentException("STOMP session ID is required");
        staff.put(sessionId, authentication);
    }

    public void register(String sessionId, JwtAuthenticationToken authentication, UUID client) {
        register(sessionId, authentication);
        if (client != null) clients.put(sessionId, client);
    }

    public Optional<String> username(String session) {
        var authentication = staff.get(session);
        return authentication != null && StompSecurityInterceptor.valid(authentication)
                ? Optional.of(authentication.getName())
                : Optional.empty();
    }

    public Optional<String> findClient(String username, UUID client) {
        var candidates =
                clients.entrySet().stream()
                        .filter(
                                e ->
                                        e.getValue().equals(client)
                                                && username(e.getKey())
                                                        .filter(username::equals)
                                                        .isPresent())
                        .map(Map.Entry::getKey)
                        .toList();
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    public boolean matchesOwner(String session, UUID client, String owner) {
        return client.equals(clients.get(session)) && username(session).filter(owner::equals).isPresent();
    }

    public boolean matches(String session, UUID client, long staffId, HardwareSql sql) {
        if (!client.equals(clients.get(session))) return false;
        var name = username(session);
        if (name.isEmpty()) return false;
        return sql.queryForObject(
                        "SELECT count(*) FROM staff_users WHERE id=? AND username=? AND enabled AND role IN ('ADMIN','KITCHEN')",
                        Long.class,
                        staffId,
                        name.get())
                == 1;
    }

    public void subscribe(String session, String subscription, String destination) {
        if (session == null || subscription == null || destination == null) return;
        var values = subscriptions.computeIfAbsent(session, k -> new ConcurrentHashMap<>());
        if (values.size() < 16) values.put(subscription, destination);
    }

    public void unsubscribe(String session, String subscription) {
        var values = subscriptions.get(session);
        if (values != null && subscription != null) values.remove(subscription);
    }

    public boolean subscribed(String session, String destination) {
        var values = subscriptions.get(session);
        return values != null && values.containsValue(destination);
    }

    public void remove(String session) {
        staff.remove(session);
        clients.remove(session);
        subscriptions.remove(session);
    }

    public boolean canDeliver(Message<?> message) {
        if (message.getHeaders()
                                .get(
                                        com.restaurant.ordering.realtime.event.OutboundEvent
                                                .EXPIRY_HEADER)
                        instanceof java.time.Instant expiry
                && !expiry.isAfter(java.time.Instant.now())) return false;
        String sessionId = SimpMessageHeaderAccessor.getSessionId(message.getHeaders());
        var authentication = sessionId == null ? null : staff.get(sessionId);
        if (authentication != null && !StompSecurityInterceptor.valid(authentication)) return false;
        String destination = SimpMessageHeaderAccessor.getDestination(message.getHeaders());
        if (HardwareRealtime.STATUS.equals(destination)) return privileged(authentication);
        if (destination != null && destination.startsWith(HardwareRealtime.CONTROL)) {
            if (!privileged(authentication) || hardware == null) return false;
            try {
                var access = hardware.getIfAvailable();
                return access != null
                        && access.owns(
                                UUID.fromString(
                                        destination.substring(HardwareRealtime.CONTROL.length())),
                                sessionId,
                                authentication)
                        && subscribed(sessionId, destination);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        if (Events.KITCHEN.equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
            return authentication != null
                    && authentication.getAuthorities().stream()
                            .anyMatch(
                                    a ->
                                            a.getAuthority().equals("ROLE_ADMIN")
                                                    || a.getAuthority().equals("ROLE_KITCHEN"));
        }
        return true;
    }

    private boolean privileged(JwtAuthenticationToken authentication) {
        return authentication != null
                && StompSecurityInterceptor.valid(authentication)
                && authentication.getAuthorities().stream()
                        .anyMatch(
                                a ->
                                        a.getAuthority().equals("ROLE_ADMIN")
                                                || a.getAuthority().equals("ROLE_KITCHEN"));
    }

    @EventListener
    public void disconnected(SessionDisconnectEvent event) {
        remove(event.getSessionId());
    }
}
