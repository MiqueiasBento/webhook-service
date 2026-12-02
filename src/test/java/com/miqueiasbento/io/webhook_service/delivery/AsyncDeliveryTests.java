package com.miqueiasbento.io.webhook_service.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.miqueiasbento.io.webhook_service.config.ApiKeyFilter;
import com.miqueiasbento.io.webhook_service.config.EventBodyLimitFilter;
import com.miqueiasbento.io.webhook_service.destination.Destination;
import com.miqueiasbento.io.webhook_service.destination.DestinationRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = {
        "webhook.retry.initial-wait=10ms",
        "webhook.async.lease-duration=1s"
})
class AsyncDeliveryTests {
    @Autowired WebApplicationContext context;
    @Autowired ApiKeyFilter apiKeyFilter;
    @Autowired EventBodyLimitFilter bodyLimitFilter;
    @Autowired DestinationRepository destinations;
    @Autowired DeliveryRepository deliveries;
    @Autowired DeliveryService service;
    @Autowired DeliveryQueue queue;
    @Autowired DeliveryWorker worker;
    @Autowired ObjectMapper mapper;

    @Test
    void acceptsImmediatelyThenProcessesPersistedDelivery() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            Destination destination = destination(server, "/hook");
            var mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(apiKeyFilter, bodyLimitFilter).build();
            String body = "{\"destinationId\":" + destination.getId()
                    + ",\"eventType\":\"order.created\",\"payload\":{\"id\":1}}";
            String response = mvc.perform(post("/api/v1/events/async")
                    .header("X-API-Key", "test-api-key")
                    .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.status").value("PENDING"))
                    .andExpect(jsonPath("$.attemptCount").value(0))
                    .andReturn().getResponse().getContentAsString();
            long id = mapper.readTree(response).get("deliveryId").asLong();
            assertThat(deliveries.findById(id).orElseThrow().getStatus()).isEqualTo(DeliveryStatus.PENDING);
            assertThat(calls.get()).isZero();
            assertThat(worker.processAvailable()).isEqualTo(1);
            Delivery result = deliveries.findById(id).orElseThrow();
            assertThat(result.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
            assertThat(result.getAttemptCount()).isEqualTo(1);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesTemporaryFailuresAndPersistsLastResult() throws Exception {
        AtomicInteger recoveredCalls = new AtomicInteger();
        AtomicInteger failedCalls = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/recover", exchange -> {
            int status = recoveredCalls.incrementAndGet() < 3 ? 500 : 200;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.createContext("/fail", exchange -> {
            failedCalls.incrementAndGet();
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        try {
            Delivery recovered = service.enqueue(event(destination(server, "/recover")));
            Delivery failed = service.enqueue(event(destination(server, "/fail")));
            assertThat(worker.processAvailable()).isEqualTo(2);
            Delivery finalRecovered = deliveries.findById(recovered.getId()).orElseThrow();
            Delivery finalFailed = deliveries.findById(failed.getId()).orElseThrow();
            assertThat(finalRecovered.getStatus()).isEqualTo(DeliveryStatus.DELIVERED);
            assertThat(finalRecovered.getAttemptCount()).isEqualTo(3);
            assertThat(finalRecovered.getResponseStatus()).isEqualTo(200);
            assertThat(finalFailed.getStatus()).isEqualTo(DeliveryStatus.FAILED);
            assertThat(finalFailed.getAttemptCount()).isEqualTo(3);
            assertThat(finalFailed.getResponseStatus()).isEqualTo(500);
            assertThat(recoveredCalls.get()).isEqualTo(3);
            assertThat(failedCalls.get()).isEqualTo(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void concurrentWorkersCannotClaimSameDelivery() throws Exception {
        HttpServer server = server();
        Destination destination = destination(server, "/hook");
        Delivery pending = service.enqueue(event(destination));
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return queue.claimNext(); });
            var second = pool.submit(() -> { start.await(); return queue.claimNext(); });
            start.countDown();
            DeliveryQueue.Claim a = first.get(5, TimeUnit.SECONDS);
            DeliveryQueue.Claim b = second.get(5, TimeUnit.SECONDS);
            assertThat((a == null) != (b == null)).isTrue();
            DeliveryQueue.Claim claimed = a == null ? b : a;
            assertThat(claimed.deliveryId()).isEqualTo(pending.getId());
            Delivery done = deliveries.findById(pending.getId()).orElseThrow();
            done.setStatus(DeliveryStatus.FAILED);
            done.setCompletedAt(LocalDateTime.now());
            assertThat(queue.complete(claimed, done)).isTrue();
        }
    }

    @Test
    void reclaimsInterruptedDeliveryAfterLeaseExpires() throws Exception {
        HttpServer server = server();
        server.createContext("/hook", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            Delivery pending = service.enqueue(event(destination(server, "/hook")));
            DeliveryQueue.Claim old = queue.claimNext();
            assertThat(old.deliveryId()).isEqualTo(pending.getId());
            Delivery interrupted = deliveries.findById(pending.getId()).orElseThrow();
            interrupted.setProcessingStartedAt(LocalDateTime.now().minusMinutes(2));
            deliveries.save(interrupted);
            DeliveryQueue.Claim recovered = queue.claimNext();
            assertThat(recovered.deliveryId()).isEqualTo(pending.getId());
            assertThat(recovered.token()).isNotEqualTo(old.token());
            service.processClaimed(recovered);
            assertThat(deliveries.findById(pending.getId()).orElseThrow().getStatus())
                    .isEqualTo(DeliveryStatus.DELIVERED);
            assertThat(queue.complete(old, interrupted)).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotSendToDestinationDeactivatedAfterAcceptance() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/hook", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            Destination destination = destination(server, "/hook");
            Delivery pending = service.enqueue(event(destination));
            destination.setActive(false);
            destinations.save(destination);
            assertThat(worker.processAvailable()).isEqualTo(1);
            Delivery result = deliveries.findById(pending.getId()).orElseThrow();
            assertThat(result.getStatus()).isEqualTo(DeliveryStatus.FAILED);
            assertThat(result.getAttemptCount()).isZero();
            assertThat(calls.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    private HttpServer server() throws Exception {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private Destination destination(HttpServer server, String path) {
        return destinations.save(new Destination("Async test", "http://127.0.0.1:"
                + server.getAddress().getPort() + path));
    }

    private EventRequest event(Destination destination) throws Exception {
        return new EventRequest(destination.getId(), "test.event", mapper.readTree("{\"id\":1}"));
    }
}
