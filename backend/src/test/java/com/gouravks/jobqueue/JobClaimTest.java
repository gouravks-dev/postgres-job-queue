package com.gouravks.jobqueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.gouravks.jobqueue.model.JobEntity;
import com.gouravks.jobqueue.support.IntegrationTest;
import com.gouravks.jobqueue.support.QueueDatabase;
import com.gouravks.jobqueue.worker.JobClaimService;

@IntegrationTest
class JobClaimTest {

    private static final int MAX_RUNNING_PER_TENANT = 5;

    @Autowired
    private JobClaimService claims;

    @Autowired
    private QueueDatabase database;

    @BeforeEach
    void emptyQueue() {
        database.clear();
    }

    @Test
    void findsNothingInAnEmptyQueue() {
        assertThat(claims.claimNextJob()).isEmpty();
    }

    @Test
    void takesTheOldestJobAndLeasesItForThirtySeconds() {
        database.insertPending("tenant-a", Duration.ofMinutes(1));
        UUID oldest = database.insertPending("tenant-a", Duration.ofMinutes(2));

        Optional<JobEntity> claimed = claims.claimNextJob();

        assertThat(claimed).map(JobEntity::getId).contains(oldest);
        assertThat(database.row(oldest)).containsEntry("status", "RUNNING");
        assertThat(claimed.orElseThrow().getLeaseUntil())
                .isCloseTo(Instant.now().plusSeconds(30), within(5, ChronoUnit.SECONDS));
    }

    @Test
    void takesBackAJobWhoseLeaseExpired() {
        UUID abandoned = database.insertRunning("tenant-a", Duration.ofSeconds(-1));

        assertThat(claims.claimNextJob()).map(JobEntity::getId).contains(abandoned);
    }

    @Test
    void leavesAJobAloneWhileItsLeaseIsValid() {
        database.insertRunning("tenant-a", Duration.ofSeconds(30));

        assertThat(claims.claimNextJob()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "DONE", "DLQ" })
    void neverClaimsAFinishedJob(String status) {
        database.insertWithStatus("tenant-a", status);

        assertThat(claims.claimNextJob()).isEmpty();
    }

    /** One worker at a time. The limit under parallel claims is story JQ-203. */
    @Test
    void stopsAtTheTenantLimitButStillServesOthers() {
        for (int i = 0; i < MAX_RUNNING_PER_TENANT + 3; i++) {
            database.insertPending("busy", Duration.ofMinutes(5));
        }
        UUID other = database.insertPending("quiet");

        List<UUID> claimed = new ArrayList<>();
        claims.claimNextJob().ifPresent(job -> claimed.add(job.getId()));
        for (int i = 0; i < MAX_RUNNING_PER_TENANT + 3; i++) {
            claims.claimNextJob().ifPresent(job -> claimed.add(job.getId()));
        }

        assertThat(claimed).hasSize(MAX_RUNNING_PER_TENANT + 1).contains(other);
        assertThat(database.count("busy", "RUNNING")).isEqualTo(MAX_RUNNING_PER_TENANT);
    }

    /** The central promise of the queue. Repeated because a race may not show up on the first try. */
    @RepeatedTest(20)
    void parallelWorkersNeverClaimTheSameJobTwice() throws Exception {
        int workers = 8;
        int jobs = 60;
        List<UUID> inserted = new ArrayList<>();
        for (int i = 0; i < jobs; i++) {
            inserted.add(database.insertPending("tenant-" + i));
        }

        Queue<UUID> claimed = new ConcurrentLinkedQueue<>();
        CyclicBarrier start = new CyclicBarrier(workers);
        Instant deadline = Instant.now().plusSeconds(30);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                running.add(pool.submit(() -> {
                    start.await();
                    while (claimed.size() < jobs && Instant.now().isBefore(deadline)) {
                        claims.claimNextJob().ifPresent(job -> claimed.add(job.getId()));
                    }
                    return null;
                }));
            }
            for (Future<?> worker : running) {
                worker.get(40, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(claimed).containsExactlyInAnyOrderElementsOf(inserted);
    }
}
