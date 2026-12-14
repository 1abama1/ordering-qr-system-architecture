package com.restaurant.ordering.hardware.delivery;

import com.restaurant.ordering.common.exception.ApiException;
import com.restaurant.ordering.hardware.contract.HardwareDtos.DeliveryView;
import com.restaurant.ordering.hardware.device.HardwareRepository;
import com.restaurant.ordering.hardware.contract.HardwareTypes.*;
import com.restaurant.ordering.hardware.realtime.HardwareRealtime;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.*;

@Service
@RequiredArgsConstructor
public class DeliveryService {
    private final HardwareRepository repository;
    private final Clock clock;
    private final HardwareRealtime realtime;

    @Transactional(readOnly = true)
    public List<DeliveryView> list(long order) {
        if (repository
                        .sql()
                        .queryForObject("SELECT count(*) FROM orders WHERE id=?", Long.class, order)
                == 0) throw ApiException.notFound("ORDER_NOT_FOUND", "Order does not exist");
        return repository.deliveries(order);
    }

    private DeliveryView lock(UUID id) {
        var found =
                repository
                        .sql()
                        .query(
                                "SELECT * FROM hardware_deliveries WHERE id=?",
                                repository.deliveryMapper(),
                                id);
        if (found.isEmpty())
            throw ApiException.notFound("HARDWARE_COMMAND_NOT_FOUND", "Delivery does not exist");
        repository.device(found.getFirst().deviceId(), true);
        return repository
                        .sql()
                        .query(
                                "SELECT * FROM hardware_deliveries WHERE id=? FOR UPDATE",
                                repository.deliveryMapper(),
                                id)
                        .getFirst();
    }

    @Transactional
    public DeliveryView arrival(UUID id, String username) {
        var delivery = lock(id);
        if (delivery.state() == DeliveryState.ARRIVED || delivery.state() == DeliveryState.PICKED_UP)
            return delivery;
        var command = repository.command(delivery.commandId(), true);
        if (delivery.state() != DeliveryState.TIMED_DONE || command.status() != CommandState.TIMED_DONE
                || repository.device(delivery.deviceId(), false).blocked())
            throw ApiException.conflict("DELIVERY_NOT_ALLOWED", "A completed timed run is required");
        var now = clock.instant();
        repository.sql().update("UPDATE hardware_commands SET status='ARRIVED',version=version+1 WHERE id=?",
                command.commandId());
        repository.sql().update("UPDATE hardware_deliveries SET status='ARRIVED',arrived_at=?,updated_at=? WHERE id=?",
                now, now, id);
        repository.audit("STAFF", username, "DELIVERY_ARRIVED", delivery.deviceId(), command.commandId(),
                "Operator confirmed physical arrival at station " + command.targetStation());
        realtime.command(repository.command(command.commandId(), false));
        return repository.sql().query("SELECT * FROM hardware_deliveries WHERE id=?",
                repository.deliveryMapper(), id).getFirst();
    }

    @Transactional
    public DeliveryView pickup(UUID id, String username) {
        var delivery = lock(id);
        if (delivery.state() == DeliveryState.PICKED_UP) return delivery;
        if (delivery.state() != DeliveryState.ARRIVED)
            throw ApiException.conflict(
                    "DELIVERY_NOT_ALLOWED",
                    "Pickup requires a separately confirmed ARRIVED delivery");
        var now = clock.instant();
        repository
                .sql()
                .update(
                        "UPDATE hardware_deliveries SET status='PICKED_UP',picked_up_at=?,updated_at=? WHERE id=?",
                        now,
                        now,
                        id);
        repository.audit(
                "STAFF",
                username,
                "DELIVERY_PICKED_UP",
                delivery.deviceId(),
                delivery.commandId(),
                "Explicit staff confirmation");
        return repository
                .sql()
                .query(
                        "SELECT * FROM hardware_deliveries WHERE id=?",
                        repository.deliveryMapper(),
                        id)
                .getFirst();
    }
}
