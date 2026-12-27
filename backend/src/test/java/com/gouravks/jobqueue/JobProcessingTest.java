package com.gouravks.jobqueue;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.gouravks.jobqueue.model.JobEntity;
import com.gouravks.jobqueue.support.IntegrationTest;
import com.gouravks.jobqueue.support.QueueDatabase;
import com.gouravks.jobqueue.worker.JobClaimService;
import com.gouravks.jobqueue.worker.JobProcessingService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

@IntegrationTest
class JobProcessingTest {

    @Autowired
    private JobClaimService claims;

    @Autowired
    private JobProcessingService processing;

    @Autowired
    private QueueDatabase database;

    @BeforeEach
    void emptyQueue() {
        database.clear();
    }

    @Test
    void marksASuccessfulJobDoneAndReleasesItsLease() {
        UUID id = database.insertPending("tenant-a");

        processing.process(claims.claimNextJob().orElseThrow());

        assertThat(database.row(id))
                .containsEntry("status", "DONE")
                .containsEntry("lease_until", null)
                .containsEntry("last_error", null);
    }

    @Test
    void returnsAFailedJobToTheQueueWithItsError() {
        UUID id = database.insertPending("tenant-a");

        claimAndFail();

        assertThat(database.row(id))
                .containsEntry("status", "PENDING")
                .containsEntry("attempts", 1)
                .containsEntry("lease_until", null);
        assertThat((String) database.row(id).get("last_error")).contains("Simulated job failure");
    }

    @Test
    void movesAJobToTheDeadLetterQueueAfterThreeFailures() {
        UUID id = database.insertPending("tenant-a");

        claimAndFail();
        claimAndFail();
        assertThat(database.row(id)).containsEntry("status", "PENDING").containsEntry("attempts", 2);

        claimAndFail();
        assertThat(database.row(id)).containsEntry("status", "DLQ").containsEntry("attempts", 3);
        assertThat(claims.claimNextJob()).as("a dead job is not retried").isEmpty();
    }

    private void claimAndFail() {
        JobEntity job = claims.claimNextJob().orElseThrow();
        job.setPayload(JsonNodeFactory.instance.objectNode().put("shouldFail", true));
        processing.process(job);
    }
}
