package com.restaurant.ordering.hardware.security;

import com.restaurant.ordering.common.api.Problems;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class DeviceSecurityConfig {
    @Bean
    public FilterRegistrationBean<DeviceRequestPolicy> devicePolicyRegistration(
            DeviceRequestPolicy filter) {
        var registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @Order(1)
    public SecurityFilterChain deviceSecurity(
            HttpSecurity http, DeviceTokens tokens, DeviceRequestPolicy policy, Problems problems)
            throws Exception {
        http.securityMatcher("/api/device/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(
                        a ->
                                a.requestMatchers(
                                                HttpMethod.POST,
                                                "/api/device/enroll",
                                                "/api/device/auth/token")
                                        .permitAll()
                                        .anyRequest()
                                        .hasAuthority("SCOPE_hardware.v1"))
                .addFilterBefore(policy, BearerTokenAuthenticationFilter.class)
                .oauth2ResourceServer(
                        o ->
                                o.jwt(
                                                j ->
                                                        j.decoder(tokens.decoder())
                                                                .jwtAuthenticationConverter(
                                                                        tokens::authenticate))
                                        .authenticationEntryPoint(
                                                (r, s, e) ->
                                                        problems.write(
                                                                s,
                                                                HttpStatus.UNAUTHORIZED,
                                                                "UNAUTHORIZED",
                                                                "Device authentication required or revoked",
                                                                r)))
                .exceptionHandling(
                        e ->
                                e.authenticationEntryPoint(
                                                (r, s, x) ->
                                                        problems.write(
                                                                s,
                                                                HttpStatus.UNAUTHORIZED,
                                                                "UNAUTHORIZED",
                                                                "Device authentication required",
                                                                r))
                                        .accessDeniedHandler(
                                                (r, s, x) ->
                                                        problems.write(
                                                                s,
                                                                HttpStatus.FORBIDDEN,
                                                                "FORBIDDEN",
                                                                "Device scope required",
                                                                r)));
        return http.build();
    }
}
