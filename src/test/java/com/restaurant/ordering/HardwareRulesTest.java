package com.restaurant.ordering;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.restaurant.ordering.common.api.Problems;
import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.command.CommandTransitions;
import com.restaurant.ordering.hardware.config.HardwareProperties;
import com.restaurant.ordering.hardware.contract.HardwareTypes.*;
import com.restaurant.ordering.hardware.device.*;
import com.restaurant.ordering.hardware.security.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.jwt.*;

import java.time.*;
import java.util.*;

class HardwareRulesTest {
    static final Instant NOW = Instant.now();

    static HardwareDevice device(
            UUID id,
            long version,
            Instant revoked,
            ConveyorState state,
            boolean safe,
            Integer position) {
        return new HardwareDevice(
                id,
                "test",
                revoked,
                version,
                NOW,
                UUID.randomUUID(),
                1,
                state,
                true,
                true,
                "1.0.0",
                1,
                safe,
                position,
                null,
                false,
                null,
                true,
                false,
                null,
                List.of("BUTTONS", "CONVEYOR"),
                List.of("MOVE_TO"),
                false,
                0,
                0,
                null,
                NOW);
    }

    @Test
    void acknowledgementIsNotArrivalAndLifecycleIsMonotonic() {
        var state =
                CommandTransitions.apply(
                        CommandState.DISPATCHED, Action.MOVE_TO_TABLE, EventKind.ACKNOWLEDGED);
        assertThat(state).isEqualTo(CommandState.ACKNOWLEDGED);
        state = CommandTransitions.apply(state, Action.MOVE_TO_TABLE, EventKind.MOVING);
        assertThat(state).isEqualTo(CommandState.MOVING);
        assertThat(CommandTransitions.apply(state, Action.MOVE_TO_TABLE, EventKind.ACKNOWLEDGED))
                .isEqualTo(CommandState.MOVING);
        assertThat(CommandTransitions.apply(state, Action.MOVE_TO_TABLE, EventKind.ARRIVED))
                .isEqualTo(CommandState.ARRIVED);
    }

    @ParameterizedTest
    @EnumSource(
            value = CommandState.class,
            names = {"ARRIVED", "SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED", "NEEDS_INSPECTION"})
    void terminalResultsNeverRegress(CommandState state) {
        for (EventKind event : EventKind.values())
            assertThat(CommandTransitions.apply(state, Action.MOVE_TO_TABLE, event))
                    .isEqualTo(state);
    }

    @Test
    void motorCannotCompleteBeforeDispatch() {
        for (var state : List.of(CommandState.QUEUED, CommandState.LEASED))
            assertThatThrownBy(
                            () ->
                                    CommandTransitions.apply(
                                            state, Action.MOVE_TO_TABLE, EventKind.ARRIVED))
                    .isInstanceOf(ApiException.class);
    }

