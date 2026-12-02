package com.miqueiasbento.io.webhook_service.delivery;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DeliveryWorker {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);
    private final DeliveryQueue queue;
    private final DeliveryService service;
    private final boolean enabled;
    private final int batchSize;

    public DeliveryWorker(DeliveryQueue queue, DeliveryService service,
            @Value("${webhook.async.enabled:true}") boolean enabled,
            @Value("${webhook.async.batch-size:10}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("webhook.async.batch-size must be positive");
        }
        this.queue = queue;
        this.service = service;
        this.enabled = enabled;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${webhook.async.poll-delay-ms:1000}",
            initialDelayString = "${webhook.async.initial-delay-ms:1000}")
    public void poll() {
        if (enabled) {
            processAvailable();
        }
    }

    public int processAvailable() {
        int processed = 0;
        for (int i = 0; i < batchSize; i++) {
            DeliveryQueue.Claim claim = queue.claimNext();
            if (claim == null) {
                break;
            }
            try {
                service.processClaimed(claim);
            } catch (Exception error) {
                log.error("Unexpected worker failure: deliveryId={}, cause={}",
                        claim.deliveryId(), error.getClass().getSimpleName());
                // The lease makes an interrupted delivery eligible for recovery.
            }
            processed++;
        }
        return processed;
    }
}
