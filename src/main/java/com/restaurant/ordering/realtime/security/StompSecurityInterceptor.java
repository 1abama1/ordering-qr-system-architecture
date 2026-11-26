package com.restaurant.ordering.realtime.security;

import com.restaurant.ordering.hardware.controlsession.HardwareSessionAccess;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;
import com.restaurant.ordering.realtime.event.Events;
import com.restaurant.ordering.security.service.StaffJwtAuthentication;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.*;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.messaging.support.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class StompSecurityInterceptor implements ChannelInterceptor {
    private final JwtDecoder decoder;
    private final StaffJwtAuthentication authentication;
    private final StompSessions sessions;

    @Autowired(required = false)
    private ObjectProvider<HardwareSessionAccess> hardware;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        var h = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (h == null || h.getCommand() == null) return message;
        if (h.getCommand() == StompCommand.CONNECT) {
            var authorization = h.getFirstNativeHeader("Authorization");
            if (authorization != null) {
                if (!authorization.startsWith("Bearer "))
                    throw new AccessDeniedException("Invalid authorization");
                try {
                    var principal =
                            (JwtAuthenticationToken)
                                    authentication.convert(
                                            decoder.decode(authorization.substring(7)));
                    var rawClient = h.getFirstNativeHeader("browserClientInstanceId");
                    UUID client = rawClient == null ? null : UUID.fromString(rawClient);
                    if (client != null
                            && (!client.toString().equals(rawClient)
                                    || client.equals(new UUID(0, 0))))
                        throw new IllegalArgumentException("Invalid browser instance ID");
                    h.setUser(principal);
                    sessions.register(h.getSessionId(), principal, client);
                } catch (Exception ex) {
                    throw new AccessDeniedException("Invalid or expired staff token");
                }
            }
            return message;
        }
        if (h.getUser() instanceof JwtAuthenticationToken jwt && !valid(jwt))
            throw new AccessDeniedException("Staff token expired; reconnect");
        if (h.getCommand() == StompCommand.SUBSCRIBE) {
            if (Events.MENU.equals(h.getDestination())) return message;
            if (Events.KITCHEN.equals(h.getDestination())
                    && h.getUser() instanceof JwtAuthenticationToken jwt
                    && jwt.getAuthorities().stream()
                            .anyMatch(
                                    a ->
                                            a.getAuthority().equals("ROLE_ADMIN")
                                                    || a.getAuthority().equals("ROLE_KITCHEN")))
                return message;
            if (h.getUser() instanceof JwtAuthenticationToken jwt
                    && valid(jwt)
                    && jwt.getAuthorities().stream()
                            .anyMatch(
                                    a ->
                                            a.getAuthority().equals("ROLE_ADMIN")
                                                    || a.getAuthority().equals("ROLE_KITCHEN"))) {
                if (HardwareRealtime.STATUS.equals(h.getDestination())) return message;
                if (h.getDestination() != null
                        && h.getDestination().startsWith(HardwareRealtime.CONTROL)
                        && hardware != null) {
                    try {
                        var id =
                                UUID.fromString(
                                        h.getDestination()
                                                .substring(HardwareRealtime.CONTROL.length()));
                        var access = hardware.getIfAvailable();
                        if ((HardwareRealtime.CONTROL + id).equals(h.getDestination())
                                && access != null
                                && access.owns(id, h.getSessionId(), jwt)) return message;
                    } catch (IllegalArgumentException ignored) {
                        /* malformed topic is denied */
                    }
                }
            }
            throw new AccessDeniedException("Subscription denied");
        }
        if (h.getCommand() == StompCommand.UNSUBSCRIBE) {
            sessions.unsubscribe(h.getSessionId(), h.getSubscriptionId());
            return message;
        }
        if (h.getCommand() == StompCommand.DISCONNECT) {
            sessions.remove(h.getSessionId());
            return message;
        }
        throw new AccessDeniedException("Client messages are not allowed");
    }

    public static boolean valid(JwtAuthenticationToken auth) {
        return auth.getToken().getExpiresAt() != null
                && auth.getToken().getExpiresAt().isAfter(Instant.now());
    }
}
