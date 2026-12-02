package com.miqueiasbento.io.webhook_service.delivery;

import jakarta.validation.Valid;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

@RestController
@SecurityRequirement(name = "apiKey")
public class EventController {
    private final DeliveryService service;

    public EventController(DeliveryService service) {
        this.service = service;
    }

    @PostMapping("/api/v1/events")
    public DeliveryResponse publish(@Valid @RequestBody EventRequest request) {
        Delivery delivery = service.deliver(request);
        return DeliveryResponse.from(delivery);
    }

    @Operation(summary = "Aceita um evento para entrega assíncrona")
    @ApiResponse(responseCode = "202", description = "Entrega persistida como PENDING")
    @PostMapping("/api/v1/events/async")
    public ResponseEntity<DeliveryResponse> publishAsync(@Valid @RequestBody EventRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(DeliveryResponse.from(service.enqueue(request)));
    }

    @GetMapping("/api/v1/deliveries/{id}")
    public DeliveryResponse get(@PathVariable Long id) {
        return DeliveryResponse.from(service.get(id));
    }

    public record DeliveryResponse(Long deliveryId, DeliveryStatus status, Integer attemptCount,
            Integer responseStatus, String errorMessage) {
        public static DeliveryResponse from(Delivery delivery) {
            return new DeliveryResponse(delivery.getId(), delivery.getStatus(),
                    delivery.getAttemptCount(), delivery.getResponseStatus(), delivery.getErrorMessage());
        }
    }
}
