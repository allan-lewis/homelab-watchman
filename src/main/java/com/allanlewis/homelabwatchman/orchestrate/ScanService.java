package com.allanlewis.homelabwatchman.orchestrate;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.ai.PrTextGenerator;
import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import com.allanlewis.homelabwatchman.persist.DependencyStateWriter;
import com.allanlewis.homelabwatchman.persist.ScanRun;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcomeWriter;
import com.allanlewis.homelabwatchman.persist.ScanRunRepository;
import com.allanlewis.homelabwatchman.plan.PlanResult;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.DependencyExtractor;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The shared scan/plan/apply/persist/metrics pipeline, used by both the CLI
 * (ScanCommand) and the scheduled server run. Reports facts via ScanListener
 * instead of printing - callers decide what, if anything, to show.
 */
@Service
public class ScanService {

    private final List<DependencyExtractor> extractors;
    private final UpdatePlanner updatePlanner;
    private final ScanRunRepository scanRunRepository;
    private final DependencyStateWriter dependencyStateWriter;
    private final ScanRunOutcomeWriter scanRunOutcomeWriter;
    private final ScanMetricsRecorder metricsRecorder;
    private final PrTextGenerator prTextGenerator;
    private final PullRequestClient pullRequestClient;
    private final Path metricsOutputPath;

    public ScanService(
            List<DependencyExtractor> extractors,
            UpdatePlanner updatePlanner,
            ScanRunRepository scanRunRepository,
            DependencyStateWriter dependencyStateWriter,
            ScanRunOutcomeWriter scanRunOutcomeWriter,
            ScanMetricsRecorder metricsRecorder,
            PrTextGenerator prTextGenerator,
            PullRequestClient pullRequestClient,
            @Value("${homelab.watchman.metrics.output-path}") String metricsOutputPath) {
        this.extractors = extractors;
        this.updatePlanner = updatePlanner;
        this.scanRunRepository = scanRunRepository;
        this.dependencyStateWriter = dependencyStateWriter;
        this.scanRunOutcomeWriter = scanRunOutcomeWriter;
        this.metricsRecorder = metricsRecorder;
        this.prTextGenerator = prTextGenerator;
        this.pullRequestClient = pullRequestClient;
        this.metricsOutputPath = Path.of(metricsOutputPath);
    }

    public ScanResult run(Path repoRoot, boolean apply, String only, ScanListener listener) {
        ScanRun scanRun = new ScanRun();
        scanRun.setStartedAt(Instant.now());

        List<CandidateDependency> candidates = extractors.stream()
                .flatMap(extractor -> extractor.extract(repoRoot).stream())
                .filter(c -> only == null || c.identifier().equals(only))
                .toList();

        PlanResult plan = updatePlanner.plan(candidates);
        List<ProposedUpdate> updates = plan.updates();
        Map<CandidateDependency, String> planFailures = plan.failures();
        Map<CandidateDependency, ProposedUpdate> byCandidate = ProposedUpdate.index(updates);

        // Everything downstream that would read "no update" as "up to date"
        // (stale-PR sweep, persisted state/outcomes) only ever sees
        // candidates that were actually resolved - a failed one has no
        // answer this run, so it's left exactly as it was.
        List<CandidateDependency> resolved = candidates.stream()
                .filter(c -> !plan.failed(c))
                .toList();

        listener.planned(candidates, byCandidate, updates, planFailures, apply);
        if (!planFailures.isEmpty()) {
            metricsRecorder.recordError(ScanMetricsRecorder.STAGE_RESOLVE, planFailures.size());
        }

        Map<CandidateDependency, PrOutcome> prOutcomes = Map.of();
        int prsOpened = 0;

        if (apply) {
            try {
                int branchesDeleted = pullRequestClient.cleanupMergedBranches();
                listener.branchesCleaned(branchesDeleted);
                metricsRecorder.recordBranchesDeleted(branchesDeleted);
            } catch (RuntimeException e) {
                metricsRecorder.recordError(ScanMetricsRecorder.STAGE_BRANCH_CLEANUP, 1);
                listener.branchCleanupFailed(e.getMessage());
            }

            closeStalePrsForUpToDateIdentifiers(candidates, plan, byCandidate, listener);

            if (!updates.isEmpty()) {
                prOutcomes = reconcileAll(repoRoot, UpdateGroup.of(updates), listener);
                // Distinct: every file in a multi-file group carries the same
                // outcome, but it's still one PR.
                prsOpened = (int) prOutcomes.values().stream()
                        .filter(o -> o.status() == PrOutcome.Status.CREATED)
                        .distinct()
                        .count();
            }
        }

        dependencyStateWriter.save(resolved, byCandidate, prOutcomes);

        scanRun.setFinishedAt(Instant.now());
        scanRun.setCandidatesFound(candidates.size());
        scanRun.setPrsOpened(prsOpened);
        scanRunRepository.save(scanRun);

        scanRunOutcomeWriter.save(scanRun, resolved, byCandidate, prOutcomes);

        Map<UpdateKind, Long> countsByKind = updates.stream()
                .collect(Collectors.groupingBy(ProposedUpdate::kind, Collectors.counting()));
        metricsRecorder.recordCandidatesByKind(countsByKind);
        metricsRecorder.recordPrsOpened(prsOpened);
        metricsRecorder.recordRunCompleted(
                Duration.between(scanRun.getStartedAt(), scanRun.getFinishedAt()),
                candidates.size(), countsByKind, planFailures.size());
        metricsRecorder.writeTo(metricsOutputPath);

        return new ScanResult(candidates, byCandidate, updates, planFailures, prOutcomes, prsOpened, scanRun);
    }

