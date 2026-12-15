package com.restaurant.ordering;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.*;
import com.restaurant.ordering.category.entity.Category;
import com.restaurant.ordering.category.repository.CategoryRepository;
import com.restaurant.ordering.hardware.command.CommandService;
import com.restaurant.ordering.hardware.enrollment.EnrollmentService;
import com.restaurant.ordering.menu.entity.MenuItem;
import com.restaurant.ordering.menu.repository.MenuItemRepository;
import com.restaurant.ordering.order.dto.CreateOrderRequest;
import com.restaurant.ordering.order.entity.OrderStatus;
import com.restaurant.ordering.order.service.OrderService;
import com.restaurant.ordering.security.dto.AuthDtos;
import com.restaurant.ordering.security.entity.StaffUser;
import com.restaurant.ordering.security.service.AuthService;
import com.restaurant.ordering.table.qr.TableTokenService;
import com.restaurant.ordering.table.repository.RestaurantTableRepository;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.*;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HardwareIT {
    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry r) {
        TestDatabase.configure(r, "ordering_hardware");
        r.add("app.jwt-secret", () -> "hardware-it-staff-signing-secret-over-32-bytes");
        r.add("app.qr-secret", () -> "hardware-it-qr-signing-secret-over-32-bytes");
        r.add("BOOTSTRAP_ADMIN_USERNAME", () -> "hw-admin");
        r.add("BOOTSTRAP_ADMIN_PASSWORD", () -> "Hardware-Admin-Password");
        for (String key :
                List.of(
                        "enroll-per-minute",
                        "auth-per-minute",
                        "pairing-per-minute",
                        "command-per-minute")) r.add("app.hardware." + key, () -> 10000);
        r.add("app.order-rate-limit", () -> 10000);
        r.add("app.qr-rate-limit", () -> 10000);
    }

    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper mapper;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired CategoryRepository categories;
    @Autowired MenuItemRepository menu;
    @Autowired RestaurantTableRepository tables;
    @Autowired TableTokenService qr;
    @Autowired OrderService orders;
    @Autowired EnrollmentService enrollment;
    @Autowired CommandService commands;
    @Autowired JwtEncoder encoder;
    @LocalServerPort int port;

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("stompHeartbeatScheduler")
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler;

    String admin, kitchen;
    Gateway gateway;
    MenuItem item;
    boolean retain;
    static Gateway persistedGateway;
    static UUID persistedCommand;

    record Gateway(UUID id, String secret, String token, UUID epoch, String pairingCode) {}

    @BeforeAll
    void accounts() {
        admin = login("hw-admin", "Hardware-Admin-Password");
        if (jdbc.queryForObject(
                        "SELECT count(*) FROM staff_users WHERE username='hw-cook'", Integer.class)
                == 0)
            auth.create(
                    new AuthDtos.CreateStaff(
                            "hw-cook", "Hardware-Cook-Password", StaffUser.Role.KITCHEN));
        kitchen = login("hw-cook", "Hardware-Cook-Password");
    }

    @BeforeEach
    void fixture() {
        retain = false;
        gateway = provision();
        var category = categories.saveAndFlush(new Category("HW " + UUID.randomUUID(), 0));
        item =
                menu.saveAndFlush(
                        new MenuItem(
                                "HW dish",
                                "",
                                new BigDecimal("120.00"),
                                null,
                                category,
                                true,
                                true));
        heartbeat(gateway, Map.of("paused", true));
        configure(gateway);
        heartbeat(gateway, Map.of());
    }

    @AfterEach
    void cleanup() {
        if (!retain && gateway != null) enrollment.revoke(gateway.id(), "hw-admin");
    }

    String login(String user, String password) {
        var result =
                call(
                        HttpMethod.POST,
                        "/api/staff/auth/login",
                        Map.of("username", user, "password", password),
                        null);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        return result.getBody().path("accessToken").asText();
    }

    ResponseEntity<JsonNode> call(HttpMethod method, String path, Object body, String token) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    Gateway provision() {
        var pairing =
                call(
                        HttpMethod.POST,
                        "/api/hardware/pairings",
                        Map.of("name", "IT Gateway " + UUID.randomUUID()),
                        admin);
        assertThat(pairing.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String code = pairing.getBody().path("pairingCode").asText();
        var response =
                call(
                        HttpMethod.POST,
                        "/api/device/enroll",
                        Map.of("contract", "hardware.v1", "pairingCode", code),
                        null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID id = UUID.fromString(response.getBody().path("deviceId").asText());
        String secret = response.getBody().path("deviceSecret").asText();
        return new Gateway(id, secret, token(id, secret), UUID.randomUUID(), code);
    }

    String token(UUID id, String secret) {
        var response =
                call(
                        HttpMethod.POST,
                        "/api/device/auth/token",
                        Map.of("contract", "hardware.v1", "deviceId", id, "deviceSecret", secret),
                        null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().path("accessToken").asText();
    }

    void heartbeat(Gateway g, Map<String, Object> changes) {
        var body = new HashMap<String, Object>();
        body.put("contract", "hardware.v1");
        body.put("deviceId", g.id());
        body.put("sessionId", g.epoch());
        body.put("state", "READY");
        body.put("paused", false);
        body.put("simulation", false);
        body.put("serialConnected", true);
        body.put("arduinoDetected", true);
        body.put("firmwareVersion", "1.0.0");
        body.put("protocolVersion", 1);
        body.put("safe", true);
        body.put("currentPosition", 1);
        body.put("buttonControllerOnline", true);
        body.put("capabilities", List.of("BUTTONS", "CONVEYOR"));
        body.put("supportedActions", List.of("MOVE_TO"));
        body.putAll(changes);
        assertThat(call(HttpMethod.POST, "/api/device/heartbeat", body, g.token()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    void configure(Gateway g) {
        int[] map = {4, 1, 6, 2, 3, 5};
        var mappings = new ArrayList<Map<String, Integer>>();
        for (int i = 0; i < 6; i++) mappings.add(Map.of("tableNumber", i + 1, "station", map[i]));
        assertThat(
                        call(
                                        HttpMethod.PUT,
                                        "/api/hardware/devices/" + g.id() + "/mappings",
                                        Map.of("mappings", mappings),
                                        admin)
                                .getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    long order(boolean completed) {
        var table = tables.findByNumber(1).orElseThrow();
        var response =
                orders.create(
                                new CreateOrderRequest(
                                        1,
                                        qr.issue(table),
                                        List.of(new CreateOrderRequest.Item(item.getId(), 1))),
                                UUID.randomUUID().toString())
                        .order();
        if (completed) orders.status(response.id(), OrderStatus.COMPLETED);
        return response.id();
    }

    Map<String, Object> move(long order, UUID key) {
        return Map.of(
                "orderId",
                order,
                "action",
                "MOVE_TO_TABLE",
                "idempotencyKey",
                key,
                "deviceId",
                gateway.id());
    }

    UUID create(long order) {
        var response =
                call(
                        HttpMethod.POST,
                        "/api/hardware/commands",
                        move(order, UUID.randomUUID()),
                        kitchen);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().path("commandId").asText());
    }

    JsonNode lease() {
        var response =
                call(
                        HttpMethod.GET,
                        "/api/device/commands/next?waitSeconds=0",
                        null,
                        gateway.token());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    ResponseEntity<JsonNode> ack(UUID id, String fence) {
        return call(
                HttpMethod.POST,
                "/api/device/commands/" + id + "/ack",
                Map.of("contract", "hardware.v1", "leaseToken", fence, "version", 1),
                gateway.token());
    }

    Map<String, Object> eventBody(UUID command, UUID event, String kind) {
        return Map.of(
                "contract",
                "hardware.v1",
                "eventId",
                event,
                "commandId",
                command,
                "version",
                1,
                "kind",
                kind,
                "occurredAt",
                Instant.now().toString());
    }

    void event(UUID command, String kind) {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/commands/" + command + "/events",
                                        eventBody(command, UUID.randomUUID(), kind),
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    String state(UUID command) {
        return call(HttpMethod.GET, "/api/hardware/commands/" + command, null, kitchen)
                .getBody()
                .path("status")
                .asText();
    }

    UUID bind(Socket socket, String staff) {
        var response =
                call(
                        HttpMethod.POST,
                        "/api/hardware/control-sessions",
                        Map.of(
                                "deviceId",
                                gateway.id(),
                                "browserClientInstanceId",
                                socket.instance),
                        staff);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(response.getBody().path("controlSessionId").asText());
    }

    Map<String, Object> button(UUID control, long seq, String button, String edge) {
        Instant now = Instant.now();
        var body = new HashMap<String, Object>();
        body.put("contract", "hardware.v1");
        body.put("eventId", UUID.randomUUID());
        body.put("deviceId", gateway.id());
        body.put("sessionId", gateway.epoch());
        body.put("seq", seq);
        body.put("button", button);
        body.put("edge", edge);
        body.put("occurredAt", now.toString());
        body.put("expiresAt", now.plusMillis(1500).toString());
        body.put("browserSessionId", control);
        body.put("simulation", false);
        return body;
    }

    @Test
    @org.junit.jupiter.api.Order(1)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void dispatchedCommandSurvivesApplicationContextRestart() {
        long order = order(true);
        persistedCommand = create(order);
        var lease = lease();
        assertThat(ack(persistedCommand, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        persistedGateway = gateway;
        retain = true;
    }

    @Test
    @org.junit.jupiter.api.Order(2)
    void restartReadsPersistentCommandWithoutReissuingMotor() {
        heartbeat(
                persistedGateway,
                Map.of("state", "MOVING", "safe", false, "activeCommandId", persistedCommand));
        assertThat(state(persistedCommand)).isIn("DISPATCHED", "NEEDS_INSPECTION");
        assertThat(
                        call(
                                        HttpMethod.GET,
                                        "/api/device/commands/next?waitSeconds=0",
                                        null,
                                        persistedGateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT attempt FROM hardware_commands WHERE id=?",
                                Integer.class,
                                persistedCommand))
                .isEqualTo(1);
        enrollment.revoke(persistedGateway.id(), "hw-admin");
    }

    @Test
    void enrollmentStoresVerifierAndPairingIsSingleUse() {
        String stored =
                jdbc.queryForObject(
                        "SELECT verifier FROM hardware_device_credentials WHERE device_id=?",
                        String.class,
                        gateway.id());
        assertThat(stored).hasSize(64).isNotEqualTo(gateway.secret());
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/enroll",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "pairingCode",
                                                gateway.pairingCode()),
                                        null)
                                .getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(
                        call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, admin)
                                .getBody()
                                .toString())
                .doesNotContain(gateway.secret())
                .doesNotContain("verifier")
                .doesNotContain("deviceSecret");
    }

    @Test
    void expiredPairingIsRejected() {
        var p =
                call(HttpMethod.POST, "/api/hardware/pairings", Map.of("name", "Expired"), admin)
                        .getBody();
        jdbc.update(
                "UPDATE hardware_pairings SET created_at=now()-interval '10 minutes',expires_at=now()-interval '1 minute' WHERE id=?",
                UUID.fromString(p.path("pairingId").asText()));
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/enroll",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "pairingCode",
                                                p.path("pairingCode").asText()),
                                        null)
                                .getStatusCode())
                .isEqualTo(HttpStatus.GONE);
    }

    @Test
    void staffGuestAndMachineCredentialsAreIsolated() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/pairings",
                                        Map.of("name", "Denied"),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(true), UUID.randomUUID()),
                                        null)
                                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(call(HttpMethod.GET, "/api/device/config", null, admin).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(
                        call(HttpMethod.GET, "/api/hardware/devices", null, gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void deviceCannotSpoofBodyIdentity() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/telemetry",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "deviceId",
                                                UUID.randomUUID(),
                                                "state",
                                                "READY",
                                                "simulation",
                                                false),
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void revocationBlocksExistingTokenAndSecret() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/devices/" + gateway.id() + "/revoke",
                                        null,
                                        admin)
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(
                        call(HttpMethod.GET, "/api/device/config", null, gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/auth/token",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "deviceId",
                                                gateway.id(),
                                                "deviceSecret",
                                                gateway.secret()),
                                        null)
                                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rotationInvalidatesPreviousCredentials() {
        heartbeat(gateway, Map.of("paused", true));
        var p =
                call(
                        HttpMethod.POST,
                        "/api/hardware/pairings",
                        Map.of("name", "Rotate", "deviceId", gateway.id()),
                        admin);
        assertThat(p.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var response =
                call(
                        HttpMethod.POST,
                        "/api/device/enroll",
                        Map.of(
                                "contract",
                                "hardware.v1",
                                "pairingCode",
                                p.getBody().path("pairingCode").asText()),
                        null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("deviceId").asText()).isEqualTo(gateway.id().toString());
        assertThat(response.getBody().path("deviceSecret").asText()).isNotEqualTo(gateway.secret());
        assertThat(
                        call(HttpMethod.GET, "/api/device/config", null, gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        String fresh = token(gateway.id(), response.getBody().path("deviceSecret").asText());
        assertThat(call(HttpMethod.GET, "/api/device/config", null, fresh).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @Test
    void completedOrderAndAuthoritativeMappingAreRequired() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(false), UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("DELIVERY_NOT_ALLOWED");
        var body = new HashMap<>(move(order(true), UUID.randomUUID()));
        body.put("targetStation", 6);
        assertThat(call(HttpMethod.POST, "/api/hardware/commands", body, kitchen).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        UUID id = create(order(true));
        assertThat(lease().path("targetStation").asInt()).isEqualTo(4);
        assertThat(state(id)).isEqualTo("LEASED");
    }

    @Test
    void missingOrderAndInactiveTableAreRejected() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(Long.MAX_VALUE, UUID.randomUUID()),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void offlineAndDisconnectedHardwareCannotReceiveMotion() {
        long order = order(true);
        jdbc.update(
                "UPDATE hardware_devices SET last_seen_at=now()-interval '1 minute' WHERE id=?",
                gateway.id());
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order, UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("DEVICE_OFFLINE");
        heartbeat(
                gateway, Map.of("serialConnected", false, "arduinoDetected", false, "safe", false));
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order, UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("DEVICE_NOT_READY");
    }

    @Test
    void incompatibleFirmwareIsVisibleAndBlocksMotion() {
        heartbeat(gateway, Map.of("firmwareVersion", "2.0.0"));
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(true), UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("INVALID_DEVICE_PROTOCOL");
        assertThat(
                        call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen)
                                .getBody()
                                .path("firmwareCompatible")
                                .asBoolean())
                .isFalse();
    }

    @Test
    void abbreviatedLegacyHeartbeatIsOnlineButNotReady() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/heartbeat",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "deviceId",
                                                gateway.id(),
                                                "sessionId",
                                                gateway.epoch(),
                                                "state",
                                                "READY",
                                                "paused",
                                                false,
                                                "simulation",
                                                false),
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        var view =
                call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen)
                        .getBody();
        assertThat(view.path("connectionStatus").asText()).isEqualTo("ONLINE");
        assertThat(view.path("safeToAcceptCommands").asBoolean()).isFalse();
    }

    @Test
    void idempotencyAndConcurrentCreationProduceOneCommand() throws Exception {
        long order = order(true);
        UUID key = UUID.randomUUID();
        var body = move(order, key);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var calls = new ArrayList<Future<ResponseEntity<JsonNode>>>();
            for (int i = 0; i < 6; i++)
                calls.add(
                        pool.submit(
                                () ->
                                        call(
                                                HttpMethod.POST,
                                                "/api/hardware/commands",
                                                body,
                                                kitchen)));
            var ids = new HashSet<String>();
            for (var f : calls) {
                var r = f.get(10, TimeUnit.SECONDS);
                assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                ids.add(r.getBody().path("commandId").asText());
            }
            assertThat(ids).hasSize(1);
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM hardware_commands WHERE idempotency_key=?",
                                Integer.class,
                                key))
                .isEqualTo(1);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(true), key),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void conflictingMovesForSameDeviceAreRejected() {
        create(order(true));
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(true), UUID.randomUUID()),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void concurrentPollingLeasesOnlyOnce() throws Exception {
        UUID id = create(order(true));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<Future<ResponseEntity<JsonNode>>>();
            for (int i = 0; i < 4; i++)
                tasks.add(
                        pool.submit(
                                () ->
                                        call(
                                                HttpMethod.GET,
                                                "/api/device/commands/next?waitSeconds=0",
                                                null,
                                                gateway.token())));
            int delivered = 0;
            for (var task : tasks) {
                var r = task.get(10, TimeUnit.SECONDS);
                if (r.getStatusCode() == HttpStatus.OK) {
                    delivered++;
                    assertThat(r.getBody().path("commandId").asText()).isEqualTo(id.toString());
                } else
                    assertThat(r.getStatusCode()).isIn(HttpStatus.NO_CONTENT, HttpStatus.CONFLICT);
            }
            assertThat(delivered).isEqualTo(1);
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT attempt FROM hardware_commands WHERE id=?",
                                Integer.class,
                                id))
                .isEqualTo(1);
    }

    @Test
    void leaseFenceAndDeviceOwnershipAreEnforced() {
        UUID id = create(order(true));
        var lease = lease();
        assertThat(ack(id, "incorrect-fence").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var other = provision();
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/commands/" + id + "/ack",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "version",
                                                1,
                                                "leaseToken",
                                                lease.path("leaseToken").asText()),
                                        other.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(ack(id, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(ack(id, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void successfulDeliveryDoesNotChangeKitchenStatusOrImplyPickup() {
        long order = order(true);
        UUID id = create(order);
        var lease = lease();
        assertThat(ack(id, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        event(id, "ACKNOWLEDGED");
        assertThat(state(id)).isEqualTo("ACKNOWLEDGED");
        event(id, "MOVING");
        event(id, "ARRIVED");
        var delivery =
                call(HttpMethod.GET, "/api/hardware/deliveries?orderId=" + order, null, kitchen)
                        .getBody()
                        .get(0);
        assertThat(delivery.path("state").asText()).isEqualTo("ARRIVED");
        assertThat(delivery.path("pickedUpAt").isNull()).isTrue();
        assertThat(orders.get(order).status()).isEqualTo(OrderStatus.COMPLETED);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/deliveries/"
                                                + delivery.path("deliveryId").asText()
                                                + "/pickup",
                                        Map.of("confirmed", true),
                                        kitchen)
                                .getBody()
                                .path("state")
                                .asText())
                .isEqualTo("PICKED_UP");
    }

    @Test
    void duplicateResultEventsAreIdempotent() {
        UUID id = create(order(true));
        var lease = lease();
        ack(id, lease.path("leaseToken").asText());
        UUID event = UUID.randomUUID();
        var body = eventBody(id, event, "ACKNOWLEDGED");
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/commands/" + id + "/events",
                                        body,
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/commands/" + id + "/events",
                                        body,
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM hardware_command_events WHERE event_id=?",
                                Integer.class,
                                event))
                .isEqualTo(1);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/commands/" + id + "/events",
                                        eventBody(id, event, "MOVING"),
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void sensorFaultAndLateArrivalDoNotCreateFalseSuccess() {
        long order = order(true);
        UUID id = create(order);
        var lease = lease();
        ack(id, lease.path("leaseToken").asText());
        event(id, "ACKNOWLEDGED");
        event(id, "FAULT");
        assertThat(state(id)).isEqualTo("NEEDS_INSPECTION");
        event(id, "ARRIVED");
        assertThat(state(id)).isEqualTo("NEEDS_INSPECTION");
        assertThat(
                        call(
                                        HttpMethod.GET,
                                        "/api/hardware/deliveries?orderId=" + order,
                                        null,
                                        kitchen)
                                .getBody()
                                .get(0)
                                .path("state")
                                .asText())
                .isEqualTo("NEEDS_INSPECTION");
    }

    @Test
    void expiredDispatchAndLateAckRequireInspection() {
        UUID id = create(order(true));
        var lease = lease();
        ack(id, lease.path("leaseToken").asText());
        jdbc.update(
                "UPDATE hardware_commands SET created_at=now()-interval '2 minutes',issued_at=now()-interval '1 minute',expires_at=now()-interval '1 second' WHERE id=?",
                id);
        commands.expire(gateway.id());
        assertThat(state(id)).isEqualTo("NEEDS_INSPECTION");
        assertThat(ack(id, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(
                        call(
                                        HttpMethod.GET,
                                        "/api/device/commands/next?waitSeconds=0",
                                        null,
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void serialEpochChangeFencesAnOldLease() {
        UUID id = create(order(true));
        var lease = lease();
        heartbeat(gateway, Map.of("sessionId", UUID.randomUUID()));
        assertThat(state(id)).isEqualTo("NEEDS_INSPECTION");
        assertThat(ack(id, lease.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void onlyUnleasedCommandsCanBeCancelled() {
        UUID id = create(order(true));
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands/" + id + "/cancel",
                                        null,
                                        kitchen)
                                .getBody()
                                .path("status")
                                .asText())
                .isEqualTo("CANCELLED");
        id = create(order(true));
        lease();
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands/" + id + "/cancel",
                                        null,
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void rawSerialCommandsAndSimulationTelemetryAreRejected() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        Map.of(
                                                "action",
                                                "RAW_SERIAL",
                                                "raw",
                                                "MOTOR_ON",
                                                "idempotencyKey",
                                                UUID.randomUUID()),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/device/telemetry",
                                        Map.of(
                                                "contract",
                                                "hardware.v1",
                                                "deviceId",
                                                gateway.id(),
                                                "state",
                                                "READY",
                                                "simulation",
                                                true),
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void browserBindingRequiresActualAuthenticatedWebsocket() {
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/control-sessions",
                                        Map.of(
                                                "deviceId",
                                                gateway.id(),
                                                "browserClientInstanceId",
                                                UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("CONTROL_SESSION_EXPIRED");
    }

    @Test
    void controllerCanBeBoundToOnlyOneBrowserAndForeignLeaseIsForbidden() throws Exception {
        try (var first = new Socket(kitchen, UUID.randomUUID());
                var second = new Socket(admin, UUID.randomUUID())) {
            UUID id = bind(first, kitchen);
            var response =
                    call(
                            HttpMethod.POST,
                            "/api/hardware/control-sessions",
                            Map.of(
                                    "deviceId",
                                    gateway.id(),
                                    "browserClientInstanceId",
                                    second.instance),
                            admin);
            assertThat(response.getBody().path("code").asText()).isEqualTo("CONTROL_SESSION_BUSY");
            assertThat(
                            call(
                                            HttpMethod.GET,
                                            "/api/hardware/control-sessions/" + id,
                                            null,
                                            admin)
                                    .getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(
                            call(
                                            HttpMethod.PUT,
                                            "/api/hardware/control-sessions/" + id + "/lease",
                                            null,
                                            admin)
                                    .getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void physicalButtonsGoOnlyToExactBoundSessionAndDuplicatesDrop() throws Exception {
        var observation = new HashMap<String, Object>();
        observation.put("state", "E_STOP");
        observation.put("currentPosition", null);
        observation.put("capabilities", List.of("BUTTONS"));
        observation.put("supportedActions", List.of());
        observation.put("faultCode", "E_STOP");
        observation.put("paused", true);
        observation.put("safe", false);
        heartbeat(gateway, observation);
        try (var bound = new Socket(kitchen, UUID.randomUUID());
                var other = new Socket(kitchen, UUID.randomUUID())) {
            UUID id = bind(bound, kitchen);
            bound.subscribe("/topic/hardware/control/" + id);
            other.subscribe("/topic/menu/updates");
            var body = button(id, 1, "UP", "PRESS");
            assertThat(
                            call(
                                            HttpMethod.POST,
                                            "/api/device/buttons/events",
                                            body,
                                            gateway.token())
                                    .getStatusCode())
                    .isEqualTo(HttpStatus.NO_CONTENT);
            var received = bound.events.poll(3, TimeUnit.SECONDS);
            assertThat(received).isNotNull();
            assertThat(received.path("payload").path("button").asText()).isEqualTo("UP");
            call(HttpMethod.POST, "/api/device/buttons/events", body, gateway.token());
            assertThat(bound.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
            assertThat(other.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(id, 2, "YES", "PRESS"),
                    gateway.token());
            assertThat(
                            bound.events
                                    .poll(2, TimeUnit.SECONDS)
                                    .path("payload")
                                    .path("button")
                                    .asText())
                    .isEqualTo("YES");
        }
    }

    @Test
    void foreignControlSubscriptionIsDeniedEvenForSameStaffUser() throws Exception {
        try (var bound = new Socket(kitchen, UUID.randomUUID());
                var other = new Socket(kitchen, UUID.randomUUID())) {
            UUID id = bind(bound, kitchen);
            bound.subscribe("/topic/hardware/control/" + id);
            assertThatThrownBy(() -> other.subscribe("/topic/hardware/control/" + id))
                    .isInstanceOf(Exception.class);
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(id, 1, "YES", "PRESS"),
                    gateway.token());
            assertThat(bound.events.poll(2, TimeUnit.SECONDS)).isNotNull();
            assertThat(other.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
        }
    }

    @Test
    void staleUnboundAndClosedBrowserInputsAreNotReplayed() throws Exception {
        var unbound = button(null, 1, "UP", "PRESS");
        assertThat(call(HttpMethod.POST, "/api/device/buttons/events", unbound, gateway.token())
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        var dropped = call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen)
                .getBody();
        assertThat(dropped.path("lastButtonDropReason").asText()).isEqualTo("unbound");
        assertThat(dropped.path("buttonAccepted").asLong()).isZero();
        assertThat(dropped.path("buttonDropped").asLong()).isEqualTo(1);
        UUID old;
        try (var socket = new Socket(kitchen, UUID.randomUUID())) {
            old = bind(socket, kitchen);
            socket.subscribe("/topic/hardware/control/" + old);
            var stale = button(old, 2, "YES", "PRESS");
            stale.put("occurredAt", Instant.now().minusSeconds(4).toString());
            stale.put("expiresAt", Instant.now().minusSeconds(3).toString());
            call(HttpMethod.POST, "/api/device/buttons/events", stale, gateway.token());
            assertThat(call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen)
                    .getBody().path("lastButtonDropReason").asText()).isEqualTo("expired");
            assertThat(socket.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
        }
        try (var fresh = new Socket(kitchen, UUID.randomUUID())) {
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () ->
                                    call(
                                                            HttpMethod.PUT,
                                                            "/api/hardware/control-sessions/"
                                                                    + old
                                                                    + "/lease",
                                                            null,
                                                            kitchen)
                                                    .getStatusCode()
                                            == HttpStatus.CONFLICT);
            UUID id = bind(fresh, kitchen);
            fresh.subscribe("/topic/hardware/control/" + id);
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(old, 3, "NO", "PRESS"),
                    gateway.token());
            assertThat(call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen)
                    .getBody().path("lastButtonDropReason").asText()).isEqualTo("binding_mismatch");
            assertThat(fresh.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
        }
    }

    @Test
    void clientStompSendRemainsForbidden() throws Exception {
        try (var socket = new Socket(kitchen, UUID.randomUUID())) {
            socket.session.send("/topic/hardware/status", Map.of("action", "MOVE_TO"));
            await().atMost(Duration.ofSeconds(4))
                    .until(() -> socket.error.get() != null || !socket.session.isConnected());
        }
    }

    @Test
    void expiredStaffJwtStopsBoundInputAndLeaseRenewal() throws Exception {
        Instant now = Instant.now();
        var claims =
                JwtClaimsSet.builder()
                        .issuer("restaurant-ordering")
                        .audience(List.of("ordering-staff"))
                        .subject("hw-cook")
                        .issuedAt(now)
                        .expiresAt(now.plusSeconds(2))
                        .build();
        String shortToken =
                encoder.encode(
                                JwtEncoderParameters.from(
                                        JwsHeader.with(
                                                        org.springframework.security.oauth2.jose.jws
                                                                .MacAlgorithm.HS256)
                                                .build(),
                                        claims))
                        .getTokenValue();
        try (var socket = new Socket(shortToken, UUID.randomUUID())) {
            UUID id = bind(socket, kitchen);
            socket.subscribe("/topic/hardware/control/" + id);
            await().atMost(Duration.ofSeconds(4))
                    .until(() -> Instant.now().isAfter(claims.getExpiresAt()));
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(id, 1, "YES", "PRESS"),
                    gateway.token());
            assertThat(socket.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
            assertThat(
                            call(
                                            HttpMethod.PUT,
                                            "/api/hardware/control-sessions/" + id + "/lease",
                                            null,
                                            kitchen)
                                    .getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Test
    void concurrentBrowserBindingHasOneWinner() throws Exception {
        try (var first = new Socket(kitchen, UUID.randomUUID());
                var second = new Socket(admin, UUID.randomUUID());
                var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                return call(
                                        HttpMethod.POST,
                                        "/api/hardware/control-sessions",
                                        Map.of(
                                                "deviceId",
                                                gateway.id(),
                                                "browserClientInstanceId",
                                                first.instance),
                                        kitchen);
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                return call(
                                        HttpMethod.POST,
                                        "/api/hardware/control-sessions",
                                        Map.of(
                                                "deviceId",
                                                gateway.id(),
                                                "browserClientInstanceId",
                                                second.instance),
                                        admin);
                            });
            start.countDown();
            assertThat(
                            List.of(
                                    a.get(5, TimeUnit.SECONDS).getStatusCode(),
                                    b.get(5, TimeUnit.SECONDS).getStatusCode()))
                    .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        }
    }

    @Test
    void expiredLeaseAndConsumedStaleSequenceCannotBeRevived() throws Exception {
        try (var socket = new Socket(kitchen, UUID.randomUUID())) {
            UUID id = bind(socket, kitchen);
            socket.subscribe("/topic/hardware/control/" + id);
            var stale = button(id, 1, "YES", "PRESS");
            stale.put("occurredAt", Instant.now().minusSeconds(4).toString());
            stale.put("expiresAt", Instant.now().minusSeconds(3).toString());
            call(HttpMethod.POST, "/api/device/buttons/events", stale, gateway.token());
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(id, 1, "YES", "PRESS"),
                    gateway.token());
            assertThat(socket.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
            jdbc.update(
                    "UPDATE hardware_control_sessions SET created_at=now()-interval '2 minutes',last_renewed_at=now()-interval '1 minute',expires_at=now()-interval '1 second' WHERE id=?",
                    id);
            call(
                    HttpMethod.POST,
                    "/api/device/buttons/events",
                    button(id, 2, "UP", "PRESS"),
                    gateway.token());
            assertThat(socket.events.poll(250, TimeUnit.MILLISECONDS)).isNull();
            assertThat(
                            call(
                                            HttpMethod.PUT,
                                            "/api/hardware/control-sessions/" + id + "/lease",
                                            null,
                                            kitchen)
                                    .getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
    }

    @Test
    void missingTableMappingRollsBackAndInactiveTableBlocksDelivery() {
        heartbeat(gateway, Map.of("paused", true));
        var mappings = new ArrayList<Map<String, Integer>>();
        for (int i = 1; i <= 6; i++)
            mappings.add(Map.of("tableNumber", i == 6 ? 9999 : i, "station", i));
        assertThat(
                        call(
                                        HttpMethod.PUT,
                                        "/api/hardware/devices/" + gateway.id() + "/mappings",
                                        Map.of("mappings", mappings),
                                        admin)
                                .getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM hardware_station_mappings WHERE device_id=?",
                                Integer.class,
                                gateway.id()))
                .isEqualTo(6);
        heartbeat(gateway, Map.of());
        long id = order(true);
        jdbc.update("UPDATE restaurant_tables SET is_active=false WHERE number=1");
        try {
            assertThat(
                            call(
                                            HttpMethod.POST,
                                            "/api/hardware/commands",
                                            move(id, UUID.randomUUID()),
                                            kitchen)
                                    .getBody()
                                    .path("code")
                                    .asText())
                    .isEqualTo("DELIVERY_NOT_ALLOWED");
        } finally {
            jdbc.update("UPDATE restaurant_tables SET is_active=true WHERE number=1");
        }
    }

    @Test
    void readOnlyStatusRetryIsBoundedAndOldFenceIsRejected() {
        heartbeat(gateway, Map.of("supportedActions", List.of("MOVE_TO", "STATUS")));
        var response =
                call(
                        HttpMethod.POST,
                        "/api/hardware/commands",
                        Map.of(
                                "action",
                                "REQUEST_STATUS",
                                "deviceId",
                                gateway.id(),
                                "idempotencyKey",
                                UUID.randomUUID()),
                        kitchen);
        UUID id = UUID.fromString(response.getBody().path("commandId").asText());
        String old = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            var leased = lease();
            assertThat(leased.path("action").asText()).isEqualTo("STATUS");
            assertThat(leased.path("attempt").asInt()).isEqualTo(attempt);
            if (old != null)
                assertThat(ack(id, old).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            old = leased.path("leaseToken").asText();
            jdbc.update(
                    "UPDATE hardware_commands SET created_at=now()-interval '2 minutes',issued_at=now()-interval '1 minute',expires_at=now()-interval '1 second' WHERE id=?",
                    id);
            commands.expire(gateway.id());
        }
        assertThat(state(id)).isEqualTo("FAILED");
        assertThat(
                        call(
                                        HttpMethod.GET,
                                        "/api/device/commands/next?waitSeconds=0",
                                        null,
                                        gateway.token())
                                .getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void typedStopCompletesWithoutClaimingArrivalAndInspectionIsExplicit() {
        UUID motion = create(order(true));
        var leased = lease();
        ack(motion, leased.path("leaseToken").asText());
        heartbeat(
                gateway,
                Map.of(
                        "state",
                        "MOVING",
                        "safe",
                        false,
                        "activeCommandId",
                        motion,
                        "supportedActions",
                        List.of("MOVE_TO", "STOP")));
        var stop =
                call(
                        HttpMethod.POST,
                        "/api/hardware/commands",
                        Map.of(
                                "action",
                                "REQUEST_STOP",
                                "deviceId",
                                gateway.id(),
                                "idempotencyKey",
                                UUID.randomUUID()),
                        kitchen);
        UUID id = UUID.fromString(stop.getBody().path("commandId").asText());
        leased = lease();
        assertThat(leased.path("action").asText()).isEqualTo("STOP");
        assertThat(ack(id, leased.path("leaseToken").asText()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        event(id, "STOPPED");
        assertThat(state(id)).isEqualTo("SUCCEEDED");
        assertThat(state(motion)).isEqualTo("NEEDS_INSPECTION");
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/devices/" + gateway.id() + "/inspection",
                                        Map.of("confirmed", true),
                                        kitchen)
                                .getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        heartbeat(gateway, Map.of("paused", true));
        var inspected =
                call(
                        HttpMethod.POST,
                        "/api/hardware/devices/" + gateway.id() + "/inspection",
                        Map.of("confirmed", true),
                        admin);
        assertThat(inspected.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(inspected.getBody().path("needsInspection").asBoolean()).isFalse();
        assertThat(state(motion)).isEqualTo("NEEDS_INSPECTION");
        assertThat(
                        call(HttpMethod.GET, "/api/hardware/commands/" + motion, null, kitchen)
                                .getBody()
                                .path("inspectionResolvedAt")
                                .isNull())
                .isFalse();
    }

    @Test
    void longPollWakesForNewPersistentCommand() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending =
                    pool.submit(
                            () ->
                                    call(
                                            HttpMethod.GET,
                                            "/api/device/commands/next?waitSeconds=5",
                                            null,
                                            gateway.token()));
            UUID id = create(order(true));
            var received = pending.get(7, TimeUnit.SECONDS);
            assertThat(received.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(received.getBody().path("commandId").asText()).isEqualTo(id.toString());
        }
    }

    @Test
    void usbLossAfterTimerRequiresInspectionInsteadOfArrival() {
        var timed = new HashMap<String, Object>();
        timed.put("currentPosition", null);
        timed.put("homeConfirmed", true);
        timed.put("capabilities", List.of("BUTTONS", "CONVEYOR", "TIMED_CONVEYOR"));
        heartbeat(gateway, timed);
        var id = create(order(true));
        ack(id, lease().path("leaseToken").asText());
        event(id, "ACKNOWLEDGED");
        event(id, "MOVING");
        var done = new HashMap<>(eventBody(id, UUID.randomUUID(), "TIMED_DONE"));
        done.put("station", 4);
        call(HttpMethod.POST, "/api/device/commands/" + id + "/events", done, gateway.token());
        assertThat(state(id)).isEqualTo("TIMED_DONE");
        heartbeat(gateway, timed);
        var status = call(HttpMethod.GET, "/api/hardware/devices/" + gateway.id(), null, kitchen);
        assertThat(status.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(status.getBody().path("safeToAcceptCommands").asBoolean()).isFalse();
        heartbeat(gateway, Map.of("state", "DISCONNECTED", "serialConnected", false, "arduinoDetected", false));
        assertThat(state(id)).isEqualTo("NEEDS_INSPECTION");
    }

    @Test
    void timedRunRequiresHomeThenOperatorAndSeparatePickup() {
        var changes = new HashMap<String, Object>();
        changes.put("currentPosition", null);
        changes.put("capabilities", List.of("BUTTONS", "CONVEYOR", "TIMED_CONVEYOR"));
        heartbeat(gateway, changes);
        long order = order(true);
        var request = new HashMap<>(move(order, UUID.randomUUID()));
        request.remove("deviceId"); // exercise automatic SQL selection
        assertThat(call(HttpMethod.POST, "/api/hardware/commands", request, kitchen).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        changes.put("homeConfirmed", true);
        heartbeat(gateway, changes);
        var created = call(HttpMethod.POST, "/api/hardware/commands", request, kitchen);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var command = UUID.fromString(created.getBody().path("commandId").asText());
        var leased = lease();
        assertThat(leased.path("targetStation").asInt()).isEqualTo(4);
        ack(command, leased.path("leaseToken").asText());
        event(command, "ACKNOWLEDGED");
        event(command, "MOVING");
        var path = "/api/device/commands/" + command + "/events";
        assertThat(call(HttpMethod.POST, path, eventBody(command, UUID.randomUUID(), "ARRIVED"),
                gateway.token()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        var result = new HashMap<>(eventBody(command, UUID.randomUUID(), "TIMED_DONE"));
        result.put("station", 5);
        assertThat(call(HttpMethod.POST, path, result, gateway.token()).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        result.put("station", 4);
        for (int i = 0; i < 2; i++)
            assertThat(call(HttpMethod.POST, path, result, gateway.token()).getStatusCode())
                    .isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(state(command)).isEqualTo("TIMED_DONE");
        var active = call(HttpMethod.GET, "/api/hardware/deliveries/board?view=ACTIVE&limit=1", null, kitchen)
                .getBody().get(0).path("delivery");
        assertThat(active.path("state").asText()).isEqualTo("TIMED_DONE");
        assertThat(active.path("arrivedAt").isNull()).isTrue();
        String url = "/api/hardware/deliveries/" + active.path("deliveryId").asText();
        var yes = Map.of("confirmed", true);
        assertThat(call(HttpMethod.POST, url + "/pickup", yes, kitchen).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(call(HttpMethod.POST, url + "/arrival", Map.of("confirmed", false), kitchen)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        for (int i = 0; i < 2; i++)
            assertThat(call(HttpMethod.POST, url + "/arrival", yes, kitchen).getBody().path("state").asText())
                    .isEqualTo("ARRIVED");
        assertThat(state(command)).isEqualTo("ARRIVED");
        assertThat(call(HttpMethod.POST, url + "/pickup", yes, kitchen).getBody().path("state").asText())
                .isEqualTo("PICKED_UP");
        assertThat(call(HttpMethod.POST, "/api/hardware/commands", move(order(true), UUID.randomUUID()), kitchen)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void unknownSensorPositionBlocksMotion() {
        var body = new HashMap<String, Object>();
        body.put("currentPosition", null);
        heartbeat(gateway, body);
        assertThat(
                        call(
                                        HttpMethod.POST,
                                        "/api/hardware/commands",
                                        move(order(true), UUID.randomUUID()),
                                        kitchen)
                                .getBody()
                                .path("code")
                                .asText())
                .isEqualTo("DEVICE_NOT_READY");
    }

    @Test
    void openApiPublishesVersionedHardwareSchemasAndMachineSecurity() throws Exception {
        var response = call(HttpMethod.GET, "/v3/api-docs", null, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var spec = response.getBody();
        assertThat(spec.path("components").path("schemas").has("HardwareV1LeasedCommand")).isTrue();
        assertThat(spec.path("components").path("schemas").has("HardwareV1ControlSession"))
                .isTrue();
        assertThat(spec.path("components").path("securitySchemes").has("deviceBearerAuth"))
                .isTrue();
        assertThat(spec.path("paths").has("/api/device/commands/next")).isTrue();
        java.nio.file.Files.writeString(
                java.nio.file.Path.of("target/hardware-openapi.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(spec));
    }

    @Test
    void concurrentPairingExchangeIsSingleUse() throws Exception {
        var pairing =
                call(
                                HttpMethod.POST,
                                "/api/hardware/pairings",
                                Map.of("name", "Concurrent enrollment"),
                                admin)
                        .getBody();
        var body =
                Map.of(
                        "contract",
                        "hardware.v1",
                        "pairingCode",
                        pairing.path("pairingCode").asText());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first =
                    pool.submit(
                            () -> {
                                start.await();
                                return call(HttpMethod.POST, "/api/device/enroll", body, null);
                            });
            var second =
                    pool.submit(
                            () -> {
                                start.await();
                                return call(HttpMethod.POST, "/api/device/enroll", body, null);
                            });
            start.countDown();
            var results = List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertThat(results)
                    .extracting(ResponseEntity::getStatusCode)
                    .containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
            var winner =
                    results.stream()
                            .filter(r -> r.getStatusCode() == HttpStatus.OK)
                            .findFirst()
                            .orElseThrow();
            enrollment.revoke(
                    UUID.fromString(winner.getBody().path("deviceId").asText()), "hw-admin");
        }
    }

    @Test
    void statusBroadcastReachesTwentyFourLiveStaffConnections() throws Exception {
        var sockets = new ArrayList<Socket>();
        try {
            for (int i = 0; i < 24; i++) {
                var socket = new Socket(kitchen, UUID.randomUUID());
                sockets.add(socket);
                socket.subscribe("/topic/hardware/status");
            }
            for (var socket : sockets) socket.events.clear();
            heartbeat(gateway, Map.of());
            for (var socket : sockets) {
                var event = socket.events.poll(5, TimeUnit.SECONDS);
                assertThat(event).isNotNull();
                assertThat(event.path("type").asText()).isEqualTo("DEVICE_STATUS");
                assertThat(event.path("deviceId").asText()).isEqualTo(gateway.id().toString());
            }
        } finally {
            for (var socket : sockets) socket.close();
        }
    }

    @Test
    void deliveryBoardReadsPersistedOrdersAndFollowsCommandLifecycle() {
        long pending = order(false);
        long completed = order(true);
        var ready = call(HttpMethod.GET, "/api/hardware/deliveries/eligible?limit=1", null, kitchen);
        assertThat(ready.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ready.getBody().get(0).path("orderId").asLong()).isEqualTo(completed);
        assertThat(ready.getBody().get(0).path("tableNumber").asInt()).isEqualTo(1);
        assertThat(ready.getBody().get(0).path("delivery").isNull()).isTrue();
        var older = call(HttpMethod.GET, "/api/hardware/deliveries/eligible?before=" + completed, null, kitchen);
        for (var row : older.getBody()) assertThat(row.path("orderId").asLong()).isLessThan(pending);
        UUID command = create(completed);
        var active = call(HttpMethod.GET, "/api/hardware/deliveries/board?view=ACTIVE&limit=1", null, kitchen);
        assertThat(active.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(active.getBody().get(0).path("delivery").path("state").asText()).isEqualTo("QUEUED");
        var leased = lease();
        ack(command, leased.path("leaseToken").asText());
        event(command, "ARRIVED");
        var arrived = call(HttpMethod.GET, "/api/hardware/deliveries/board?view=ARRIVED&limit=1", null, kitchen);
        assertThat(arrived.getBody().get(0).path("orderId").asLong()).isEqualTo(completed);
        String delivery = arrived.getBody().get(0).path("delivery").path("deliveryId").asText();
        call(HttpMethod.POST, "/api/hardware/deliveries/" + delivery + "/pickup", Map.of("confirmed", true), kitchen);
        var history = call(HttpMethod.GET, "/api/hardware/deliveries/board?view=HISTORY&limit=1", null, kitchen);
        assertThat(history.getBody().get(0).path("delivery").path("state").asText()).isEqualTo("PICKED_UP");
    }

    @Test
    void adminDiagnosticsAndPairingProgressExposeNoCredentials() {
        String path = "/api/hardware/devices/" + gateway.id() + "/diagnostics";
        assertThat(call(HttpMethod.GET, path, null, kitchen).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var diagnostics = call(HttpMethod.GET, path, null, admin);
        assertThat(diagnostics.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(diagnostics.getBody().path("audit").size()).isGreaterThan(0);
        assertThat(diagnostics.getBody().toString()).doesNotContain(gateway.secret(), gateway.pairingCode());
        var pairing = call(HttpMethod.POST, "/api/hardware/pairings", Map.of("name", "Pairing progress"), admin).getBody();
        String progress = "/api/hardware/pairings/" + pairing.path("pairingId").asText();
        assertThat(call(HttpMethod.GET, progress, null, kitchen).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(HttpMethod.GET, progress, null, admin).getBody().path("completed").asBoolean()).isFalse();
        var enrolled = call(HttpMethod.POST, "/api/device/enroll",
                Map.of("contract", "hardware.v1", "pairingCode", pairing.path("pairingCode").asText()), null).getBody();
        var complete = call(HttpMethod.GET, progress, null, admin).getBody();
        assertThat(complete.path("completed").asBoolean()).isTrue();
        assertThat(complete.path("deviceId")).isEqualTo(enrolled.path("deviceId"));
        assertThat(complete.has("pairingCode")).isFalse();
        enrollment.revoke(UUID.fromString(enrolled.path("deviceId").asText()), "hw-admin");
    }

    class Socket implements AutoCloseable {
        final UUID instance;
        final WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>(64);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final StompSession session;

        Socket(String token, UUID instance) throws Exception {
            this.instance = instance;
            client.setTaskScheduler(scheduler);
            var converter = new MappingJackson2MessageConverter();
            converter.setObjectMapper(mapper);
            client.setMessageConverter(
                    new CompositeMessageConverter(
                            List.of(
                                    converter,
                                    new StringMessageConverter(),
                                    new ByteArrayMessageConverter())));
            var handshake = new WebSocketHttpHeaders();
            handshake.setOrigin("http://localhost:5173");
            var headers = new StompHeaders();
            headers.set("Authorization", "Bearer " + token);
            headers.set("browserClientInstanceId", instance.toString());
            session =
                    client.connectAsync(
                                    "ws://localhost:" + port + "/ws",
                                    handshake,
                                    headers,
                                    new StompSessionHandlerAdapter() {
                                        @Override
                                        public Type getPayloadType(StompHeaders h) {
                                            return byte[].class;
                                        }

                                        @Override
                                        public void handleFrame(StompHeaders h, Object p) {
                                            error.set(new IllegalStateException("STOMP denied"));
                                        }

                                        @Override
                                        public void handleTransportError(
                                                StompSession s, Throwable e) {
                                            error.set(e);
                                        }
                                    })
                            .get(5, TimeUnit.SECONDS);
        }

        void subscribe(String destination) throws Exception {
            session.setAutoReceipt(true);
            var ready = new CompletableFuture<Void>();
            var subscription =
                    session.subscribe(
                            destination,
                            new StompFrameHandler() {
                                @Override
                                public Type getPayloadType(StompHeaders h) {
                                    return JsonNode.class;
                                }

                                @Override
                                public void handleFrame(StompHeaders h, Object body) {
                                    events.add((JsonNode) body);
                                }
                            });
            subscription.addReceiptTask(() -> ready.complete(null));
            subscription.addReceiptLostTask(
                    () -> ready.completeExceptionally(new IllegalStateException("Receipt lost")));
            ready.get(4, TimeUnit.SECONDS);
            session.setAutoReceipt(false);
        }

        @Override
        public void close() {
            try {
                if (session.isConnected()) session.disconnect();
            } catch (RuntimeException ignored) {
                /* already closed by server */
            }
            client.stop();
        }
    }
}
