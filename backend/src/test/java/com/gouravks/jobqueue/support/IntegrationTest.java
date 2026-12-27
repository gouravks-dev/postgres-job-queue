package com.gouravks.jobqueue.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Starts the whole application with background workers off, so each test decides when a job is claimed.
 * Every test starts with an empty queue.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = {
        "jobs.worker.enabled=false",
        "jobs.simulation.work-ms=0",
        "jobs.simulation.random-failure-percent=0"
})
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, QueueDatabase.class })
public @interface IntegrationTest {
}
