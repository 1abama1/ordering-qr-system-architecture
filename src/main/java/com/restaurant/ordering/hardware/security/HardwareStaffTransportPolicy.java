package com.restaurant.ordering.hardware.security;

import com.restaurant.ordering.common.api.Problems;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Staff hardware mutations and one-time enrollment codes require the same TLS boundary. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class HardwareStaffTransportPolicy extends OncePerRequestFilter {
    private final Problems problems;
    private final boolean production;

    public HardwareStaffTransportPolicy(Problems problems, Environment environment) {
        this.problems = problems;
        production = environment.acceptsProfiles(Profiles.of("prod"));
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/api/hardware/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (production && !request.isSecure()) {
            problems.write(
                    response,
                    HttpStatus.UPGRADE_REQUIRED,
                    "TLS_REQUIRED",
                    "Hardware API requires HTTPS",
                    request);
            return;
        }
        if (request.getParameterMap().keySet().stream()
                .anyMatch(k -> !java.util.Set.of("deviceId", "orderId", "limit", "view", "before").contains(k))) {
            problems.write(
                    response,
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "Unsupported hardware query parameter",
                    request);
            return;
        }
        chain.doFilter(request, response);
    }
}
