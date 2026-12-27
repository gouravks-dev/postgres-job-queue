package com.gouravks.jobqueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.gouravks.jobqueue.support.IntegrationTest;
import com.gouravks.jobqueue.support.QueueDatabase;
import com.jayway.jsonpath.JsonPath;

@IntegrationTest
class JobSubmissionTest {

    private static final int JOBS_PER_MINUTE = 10;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private QueueDatabase database;

    @BeforeEach
    void emptyQueue() {
        database.clear();
    }

    @Test
    void storesANewJobAsPending() throws Exception {
        MockHttpServletResponse response = submit("tenant-a", "key-1");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(response.getContentAsString(), "$.deduplicated")).isFalse();
        assertThat(database.row(jobId(response)))
                .containsEntry("tenant_id", "tenant-a")
                .containsEntry("status", "PENDING")
                .containsEntry("attempts", 0)
                .containsEntry("idempotency_key", "key-1");
    }

    @Test
    void returnsThePayloadExactlyAsSubmittedWithIsoTimestamps() throws Exception {
        String body = """
                {"payload": {"type": "report", "nested": {"items": [1, 2.5, "three", null, true]}}}
                """;
        MockHttpServletResponse created = mvc.perform(post("/api/jobs")
                .header("X-Tenant-Id", "tenant-a")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .andReturn().getResponse();

        mvc.perform(get("/api/jobs/" + jobId(created)).header("X-Tenant-Id", "tenant-a"))
                .andExpect(status().isOk())
                .andExpect(content().json(body))
                .andExpect(jsonPath("$.createdAt").value(matchesPattern("\\d{4}-\\d{2}-\\d{2}T.*Z")));
    }

    @Test
    void returnsTheOriginalJobWhenAKeyIsRepeated() throws Exception {
        MockHttpServletResponse first = submit("tenant-a", "key-1");
        MockHttpServletResponse second = submit("tenant-a", "key-1");

        assertThat(jobId(second)).isEqualTo(jobId(first));
        assertThat(JsonPath.<Boolean>read(second.getContentAsString(), "$.deduplicated")).isTrue();
        assertThat(database.count("tenant-a", "PENDING")).isEqualTo(1);
    }

    @Test
    void keepsTheSameKeySeparateForEachTenant() throws Exception {
        assertThat(jobId(submit("tenant-a", "shared-key")))
                .isNotEqualTo(jobId(submit("tenant-b", "shared-key")));
    }

    @Test
    void createsSeparateJobsWhenThereIsNoKey() throws Exception {
        submit("tenant-a", null);
        submit("tenant-a", null);

        assertThat(database.count("tenant-a", "PENDING")).isEqualTo(2);
    }

    /**
     * The limiter uses fixed one-minute windows, so a run may cross a boundary. Of 21 quick requests, at least 11
     * must share a window, so at least one is always refused. The first 10 are always allowed.
     */
    @Test
    void refusesATenantThatExceedsItsRateLimit() throws Exception {
        List<MockHttpServletResponse> responses = new ArrayList<>();
        for (int i = 0; i < 2 * JOBS_PER_MINUTE + 1; i++) {
            responses.add(submit("tenant-a", null));
        }

        assertThat(responses.subList(0, JOBS_PER_MINUTE)).allMatch(response -> response.getStatus() == 200);
        assertThat(responses).filteredOn(response -> response.getStatus() == 429)
                .isNotEmpty()
                .allSatisfy(response -> {
                    assertThat(response.getHeader("Retry-After")).isEqualTo("60");
                    assertThat(JsonPath.<String>read(response.getContentAsString(), "$.error"))
                            .isEqualTo("RATE_LIMIT_EXCEEDED");
                });
        assertThat(submit("tenant-b", null).getStatus()).as("another tenant is unaffected").isEqualTo(200);
    }

    private MockHttpServletResponse submit(String tenant, String key) throws Exception {
        String body = key == null
                ? "{\"payload\": {\"type\": \"demo\"}}"
                : "{\"payload\": {\"type\": \"demo\"}, \"idempotencyKey\": \"" + key + "\"}";
        return mvc.perform(post("/api/jobs")
                .header("X-Tenant-Id", tenant)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
                .andReturn().getResponse();
    }

    private static UUID jobId(MockHttpServletResponse response) throws Exception {
        return UUID.fromString(JsonPath.read(response.getContentAsString(), "$.jobId"));
    }
}
