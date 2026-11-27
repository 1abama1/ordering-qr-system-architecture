package com.restaurant.ordering;
import com.restaurant.ordering.menu.repository.MenuItemRepository;
import com.restaurant.ordering.table.repository.RestaurantTableRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"dev","prod"})
class ProductionIT {
    private static final String FRONTEND_ORIGIN = "https://menu-qr-system.vercel.app";

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        TestDatabase.configure(r,"ordering_production");
        r.add("app.jwt-secret",() -> "prod-integration-jwt-secret-with-32-bytes");
        r.add("app.qr-secret",() -> "prod-integration-qr-secret-with-32-bytes");
        r.add("app.demo.enabled",() -> true);
        r.add("app.allowed-origins",() -> FRONTEND_ORIGIN);
    }
    @Autowired TestRestTemplate http;
    @Autowired MenuItemRepository menu;
    @Autowired RestaurantTableRepository tables;
    @Test void productionDisablesDemoEvenWhenDevIsAlsoSelected() {
        assertThat(menu.count()).isZero(); assertThat(tables.count()).isZero();
        assertThat(http.getForEntity("/actuator/health",String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
    @Test void swaggerIsDisabledInProduction() {
        assertThat(http.getForEntity("/v3/api-docs",String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(http.getForEntity("/swagger-ui/index.html",String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test void ngrokHeaderIsAllowedInStaffPreflightOnlyForConfiguredOrigins() {
        var headers = new HttpHeaders();
        headers.setOrigin(FRONTEND_ORIGIN);
        headers.setAccessControlRequestMethod(HttpMethod.GET);
        headers.setAccessControlRequestHeaders(java.util.List.of("authorization", "ngrok-skip-browser-warning"));

        var response = http.exchange("/api/staff/auth/me", HttpMethod.OPTIONS, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getAccessControlAllowOrigin()).isEqualTo(FRONTEND_ORIGIN);
        assertThat(response.getHeaders().getAccessControlAllowHeaders())
            .contains("authorization", "ngrok-skip-browser-warning");

        headers.setOrigin("https://unlisted.example");
        var rejected = http.exchange("/api/staff/auth/me", HttpMethod.OPTIONS, new HttpEntity<>(headers), String.class);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test void hardwarePreflightRunsBeforeTransportAndAuthentication() {
        var headers = new HttpHeaders();
        headers.setOrigin(FRONTEND_ORIGIN);
        headers.setAccessControlRequestMethod(HttpMethod.POST);
        headers.setAccessControlRequestHeaders(java.util.List.of(
            "authorization", "content-type", "ngrok-skip-browser-warning", "idempotency-key", "x-correlation-id"));

        var response = http.exchange("/api/hardware/pairings", HttpMethod.OPTIONS, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getAccessControlAllowOrigin()).isEqualTo(FRONTEND_ORIGIN);
        assertThat(response.getHeaders().getAccessControlAllowMethods()).contains(HttpMethod.POST);
        assertThat(response.getHeaders().getAccessControlAllowHeaders())
            .containsExactlyInAnyOrderElementsOf(headers.getAccessControlRequestHeaders());

        headers.setOrigin("https://unlisted.example");
        var rejected = http.exchange("/api/hardware/pairings", HttpMethod.OPTIONS, new HttpEntity<>(headers), String.class);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rejected.getHeaders().getAccessControlAllowOrigin()).isNull();
    }

    @Test void untrustedForwardedProtoDoesNotDisableProductionTlsChecks() {
        var headers = new HttpHeaders();
        headers.set("X-Forwarded-Proto", "https");
        for (var method : java.util.List.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.OPTIONS)) {
            var response = http.exchange("/api/hardware/devices", method, new HttpEntity<>(headers), String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UPGRADE_REQUIRED);
            assertThat(response.getBody()).contains("TLS_REQUIRED");
        }
        var device = http.exchange("/api/device/config", HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(device.getStatusCode()).isEqualTo(HttpStatus.UPGRADE_REQUIRED);
        assertThat(device.getBody()).contains("TLS_REQUIRED");
    }
}
