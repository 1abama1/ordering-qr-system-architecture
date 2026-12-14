package com.restaurant.ordering.hardware.delivery;

import com.restaurant.ordering.hardware.contract.HardwareDtos.DeliveryView;
import com.restaurant.ordering.hardware.device.HardwareRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DeliveryBoard {
    private final HardwareRepository repository;

    public enum View {
        READY("t.is_active AND (d.id IS NULL OR d.status IN ('FAILED','CANCELLED') OR (d.status='NEEDS_INSPECTION' AND d.inspection_resolved_at IS NOT NULL))"),
        ACTIVE("d.status IN ('QUEUED','DISPATCHED','MOVING','TIMED_DONE') OR (d.status='NEEDS_INSPECTION' AND d.inspection_resolved_at IS NULL)"),
        ARRIVED("d.status='ARRIVED'"),
        HISTORY("d.status IN ('PICKED_UP','FAILED','CANCELLED','NEEDS_INSPECTION')");

        private final String condition;
        View(String condition) { this.condition = condition; }
    }

    @Schema(name = "HardwareV1DeliveryBoardOrder")
    public record Order(long orderId, int tableNumber, Instant completedAt, DeliveryView delivery) {}

    @Transactional(readOnly = true)
    public List<Order> list(View view, long before, int limit) {
        var delivery = repository.deliveryMapper();
        return repository.sql().query("""
            SELECT o.id AS board_order_id, t.number AS board_table, o.completed_at, d.*
            FROM orders o JOIN restaurant_tables t ON t.id=o.table_id
            LEFT JOIN LATERAL (
                SELECT * FROM hardware_deliveries WHERE order_id=o.id ORDER BY attempt DESC LIMIT 1
            ) d ON true
            WHERE o.status='COMPLETED' AND o.id<? AND (
            """ + view.condition + """
            ) ORDER BY o.id DESC LIMIT ?
            """, (r, n) -> new Order(r.getLong("board_order_id"), r.getInt("board_table"),
                HardwareRepository.time(r, "completed_at"),
                r.getObject("id") == null ? null : delivery.mapRow(r, n)), before, limit);
    }
}
