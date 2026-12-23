package com.allanlewis.homelabwatchman.metrics;

import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * Every homelab_watchman_* metric lives here. Server mode serves them live
 * on GET /api/metrics (api.MetricsController); every run - CLI or
 * scheduled - also writes them to a textfile-collector file (writeTo).
 *
 * Counters are cumulative for the process (one run for the CLI, the
 * container's lifetime in server mode); last_run_* gauges describe only the
 * most recent completed run. Every labelled series that alerting depends on
 * - errors_total per stage especially - is registered at zero up front, so
 * increase()/rate() see the very first error instead of a series that
 * only starts existing at 1.
 */
@Component
public class ScanMetricsRecorder {

    /** A dependency couldn't be resolved against its registry/upstream (one per candidate). */
    public static final String STAGE_RESOLVE = "resolve";
    /** Opening/updating one PR (GitHub or AI drafting) failed (one per update group). */
    public static final String STAGE_RECONCILE = "reconcile";
    public static final String STAGE_BRANCH_CLEANUP = "branch_cleanup";
    public static final String STAGE_STALE_PR_CLEANUP = "stale_pr_cleanup";
    /** Scheduled run only: downloading/extracting the repo zipball failed. */
    public static final String STAGE_PROVISION = "provision";
    /** Scheduled run only: the scan itself threw (persistence, metrics, anything unexpected). */
    public static final String STAGE_SCAN = "scan";

    static final List<String> STAGES = List.of(
            STAGE_RESOLVE, STAGE_RECONCILE, STAGE_BRANCH_CLEANUP, STAGE_STALE_PR_CLEANUP,
            STAGE_PROVISION, STAGE_SCAN);

    private final PrometheusMeterRegistry registry;

    private final AtomicLong lastRunTimestampSeconds = new AtomicLong();
    private final AtomicLong lastFailureTimestampSeconds = new AtomicLong();
    private final AtomicLong nextScheduledScanTimestampSeconds = new AtomicLong();
    private final AtomicLong lastRunCandidates = new AtomicLong();
    private final AtomicLong lastRunResolveFailures = new AtomicLong();
    private final Map<UpdateKind, AtomicLong> lastRunUpdates = new EnumMap<>(UpdateKind.class);
    private final Timer runDuration;

    public ScanMetricsRecorder(PrometheusMeterRegistry registry) {
        this.registry = registry;

        registry.gauge("homelab_watchman_last_run_timestamp_seconds", lastRunTimestampSeconds);
        Gauge.builder("homelab_watchman_last_failure_timestamp_seconds", lastFailureTimestampSeconds, AtomicLong::get)
                .description("When a scheduled run last failed outright (0 = never, this process)")
                .register(registry);
        Gauge.builder("homelab_watchman_next_scheduled_scan_timestamp_seconds",
                        nextScheduledScanTimestampSeconds, AtomicLong::get)
                .description("When the next scheduled scan will start, jitter included (server mode)")
                .register(registry);
        Gauge.builder("homelab_watchman_last_run_candidates", lastRunCandidates, AtomicLong::get)
                .description("Dependencies in scope in the last completed run")
                .register(registry);
        Gauge.builder("homelab_watchman_last_run_resolve_failures", lastRunResolveFailures, AtomicLong::get)
                .description("Dependencies that failed to resolve in the last completed run")
                .register(registry);
        for (UpdateKind kind : UpdateKind.values()) {
            AtomicLong value = new AtomicLong();
            lastRunUpdates.put(kind, value);
            Gauge.builder("homelab_watchman_last_run_updates", value, AtomicLong::get)
                    .description("Pending updates found in the last completed run")
                    .tag("kind", kind.name())
                    .register(registry);
        }

        runDuration = Timer.builder("homelab_watchman_run_duration")
                .description("Wall-clock time of each completed scan (resolve + reconcile + persist)")
                .register(registry);

        STAGES.forEach(this::errors);
        for (String outcome : List.of("completed", "failed")) {
            runs(outcome);
        }
        for (PrOutcome.Status status : PrOutcome.Status.values()) {
            prOutcomes(status);
        }
        staleClosed();
        branchesDeleted();
    }

    public void recordCandidatesByKind(Map<UpdateKind, Long> countsByKind) {
        for (UpdateKind kind : UpdateKind.values()) {
            Counter.builder("homelab_watchman_candidates_total")
                    .tag("kind", kind.name())
                    .register(registry)
                    .increment(countsByKind.getOrDefault(kind, 0L));
        }
    }

    public void recordPrsOpened(int count) {
        Counter.builder("homelab_watchman_prs_opened_total").register(registry).increment(count);
    }

    public void recordError(String stage, int count) {
        errors(stage).increment(count);
    }

    public void recordPrOutcome(PrOutcome.Status status) {
        prOutcomes(status).increment();
    }

    public void recordStalePrsClosed(int count) {
        staleClosed().increment(count);
    }

    public void recordBranchesDeleted(int count) {
        branchesDeleted().increment(count);
    }

    public void recordRunCompleted(
            Duration duration, int candidates, Map<UpdateKind, Long> updatesByKind, int resolveFailures) {
        runs("completed").increment();
        runDuration.record(duration);
        lastRunCandidates.set(candidates);
        lastRunResolveFailures.set(resolveFailures);
        lastRunUpdates.forEach((kind, value) -> value.set(updatesByKind.getOrDefault(kind, 0L)));
    }

    /** A scheduled run that never completed at all - see STAGE_PROVISION/STAGE_SCAN. */
    public void recordRunFailed(String stage) {
        runs("failed").increment();
        errors(stage).increment();
        lastFailureTimestampSeconds.set(Instant.now().getEpochSecond());
    }

    public void recordNextScheduledScan(Instant at) {
        nextScheduledScanTimestampSeconds.set(at.getEpochSecond());
    }

    public void writeTo(Path outputPath) {
        lastRunTimestampSeconds.set(System.currentTimeMillis() / 1000);

        try {
            Files.createDirectories(outputPath.getParent());
            Files.writeString(outputPath, registry.scrape());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Counter errors(String stage) {
        return Counter.builder("homelab_watchman_errors_total")
                .description("Errors by pipeline stage")
                .tag("stage", stage)
                .register(registry);
    }

    private Counter runs(String outcome) {
        return Counter.builder("homelab_watchman_runs_total")
                .description("Scans by outcome: completed (possibly with per-dependency errors) or failed outright")
                .tag("outcome", outcome)
                .register(registry);
    }

    private Counter prOutcomes(PrOutcome.Status status) {
        return Counter.builder("homelab_watchman_pr_outcomes_total")
                .description("Reconciled PRs by outcome, one per PR (not per file)")
                .tag("status", status.name())
                .register(registry);
    }

    private Counter staleClosed() {
        return Counter.builder("homelab_watchman_stale_prs_closed_total")
                .description("Open watchman PRs closed because their dependency is now up to date")
                .register(registry);
    }

    private Counter branchesDeleted() {
        return Counter.builder("homelab_watchman_branches_deleted_total")
                .description("Leftover branches of merged watchman PRs deleted")
                .register(registry);
    }
}
