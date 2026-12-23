package com.allanlewis.homelabwatchman.scheduler;

import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import com.allanlewis.homelabwatchman.orchestrate.ScanListener;
import com.allanlewis.homelabwatchman.orchestrate.ScanResult;
import com.allanlewis.homelabwatchman.orchestrate.ScanService;
import com.allanlewis.homelabwatchman.provision.RepoArchiveProvisioner;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Runs unattended on a (jittered) cron, always applying (creates/updates PRs, no
 * dry-run) against a fresh checkout of the base branch. Broad exception
 * handling so one bad run (download failure, GitHub API outage) never
 * stops future scheduled invocations.
 */
@Component
@Profile("server")
public class ScheduledScanRunner {

    private static final Logger log = LoggerFactory.getLogger(ScheduledScanRunner.class);

    private final RepoArchiveProvisioner archiveProvisioner;
    private final ScanService scanService;
    private final ScanMetricsRecorder metricsRecorder;

    public ScheduledScanRunner(
            RepoArchiveProvisioner archiveProvisioner, ScanService scanService, ScanMetricsRecorder metricsRecorder) {
        this.archiveProvisioner = archiveProvisioner;
        this.scanService = scanService;
        this.metricsRecorder = metricsRecorder;
    }

    /** Invoked by SchedulingConfig on a JitteredCronTrigger. */
    public void runScheduledScan() {
        log.info("Starting scheduled scan");
        Path repoRoot = null;
        // Which stage a run-killing exception came from, for errors_total.
        String stage = ScanMetricsRecorder.STAGE_PROVISION;
        try {
            repoRoot = archiveProvisioner.provision();
            stage = ScanMetricsRecorder.STAGE_SCAN;
            ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);
            result.planFailures().forEach((candidate, message) ->
                    log.warn("Could not resolve {} - left untouched this run: {}", candidate.identifier(), message));
            log.info("Scheduled scan finished: {} candidates, {} failed to resolve, {} PR(s) opened",
                    result.candidates().size(), result.planFailures().size(), result.prsOpened());
        } catch (Exception e) {
            log.error("Scheduled scan failed", e);
            metricsRecorder.recordRunFailed(stage);
        } finally {
            if (repoRoot != null) {
                archiveProvisioner.cleanup(repoRoot);
            }
        }
    }
}
