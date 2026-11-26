package com.restaurant.ordering.hardware.device;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

/** PostgreSQL JDBC accepts Timestamp, not an untyped java.time.Instant. */
@Component
@RequiredArgsConstructor
public class HardwareSql {
    private final JdbcTemplate jdbc;

    private Object[] parameters(Object[] args) {
        return Arrays.stream(args)
                .map(value -> value instanceof Instant instant ? Timestamp.from(instant) : value)
                .toArray();
    }

    public int update(String sql, Object... args) {
        return jdbc.update(sql, parameters(args));
    }

    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        return jdbc.query(sql, mapper, parameters(args));
    }

    public List<Map<String, Object>> queryForList(String sql, Object... args) {
        return jdbc.queryForList(sql, parameters(args));
    }

    public <T> T queryForObject(String sql, Class<T> type, Object... args) {
        return jdbc.queryForObject(sql, type, parameters(args));
    }
}