    /**
     * PR branches are per identifier, not per file, so "stale" has to be
     * decided per identifier too: only when EVERY file pinning it resolved
     * and none has a pending update. One up-to-date copy (e.g. the NixOS
     * module already on the latest homelab-metrics) must not close the PR
     * that's still bumping another copy (the linux compose template), and
     * one copy failing to resolve leaves the identifier untouched entirely.
     */
    private void closeStalePrsForUpToDateIdentifiers(
            List<CandidateDependency> candidates,
            PlanResult plan,
            Map<CandidateDependency, ProposedUpdate> byCandidate,
            ScanListener listener) {
        Set<String> identifiers = new LinkedHashSet<>();
        candidates.forEach(c -> identifiers.add(c.identifier()));

        for (String identifier : identifiers) {
            boolean anyPendingOrFailed = candidates.stream()
                    .filter(c -> c.identifier().equals(identifier))
                    .anyMatch(c -> byCandidate.containsKey(c) || plan.failed(c));
            if (anyPendingOrFailed) {
                continue;
            }
            try {
                int closed = pullRequestClient.closeStalePrs(identifier);
                listener.stalePrsClosed(identifier, closed);
                metricsRecorder.recordStalePrsClosed(closed);
            } catch (RuntimeException e) {
                metricsRecorder.recordError(ScanMetricsRecorder.STAGE_STALE_PR_CLEANUP, 1);
                listener.stalePrCleanupFailed(identifier, e.getMessage());
            }
        }
    }

    private Map<CandidateDependency, PrOutcome> reconcileAll(
            Path repoRoot, List<UpdateGroup> groups, ScanListener listener) {
        Map<CandidateDependency, PrOutcome> outcomes = new LinkedHashMap<>();

        listener.reconcileStarting();
        for (UpdateGroup group : groups) {
            try {
                reconcileOne(repoRoot, group, outcomes, listener);
            } catch (RuntimeException e) {
                // One dependency's GitHub/AI call failing (rate limit, transient
                // API error, etc.) shouldn't abort every other update in this run.
                metricsRecorder.recordError(ScanMetricsRecorder.STAGE_RECONCILE, 1);
                listener.reconcileFailed(group, e.getMessage());
            }
        }

        return outcomes;
    }

    private void reconcileOne(
            Path repoRoot, UpdateGroup group, Map<CandidateDependency, PrOutcome> outcomes, ScanListener listener) {
        PrOutcome predicted = pullRequestClient.checkStatus(repoRoot, group);
        PrOutcome outcome = predicted;
        PrText text = null;

        if (predicted.status() == PrOutcome.Status.CREATED || predicted.status() == PrOutcome.Status.UPDATED) {
            text = prTextGenerator.generate(group);
            outcome = pullRequestClient.apply(repoRoot, group, text);
        }

        listener.reconcileOutcome(group, predicted, outcome, text);
        metricsRecorder.recordPrOutcome(outcome.status());
        // Every file in the group shares the one PR, so each candidate
        // records the same outcome/URL in persisted state.
        for (ProposedUpdate member : group.members()) {
            outcomes.put(member.candidate(), outcome);
        }
    }
}
