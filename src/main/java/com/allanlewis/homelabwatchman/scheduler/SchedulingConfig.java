package com.allanlewis.homelabwatchman.scheduler;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scheduling infrastructure only exists in server mode - kept off the main
 * @SpringBootApplication class so the CLI path is entirely unaffected.
 */
@Configuration
@Profile("server")
@EnableScheduling
public class SchedulingConfig {
}