    @Test
    void controlResultsCannotBecomeDeliveryArrival() {
        assertThat(
                        CommandTransitions.apply(
                                CommandState.DISPATCHED, Action.REQUEST_STATUS, EventKind.STATUS))
                .isEqualTo(CommandState.SUCCEEDED);
        assertThat(
                        CommandTransitions.apply(
                                CommandState.DISPATCHED, Action.REQUEST_STOP, EventKind.STOPPED))
                .isEqualTo(CommandState.SUCCEEDED);
        assertThatThrownBy(
                        () ->
                                CommandTransitions.apply(
                                        CommandState.DISPATCHED,
                                        Action.REQUEST_STATUS,
                                        EventKind.ARRIVED))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void readinessRequiresFreshStationaryVerifiedObservations() {
        UUID id = UUID.randomUUID();
        assertThat(device(id, 1, null, ConveyorState.READY, true, 1).ready(NOW, 15)).isTrue();
        assertThat(device(id, 1, null, ConveyorState.READY, false, 1).ready(NOW, 15)).isFalse();
        assertThat(device(id, 1, null, ConveyorState.READY, true, null).ready(NOW, 15)).isFalse();
        assertThat(device(id, 1, null, ConveyorState.MOVING, true, 1).ready(NOW, 15)).isFalse();
        assertThat(device(id, 1, NOW, ConveyorState.READY, true, 1).ready(NOW, 15)).isFalse();
        assertThat(device(id, 1, null, ConveyorState.READY, true, 1).ready(NOW.plusSeconds(16), 15))
                .isFalse();
    }

    @Test
    void deviceTokensHaveIndependentAudienceScopeAndImmediateVersionRevocation() {
        var props = new HardwareProperties();
        props.setJwtSecret("independent-device-unit-test-key-32-plus");
        var repository = mock(HardwareRepository.class);
        UUID id = UUID.randomUUID();
        when(repository.device(id, false))
                .thenReturn(device(id, 1, null, ConveyorState.READY, true, 1));
        var tokens = new DeviceTokens(props, repository, Clock.fixed(NOW, ZoneOffset.UTC));
        var issued = tokens.issue(id, 1);
        var jwt = tokens.decoder().decode(issued.accessToken());
        assertThat(jwt.getAudience()).containsExactly("ordering-device");
        assertThat(jwt.getClaimAsString("scope")).isEqualTo("hardware.v1");
        var authenticated = tokens.authenticate(jwt);
        assertThat(authenticated.getAuthorities())
                .extracting(a -> a.getAuthority())
                .containsExactly("SCOPE_hardware.v1");
        when(repository.device(id, false))
                .thenReturn(device(id, 2, null, ConveyorState.READY, true, 1));
        assertThatThrownBy(() -> tokens.authenticate(jwt))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void secretVerifiersAreNotPlaintextAndCompareSafely() {
        String a = HardwareSecrets.random(32), b = HardwareSecrets.random(32);
        assertThat(a).hasSize(64).isNotEqualTo(b);
        String verifier = HardwareSecrets.hash(a);
        assertThat(verifier).isNotEqualTo(a);
        assertThat(HardwareSecrets.matches(a, verifier)).isTrue();
        assertThat(HardwareSecrets.matches(b, verifier)).isFalse();
    }

    @Test
    void productionDeviceRequestsRequireTlsAndRejectUrlSecrets() throws Exception {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod");
        var filter =
                new DeviceRequestPolicy(
                        new Problems(
                                new ObjectMapper().findAndRegisterModules(),
                                TableTokenTest.properties()),
                        new HardwareRateLimiter(Clock.systemUTC()),
                        env,
                        new HardwareProperties());
        var request = new MockHttpServletRequest("GET", "/api/device/config");
        request.setServletPath("/api/device/config");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(426);
        assertThat(chain.getRequest()).isNull();
        request = new MockHttpServletRequest("GET", "/api/device/config");
        request.setServletPath("/api/device/config");
        request.setSecure(true);
        request.setParameter("access_token", "DO_NOT_REFLECT_THIS_SECRET");
        response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).doesNotContain("DO_NOT_REFLECT_THIS_SECRET");
    }

    @Test
    void rateLimitHasBoundedAttemptBudget() {
        var limiter = new HardwareRateLimiter(Clock.fixed(NOW, ZoneOffset.UTC));
        for (int i = 0; i < 10; i++) limiter.check("pairing:test", 10);
        assertThatThrownBy(() -> limiter.check("pairing:test", 10))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("rate limit");
    }

    @Test
    void productionStaffHardwareApiAlsoRequiresTls() throws Exception {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod");
        var filter =
                new com.restaurant.ordering.hardware.security.HardwareStaffTransportPolicy(
                        new Problems(
                                new ObjectMapper().findAndRegisterModules(),
                                TableTokenTest.properties()),
                        env);
        var request = new MockHttpServletRequest("POST", "/api/hardware/pairings");
        request.setServletPath("/api/hardware/pairings");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(426);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void expiredEphemeralEventIsDroppedAtOutboundBoundary() {
        var message =
                org.springframework.messaging.support.MessageBuilder.withPayload("button")
                        .setHeader(
                                com.restaurant.ordering.realtime.event.OutboundEvent.EXPIRY_HEADER,
                                Instant.now().minusSeconds(1))
                        .build();
        assertThat(
                        new com.restaurant.ordering.realtime.security.StompSessions()
                                .canDeliver(message))
                .isFalse();
    }

    @Test
    void publishedHardwareSchemaMatchesAllDtoFieldsAndEnums() throws Exception {
        var json = new ObjectMapper();
        try (var input = getClass().getResourceAsStream("/contracts/hardware.v1.schema.json")) {
            assertThat(input).isNotNull();
            var definitions = json.readTree(input).path("$defs");
            for (var type :
                    com.restaurant.ordering.hardware.contract.HardwareDtos.class
                            .getDeclaredClasses()) {
                if (!type.isRecord()) continue;
                var fields = new java.util.HashSet<String>();
                definitions
                        .path(type.getSimpleName())
                        .path("properties")
                        .fieldNames()
                        .forEachRemaining(fields::add);
                assertThat(fields)
                        .as(type.getSimpleName())
                        .containsExactlyInAnyOrderElementsOf(
                                java.util.Arrays.stream(type.getRecordComponents())
                                        .map(java.lang.reflect.RecordComponent::getName)
                                        .toList());
            }
            for (var type :
                    com.restaurant.ordering.hardware.contract.HardwareTypes.class
                            .getDeclaredClasses()) {
                if (!type.isEnum()) continue;
                var values = new java.util.ArrayList<String>();
                definitions
                        .path(type.getSimpleName())
                        .path("enum")
                        .forEach(value -> values.add(value.asText()));
                assertThat(values)
                        .as(type.getSimpleName())
                        .containsExactlyElementsOf(
                                java.util.Arrays.stream(type.getEnumConstants())
                                        .map(Object::toString)
                                        .toList());
            }
        }
    }
}
