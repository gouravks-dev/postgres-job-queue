package com.gouravks.jobqueue;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.gouravks.jobqueue.support.IntegrationTest;
import com.gouravks.jobqueue.support.QueueDatabase;

@IntegrationTest
class JobQueryTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private QueueDatabase database;

    @BeforeEach
    void emptyQueue() {
        database.clear();
    }

    @Test
    void returnsAJobToItsOwner() throws Exception {
        UUID id = database.insertPending("tenant-a");

        mvc.perform(as("tenant-a", "/api/jobs/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void hidesAJobFromOtherTenants() throws Exception {
        UUID id = database.insertPending("tenant-a");

        mvc.perform(as("tenant-b", "/api/jobs/" + id))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));
    }

    @Test
    void listsOnlyTheTenantsJobsNewestFirst() throws Exception {
        UUID older = database.insertPending("tenant-a", Duration.ofMinutes(2));
        UUID newer = database.insertPending("tenant-a", Duration.ofMinutes(1));
        database.insertPending("tenant-b");

        mvc.perform(as("tenant-a", "/api/jobs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].id").value(newer.toString()))
                .andExpect(jsonPath("$.content[1].id").value(older.toString()));
    }

    @Test
    void filtersByStatusAndPages() throws Exception {
        database.insertWithStatus("tenant-a", "DONE");
        database.insertWithStatus("tenant-a", "DONE");
        database.insertPending("tenant-a");

        mvc.perform(as("tenant-a", "/api/jobs?status=DONE&page=0&size=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].status").value("DONE"))
                .andExpect(jsonPath("$.totalElements").value(2));
    }

    @Test
    void listsDeadLetteredJobs() throws Exception {
        UUID dead = database.insertWithStatus("tenant-a", "DLQ");
        database.insertWithStatus("tenant-a", "DONE");

        mvc.perform(as("tenant-a", "/api/jobs/dlq"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].id").value(dead.toString()));
    }

    @Test
    void summarisesJobsByStatus() throws Exception {
        database.insertPending("tenant-a");
        database.insertPending("tenant-a");
        database.insertRunning("tenant-a", Duration.ofSeconds(30));
        database.insertWithStatus("tenant-a", "DONE");
        database.insertWithStatus("tenant-a", "DLQ");
        database.insertPending("tenant-b");

        mvc.perform(as("tenant-a", "/api/jobs/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending").value(2))
                .andExpect(jsonPath("$.running").value(1))
                .andExpect(jsonPath("$.done").value(1))
                .andExpect(jsonPath("$.dlq").value(1));
    }

    private static MockHttpServletRequestBuilder as(String tenant, String url) {
        return get(url).header("X-Tenant-Id", tenant);
    }
}
