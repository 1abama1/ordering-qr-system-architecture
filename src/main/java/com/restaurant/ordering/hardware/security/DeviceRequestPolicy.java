package com.restaurant.ordering.hardware.security;

import com.restaurant.ordering.common.api.Problems;
import com.restaurant.ordering.common.exception.ApiException;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class DeviceRequestPolicy extends OncePerRequestFilter {
    private final Problems problems;
    private final HardwareRateLimiter limits;
    private final boolean production;
    private final com.restaurant.ordering.hardware.config.HardwareProperties properties;

    public DeviceRequestPolicy(
            Problems problems,
            HardwareRateLimiter limits,
            Environment environment,
            com.restaurant.ordering.hardware.config.HardwareProperties properties) {
        this.problems = problems;
        this.limits = limits;
        this.properties = properties;
        production = environment.acceptsProfiles(Profiles.of("prod"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        try {
            if (production && !request.isSecure()) {
                problems.write(
                        response,
                        HttpStatus.UPGRADE_REQUIRED,
                        "TLS_REQUIRED",
                        "Device API requires HTTPS",
                        request);
                return;
            }
            if (!request.getParameterMap().isEmpty()
                    && !(path.equals("/api/device/commands/next")
                            && request.getParameterMap()
                                    .keySet()
                                    .equals(java.util.Set.of("waitSeconds")))) {
                problems.write(
                        response,
                        HttpStatus.BAD_REQUEST,
                        "INVALID_REQUEST",
                        "Device credentials and tokens must not appear in URLs",
                        request);
                return;
            }
            if (path.equals("/api/device/enroll"))
                limits.check("enroll:" + request.getRemoteAddr(), properties.getEnrollPerMinute());
            if (path.equals("/api/device/auth/token"))
                limits.check("auth:" + request.getRemoteAddr(), properties.getAuthPerMinute());
            String contract = request.getHeader("X-Hardware-Contract");
            if (contract != null && !contract.equals("hardware.v1")) {
                problems.write(
                        response,
                        HttpStatus.BAD_REQUEST,
                        "INVALID_DEVICE_PROTOCOL",
                        "Unsupported hardware contract",
                        request);
                return;
            }
            if (path.equals("/api/device/buttons/events"))
                request.setAttribute("buttonStart", System.nanoTime());
            chain.doFilter(request, response);
        } catch (ApiException e) {
            response.setHeader("Retry-After", "60");
            problems.write(response, e.getStatus(), e.getCode(), e.getMessage(), request);
        }
    }
}
