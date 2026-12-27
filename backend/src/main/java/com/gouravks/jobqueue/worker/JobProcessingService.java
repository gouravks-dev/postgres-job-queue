package com.gouravks.jobqueue.worker;

import com.gouravks.jobqueue.model.JobEntity;
import com.gouravks.jobqueue.repository.JobRepository;
import com.gouravks.jobqueue.service.JobSummaryService;
import com.gouravks.jobqueue.ws.WsPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import java.util.Random;
import com.gouravks.jobqueue.metrics.JobMetrics;

@Service
public class JobProcessingService {

    private final JobRepository jobRepository;
    private final Random random = new Random();
    private static final Logger log = LoggerFactory.getLogger(JobProcessingService.class);
    private final WsPublisher wsPublisher;
    private final JobSummaryService jobSummaryService;
    private final JobMetrics jobMetrics;
    private final SimulationProperties simulation;

    public JobProcessingService(JobRepository jobRepository, WsPublisher wsPublisher,
            JobSummaryService jobSummaryService, JobMetrics jobMetrics, SimulationProperties simulation) {
        this.jobRepository = jobRepository;
        this.wsPublisher = wsPublisher;
        this.jobSummaryService = jobSummaryService;
        this.jobMetrics = jobMetrics;
        this.simulation = simulation;
    }

    public void process(JobEntity job) {
        try {
            wsPublisher.publishJobUpdate(job);
            // 1) Simulate execution time
            simulateWork(job);

            // 2) Mark DONE
            jobRepository.markJobAsDone(job.getId());
            jobMetrics.incCompleted();

            // 3) Broadcast DONE update
            job.setStatus(com.gouravks.jobqueue.model.JobStatus.DONE);
            job.setLeaseUntil(null);
            job.setLastError(null);

            wsPublisher.publishJobUpdate(job);

            // 4) Broadcast updated summary for that tenant
            wsPublisher.publishSummaryUpdate(job.getTenantId(),
                    jobSummaryService.getSummaryForTenant(job.getTenantId()));

        } catch (Exception e) {
            handleFailure(job, e);
            wsPublisher.publishJobUpdate(job);
            wsPublisher.publishSummaryUpdate(job.getTenantId(),
                    jobSummaryService.getSummaryForTenant(job.getTenantId()));
        }
    }

    private void simulateWork(JobEntity job) throws Exception {
        JsonNode payload = job.getPayload();
        log.info("Processing job jobId={} tenantId={} payload={}", job.getId(), job.getTenantId(), payload);

        // Optional: fail based on payload flag
        boolean shouldFail = payload.has("shouldFail") && payload.get("shouldFail").asBoolean(false);

        // Optional: random failure if not explicitly controlled
        boolean randomFail = random.nextInt(100) < simulation.randomFailurePercent();

        // Simulate work time
        Thread.sleep(simulation.workMs());

        log.info("Job processed jobId={} tenantId={} payload={}", job.getId(), job.getTenantId(), payload);

        if (shouldFail || randomFail) {
            throw new RuntimeException("Simulated job failure (shouldFail=" + shouldFail + ")");
        }
    }

    private void handleFailure(JobEntity job, Exception e) {
        int nextAttempts = job.getAttempts() + 1;
        String errorMsg = e.getMessage();

        boolean shouldMoveToDlq = nextAttempts >= job.getMaxAttempts();

        if (shouldMoveToDlq) {
            jobRepository.markJobAfterFailure(job.getId(), "DLQ", nextAttempts, errorMsg);
            job.setStatus(com.gouravks.jobqueue.model.JobStatus.DLQ);
            job.setAttempts(nextAttempts);
            job.setLastError(errorMsg);
            job.setLeaseUntil(null);
            log.error("Job moved to DLQ jobId={} after {} attempts", job.getId(), nextAttempts);
            jobMetrics.incDlq();
        } else {
            // You may choose to mark FAILED first, then PENDING.
            // For simplicity we go directly back to PENDING.
            jobRepository.markJobAfterFailure(job.getId(), "PENDING", nextAttempts, errorMsg);
            job.setStatus(com.gouravks.jobqueue.model.JobStatus.PENDING);
            job.setAttempts(nextAttempts);
            job.setLastError(errorMsg);
            job.setLeaseUntil(null);
            log.warn("Job failed jobId={} attempt={} error={}", job.getId(), nextAttempts, errorMsg);
            jobMetrics.incFailed();
            jobMetrics.incRetried();
        }
    }
}
