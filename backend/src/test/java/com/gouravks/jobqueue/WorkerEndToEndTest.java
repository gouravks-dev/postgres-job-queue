package com.gouravks.jobqueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import com.gouravks.jobqueue.support.QueueDatabase;
import com.gouravks.jobqueue.support.TestcontainersConfiguration;
import com.jayway.jsonpath.JsonPath;

/** Real HTTP and real background workers. Has its own database, so its workers cannot affect other tests. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "jobs.worker.poll-interval-ms=50",
        "jobs.simulation.work-ms=0",
        "jobs.simulation.random-failure-percent=0"
})
@AutoConfigureTestRestTemplate
@Import({ TestcontainersConfiguration.class, QueueDatabase.class })
class WorkerEndToEndTest {

    private static final String ISO_TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}T.*Z";

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private QueueDatabase database;

    @Test
    void completesASubmittedJob() {
        UUID id = submit(false);

        awaitStatus(id, "DONE");
    }

    @Test
    void retriesAFailingJobThenDeadLettersIt() {
        UUID id = submit(true);

        awaitStatus(id, "DLQ");
        assertThat(database.row(id)).containsEntry("attempts", 3);
    }

    /** The dashboard depends on these exact fields, so they are checked as raw JSON over a real connection. */
    @Test
    void pushesJobAndSummaryUpdatesToTheTenantsTopics() throws Exception {
        Queue<String> jobEvents = new ConcurrentLinkedQueue<>();
        Queue<String> summaryEvents = new ConcurrentLinkedQueue<>();
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        StompSession session = client
                .connectAsync("ws://localhost:" + port + "/ws", new StompSessionHandlerAdapter() {
                })
                .get(10, TimeUnit.SECONDS);
        try {
            session.subscribe("/topic/tenant/tenant-a/jobs", collectInto(jobEvents));
            session.subscribe("/topic/tenant/tenant-a/summary", collectInto(summaryEvents));

            // Subscribing is asynchronous, so the first job may finish before the server has registered it.
            await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofSeconds(2)).pollDelay(Duration.ZERO)
                    .until(() -> {
                        awaitStatus(submit(false), "DONE");
                        return jobEvents.stream().anyMatch(event -> event.contains("\"DONE\""))
                                && !summaryEvents.isEmpty();
                    });
        } finally {
            session.disconnect();
            client.stop();
        }

        String done = jobEvents.stream().filter(event -> event.contains("\"DONE\"")).findFirst().orElseThrow();
        assertThat(JsonPath.<String>read(done, "$.eventType")).isEqualTo("JOB_UPDATED");
        assertThat(JsonPath.<String>read(done, "$.tenantId")).isEqualTo("tenant-a");
        assertThat(UUID.fromString(JsonPath.read(done, "$.jobId"))).isNotNull();
        assertThat(JsonPath.<Integer>read(done, "$.maxAttempts")).isEqualTo(3);
        assertThat(JsonPath.<String>read(done, "$.updatedAt")).matches(ISO_TIMESTAMP);

        String summary = summaryEvents.element();
        assertThat(JsonPath.<String>read(summary, "$.eventType")).isEqualTo("SUMMARY_UPDATED");
        assertThat(JsonPath.<Integer>read(summary, "$.pending")).isNotNegative();
        assertThat(JsonPath.<String>read(summary, "$.timestamp")).matches(ISO_TIMESTAMP);
    }

    private static StompFrameHandler collectInto(Queue<String> events) {
        return new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return byte[].class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                events.add(new String((byte[]) payload, StandardCharsets.UTF_8));
            }
        };
    }

    private void awaitStatus(UUID id, String status) {
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(database.row(id)).containsEntry("status", status));
    }

    private UUID submit(boolean shouldFail) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Tenant-Id", "tenant-a");
        String body = "{\"payload\": {\"type\": \"demo\", \"shouldFail\": " + shouldFail + "}}";

        String response = http.postForObject("/api/jobs", new HttpEntity<>(body, headers), String.class);
        return UUID.fromString(JsonPath.read(response, "$.jobId"));
    }
}
