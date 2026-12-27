package com.gouravks.jobqueue;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import com.gouravks.jobqueue.worker.SimulationProperties;
import com.gouravks.jobqueue.worker.WorkerProperties;

@SpringBootApplication
@EnableConfigurationProperties({ WorkerProperties.class, SimulationProperties.class })
public class BackendApplication {

	public static void main(String[] args) {
		SpringApplication.run(BackendApplication.class, args);
	}

}
