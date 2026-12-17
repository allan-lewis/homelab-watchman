package com.allanlewis.homelabwatchman.orchestrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.ai.PrTextGenerator;
import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import com.allanlewis.homelabwatchman.persist.DependencyStateWriter;
import com.allanlewis.homelabwatchman.persist.ScanRunOutcomeWriter;
import com.allanlewis.homelabwatchman.persist.ScanRunRepository;
import com.allanlewis.homelabwatchman.plan.PlanResult;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.DependencyExtractor;
import com.allanlewis.homelabwatchman.scan.Ecosystem;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Covers ScanService's control flow with mocked collaborators, no Spring
 * context - matching this project's existing test convention. ScanRun has
 * no id setter (production code relies on Hibernate to assign it on save),
 * so the apply-path test proves "outcome rows are written after scanRun is
 * saved" via InOrder verification rather than asserting a fabricated id.
 */
class ScanServiceTest {

    private final DependencyExtractor extractor = mock(DependencyExtractor.class);
    private final UpdatePlanner updatePlanner = mock(UpdatePlanner.class);
    private final ScanRunRepository scanRunRepository = mock(ScanRunRepository.class);
    private final DependencyStateWriter dependencyStateWriter = mock(DependencyStateWriter.class);
    private final ScanRunOutcomeWriter scanRunOutcomeWriter = mock(ScanRunOutcomeWriter.class);
    private final ScanMetricsRecorder metricsRecorder = mock(ScanMetricsRecorder.class);
    private final PrTextGenerator prTextGenerator = mock(PrTextGenerator.class);
    private final PullRequestClient pullRequestClient = mock(PullRequestClient.class);

    private final ScanService scanService = new ScanService(
            List.of(extractor), updatePlanner, scanRunRepository, dependencyStateWriter,
            scanRunOutcomeWriter, metricsRecorder, prTextGenerator, pullRequestClient,
            "./build/test-metrics/homelab-watchman.prom");

    private final Path repoRoot = Path.of("/tmp/does-not-matter");

    private final CandidateDependency candidateA = new CandidateDependency(
            "a/a", Path.of("a.nix"), "1.0.0", null, Ecosystem.OCI_IMAGE);
    private final CandidateDependency candidateB = new CandidateDependency(
            "b/b", Path.of("b.nix"), "2.0.0", null, Ecosystem.OCI_IMAGE);

    @Test
    void onlyFilterScopesCandidatesToTheMatchingIdentifier() {
        when(extractor.extract(repoRoot)).thenReturn(List.of(candidateA, candidateB));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(), Map.of()));

        ScanResult result = scanService.run(repoRoot, false, "a/a", ScanListener.NO_OP);

        assertThat(result.candidates()).containsExactly(candidateA);
    }

    @Test
    void dryRunNeverTouchesPullRequestClientWriteMethods() {
        ProposedUpdate update = new ProposedUpdate(
                candidateA, UpdateKind.VERSION_BUMP, "a/a:1.0.0", "a/a:1.1.0", null, null, "1.1.0");
        when(extractor.extract(repoRoot)).thenReturn(List.of(candidateA));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(update), Map.of()));

        scanService.run(repoRoot, false, null, ScanListener.NO_OP);

        verify(pullRequestClient, never()).cleanupMergedBranches();
        verify(pullRequestClient, never()).closeStalePrs(any());
        verify(pullRequestClient, never()).checkStatus(any(), any());
        verify(pullRequestClient, never()).apply(any(), any(), any());
        verify(dependencyStateWriter).save(List.of(candidateA), Map.of(candidateA, update), Map.of());
    }

    @Test
    void applyRunsCleanupThenReconcileThenPersistsOutcomesAfterScanRunIsSaved() {
        ProposedUpdate update = new ProposedUpdate(
                candidateA, UpdateKind.VERSION_BUMP, "a/a:1.0.0", "a/a:1.1.0", null, null, "1.1.0");
        PrOutcome predicted = new PrOutcome(PrOutcome.Status.CREATED, null);
        PrText text = new PrText("title", "body");
        PrOutcome actual = new PrOutcome(PrOutcome.Status.CREATED, "https://example/pr/1");

        when(extractor.extract(repoRoot)).thenReturn(List.of(candidateA));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(update), Map.of()));
        when(pullRequestClient.cleanupMergedBranches()).thenReturn(0);
        when(pullRequestClient.checkStatus(repoRoot, update)).thenReturn(predicted);
        when(prTextGenerator.generate(update)).thenReturn(text);
        when(pullRequestClient.apply(repoRoot, update, text)).thenReturn(actual);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        InOrder order = inOrder(pullRequestClient, dependencyStateWriter, scanRunRepository, scanRunOutcomeWriter);
        order.verify(pullRequestClient).cleanupMergedBranches();
        order.verify(pullRequestClient).checkStatus(repoRoot, update);
        order.verify(pullRequestClient).apply(repoRoot, update, text);
        order.verify(dependencyStateWriter).save(any(), any(), any());
        order.verify(scanRunRepository).save(any());
        order.verify(scanRunOutcomeWriter).save(eq(result.scanRun()), any(), any(), any());

        assertThat(result.prsOpened()).isEqualTo(1);
    }

    @Test
    void oneFailedReconcileDoesNotAbortTheRun() {
        ProposedUpdate updateA = new ProposedUpdate(
                candidateA, UpdateKind.VERSION_BUMP, "a/a:1.0.0", "a/a:1.1.0", null, null, "1.1.0");
        ProposedUpdate updateB = new ProposedUpdate(
                candidateB, UpdateKind.VERSION_BUMP, "b/b:2.0.0", "b/b:2.1.0", null, null, "2.1.0");
        PrOutcome predictedB = new PrOutcome(PrOutcome.Status.UNCHANGED, "https://example/pr/2");

        when(extractor.extract(repoRoot)).thenReturn(List.of(candidateA, candidateB));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(updateA, updateB), Map.of()));
        when(pullRequestClient.cleanupMergedBranches()).thenReturn(0);
        when(pullRequestClient.checkStatus(repoRoot, updateA)).thenThrow(new RuntimeException("boom"));
        when(pullRequestClient.checkStatus(repoRoot, updateB)).thenReturn(predictedB);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        assertThat(result.prOutcomes()).containsEntry(candidateB, predictedB);
        assertThat(result.prOutcomes()).doesNotContainKey(candidateA);
    }

    @Test
    void aCandidateThatFailedToResolveIsNeverTreatedAsUpToDate() {
        // Regression test for the deneb incident: a registry 429 used to
        // surface as "no update", which made the stale-PR sweep close real
        // open PRs (sonarr #696, radarr #701) and then block those digests
        // as SKIPPED_REJECTED. A failed candidate must be skipped by the
        // sweep and left out of persisted state entirely, while a genuinely
        // up-to-date candidate in the same run is still swept as before.
        when(extractor.extract(repoRoot)).thenReturn(List.of(candidateA, candidateB));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(
                List.of(), Map.of(candidateA, "GET https://ghcr.io/v2/a/a/manifests/1.0.0 returned 429")));
        when(pullRequestClient.cleanupMergedBranches()).thenReturn(0);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        verify(pullRequestClient, never()).closeStalePrs(candidateA);
        verify(pullRequestClient).closeStalePrs(candidateB);
        verify(dependencyStateWriter).save(List.of(candidateB), Map.of(), Map.of());
        verify(scanRunOutcomeWriter).save(any(), eq(List.of(candidateB)), any(), any());
        assertThat(result.planFailures()).containsOnlyKeys(candidateA);
    }
}
