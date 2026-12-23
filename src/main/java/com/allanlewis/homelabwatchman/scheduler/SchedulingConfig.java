package com.allanlewis.homelabwatchman.scheduler;

import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Scheduling infrastructure only exists in server mode - kept off the main
 * @SpringBootApplication class so the CLI path is entirely unaffected.
 *
 * Registers the scheduled scan on a JitteredCronTrigger rather than a plain
 * {@code @Scheduled(cron = ...)}: homelab.watchman.schedule.cron says
 * roughly when, homelab.watchman.schedule.jitter (default 5m, 0 disables)
 * how far either side of it each run may land.
 */
@Configuration
@Profile("server")
@EnableScheduling
public class SchedulingConfig implements SchedulingConfigurer {

    private final ScheduledScanRunner runner;
    private final ScanMetricsRecorder metricsRecorder;
    private final String cron;
    private final Duration jitter;

    public SchedulingConfig(
            ScheduledScanRunner runner,
            ScanMetricsRecorder metricsRecorder,
            @Value("${homelab.watchman.schedule.cron}") String cron,
            @Value("${homelab.watchman.schedule.jitter:5m}") Duration jitter) {
        this.runner = runner;
        this.metricsRecorder = metricsRecorder;
        this.cron = cron;
        this.jitter = jitter;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        Trigger jittered = new JitteredCronTrigger(cron, jitter, ZoneId.systemDefault(), RandomGenerator.getDefault());
        registrar.addTriggerTask(runner::runScheduledScan, context -> {
            Instant next = jittered.nextExecution(context);
            if (next != null) {
                metricsRecorder.recordNextScheduledScan(next);
            }
            return next;
        });
    }
}
