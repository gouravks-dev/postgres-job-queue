package com.gouravks.jobqueue.worker;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Controls the simulated job. Tests set both values to zero so results do not depend on time or chance.
 *
 * @param workMs               how long a job takes, in milliseconds
 * @param randomFailurePercent chance from 0 to 100 that a job fails without being asked to
 */
@ConfigurationProperties(prefix = "jobs.simulation")
public record SimulationProperties(
        @DefaultValue("2000") long workMs,
        @DefaultValue("10") int randomFailurePercent) {
}
