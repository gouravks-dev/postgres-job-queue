package com.example.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import com.example.backend.support.QueueDatabase;
import com.example.backend.support.TestcontainersConfiguration;
import com.fasterxml.jackson.databind.JsonNode;

/** Real HTTP and real background workers. Has its own database, so its workers cannot affect other tests. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "jobs.worker.poll-interval-ms=50",
        "jobs.simulation.work-ms=0",
        "jobs.simulation.random-failure-percent=0"
})
@Import({ TestcontainersConfiguration.class, QueueDatabase.class })
class WorkerEndToEndTest {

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

    private void awaitStatus(UUID id, String status) {
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(database.row(id)).containsEntry("status", status));
    }

    private UUID submit(boolean shouldFail) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Tenant-Id", "tenant-a");
        String body = "{\"payload\": {\"type\": \"demo\", \"shouldFail\": " + shouldFail + "}}";

        JsonNode response = http.postForObject("/api/jobs", new HttpEntity<>(body, headers), JsonNode.class);
        return UUID.fromString(response.path("jobId").asText());
    }
}
