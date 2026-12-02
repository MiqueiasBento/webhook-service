package com.miqueiasbento.io.webhook_service.delivery;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class DeliveryQueue {
    private final JdbcTemplate jdbc;
    private final Duration leaseDuration;

    public DeliveryQueue(JdbcTemplate jdbc, @Value("${webhook.async.lease-duration:2m}") Duration leaseDuration) {
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("webhook.async.lease-duration must be positive");
        }
        this.jdbc = jdbc;
        this.leaseDuration = leaseDuration;
    }

    public record Claim(long deliveryId, String token) {}

    @Transactional
    public Claim claimNext() {
        LocalDateTime now = LocalDateTime.now();
        String token = UUID.randomUUID().toString();
        String sql = """
                WITH candidate AS (
                    SELECT id FROM deliveries
                    WHERE status = 'PENDING'
                       OR (status = 'PROCESSING' AND processing_started_at < ?)
                    ORDER BY created_at, id
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE deliveries d
                SET status = 'PROCESSING', processing_started_at = ?, lease_token = ?
                FROM candidate c WHERE d.id = c.id
                RETURNING d.id
                """;
        List<Long> ids = jdbc.query(sql, (rs, row) -> rs.getLong(1),
                now.minus(leaseDuration), now, token);
        return ids.isEmpty() ? null : new Claim(ids.getFirst(), token);
    }

    @Transactional
    public boolean complete(Claim claim, Delivery result) {
        int updated = jdbc.update("""
                UPDATE deliveries SET status = ?, attempt_count = ?, response_status = ?,
                    response_body = ?, error_message = ?, completed_at = ?,
                    processing_started_at = NULL, lease_token = NULL
                WHERE id = ? AND lease_token = ? AND status = 'PROCESSING'
                """, result.getStatus().name(), result.getAttemptCount(), result.getResponseStatus(),
                result.getResponseBody(), result.getErrorMessage(), result.getCompletedAt(),
                claim.deliveryId(), claim.token());
        return updated == 1;
    }
}
