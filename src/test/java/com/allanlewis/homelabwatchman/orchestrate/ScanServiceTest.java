package com.allanlewis.homelabwatchman.orchestrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.scan.DependencyExtractor;
import com.allanlewis.homelabwatchman.scan.Ecosystem;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
            "./build/test-metrics/homelab-watchman.prom", "");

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
        verify(dependencyStateWriter).save(repoRoot, List.of(candidateA), Map.of(candidateA, update), Map.of());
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
        UpdateGroup group = single(update);
        when(pullRequestClient.checkStatus(repoRoot, group)).thenReturn(predicted);
        when(prTextGenerator.generate(group)).thenReturn(text);
        when(pullRequestClient.apply(repoRoot, group, text)).thenReturn(actual);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        InOrder order = inOrder(pullRequestClient, dependencyStateWriter, scanRunRepository, scanRunOutcomeWriter);
        order.verify(pullRequestClient).cleanupMergedBranches();
        order.verify(pullRequestClient).checkStatus(repoRoot, group);
        order.verify(pullRequestClient).apply(repoRoot, group, text);
        order.verify(dependencyStateWriter).save(any(), any(), any(), any());
        order.verify(scanRunRepository).save(any());
        order.verify(scanRunOutcomeWriter).save(eq(result.scanRun()), any(), any(), any(), any());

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
        when(pullRequestClient.checkStatus(repoRoot, single(updateA))).thenThrow(new RuntimeException("boom"));
        when(pullRequestClient.checkStatus(repoRoot, single(updateB))).thenReturn(predictedB);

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

        verify(pullRequestClient, never()).closeStalePrs("a/a");
        verify(pullRequestClient).closeStalePrs("b/b");
        verify(dependencyStateWriter).save(repoRoot, List.of(candidateB), Map.of(), Map.of());
        verify(scanRunOutcomeWriter).save(any(), eq(repoRoot), eq(List.of(candidateB)), any(), any());
        assertThat(result.planFailures()).containsOnlyKeys(candidateA);
    }

    // The same image pinned in two files - the real case is
    // docker.io/allanelewis/homelab-metrics in a NixOS module and in the
    // linux tree's compose template.
    private final CandidateDependency metricsNix = new CandidateDependency(
            "docker.io/x/metrics", Path.of("nixos/metrics.nix"), "v2", "sha256:new", Ecosystem.OCI_IMAGE);
    private final CandidateDependency metricsCompose = new CandidateDependency(
            "docker.io/x/metrics", Path.of("linux/metrics.compose.yaml.j2"), "v1", "sha256:old", Ecosystem.OCI_IMAGE);

    @Test
    void anUpToDateCopyInOneFileDoesNotCloseThePrStillBumpingAnother() {
        ProposedUpdate composeBump = new ProposedUpdate(metricsCompose, UpdateKind.VERSION_BUMP,
                "docker.io/x/metrics:v1@sha256:old", "docker.io/x/metrics:v2@sha256:new", null, null, "v2");
        PrOutcome predicted = new PrOutcome(PrOutcome.Status.UNCHANGED, "https://example/pr/9");

        when(extractor.extract(repoRoot)).thenReturn(List.of(metricsNix, metricsCompose));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(composeBump), Map.of()));
        when(pullRequestClient.checkStatus(repoRoot, single(composeBump))).thenReturn(predicted);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        verify(pullRequestClient, never()).closeStalePrs(any());
        verify(pullRequestClient).checkStatus(repoRoot, single(composeBump));
        assertThat(result.prOutcomes()).containsOnlyKeys(metricsCompose);
    }

    @Test
    void twoLaggingFilesForOneIdentifierAreReconciledAsOnePr() {
        CandidateDependency nixBehind = new CandidateDependency(
                "docker.io/x/metrics", Path.of("nixos/metrics.nix"), "v1", "sha256:old", Ecosystem.OCI_IMAGE);
        ProposedUpdate nixBump = new ProposedUpdate(nixBehind, UpdateKind.VERSION_BUMP,
                "docker.io/x/metrics:v1@sha256:old", "docker.io/x/metrics:v2@sha256:new", null, null, "v2");
        ProposedUpdate composeBump = new ProposedUpdate(metricsCompose, UpdateKind.VERSION_BUMP,
                "docker.io/x/metrics:v1@sha256:old", "docker.io/x/metrics:v2@sha256:new", null, null, "v2");
        UpdateGroup group = UpdateGroup.of(List.of(nixBump, composeBump)).get(0);
        PrText text = new PrText("title", "body");
        PrOutcome created = new PrOutcome(PrOutcome.Status.CREATED, "https://example/pr/10");

        when(extractor.extract(repoRoot)).thenReturn(List.of(nixBehind, metricsCompose));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(nixBump, composeBump), Map.of()));
        when(pullRequestClient.checkStatus(repoRoot, group)).thenReturn(created);
        when(prTextGenerator.generate(group)).thenReturn(text);
        when(pullRequestClient.apply(repoRoot, group, text)).thenReturn(created);

        ScanResult result = scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        assertThat(group.members()).containsExactly(nixBump, composeBump);
        verify(pullRequestClient).apply(repoRoot, group, text);
        assertThat(result.prOutcomes()).containsEntry(nixBehind, created).containsEntry(metricsCompose, created);
        assertThat(result.prsOpened()).isEqualTo(1);
    }

    @Test
    void oneCopyFailingToResolveLeavesTheWholeIdentifierUntouchedBySweep() {
        when(extractor.extract(repoRoot)).thenReturn(List.of(metricsNix, metricsCompose));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(
                List.of(), Map.of(metricsCompose, "GET ... returned 429")));

        scanService.run(repoRoot, true, null, ScanListener.NO_OP);

        verify(pullRequestClient, never()).closeStalePrs(any());
    }

    @Test
    void scanRootScopesExtractionToThatSubdirectory(@TempDir Path checkout) throws Exception {
        Path infra = Files.createDirectory(checkout.resolve("infra"));
        when(extractor.extract(infra)).thenReturn(List.of(candidateA));
        when(updatePlanner.plan(any())).thenReturn(new PlanResult(List.of(), Map.of()));

        ScanResult result = withScanRoot("infra").run(checkout, false, null, ScanListener.NO_OP);

        assertThat(result.candidates()).containsExactly(candidateA);
        verify(extractor, never()).extract(checkout);
    }

    @Test
    void blankOrDotScanRootMeansTheRepositoryRoot(@TempDir Path checkout) {
        assertThat(withScanRoot("").resolveScanRoot(checkout)).isEqualTo(checkout);
        assertThat(withScanRoot(" ").resolveScanRoot(checkout)).isEqualTo(checkout);
        assertThat(withScanRoot(".").resolveScanRoot(checkout)).isEqualTo(checkout);
    }

    @Test
    void missingScanRootFailsTheRunInsteadOfFindingNothing(@TempDir Path checkout) {
        assertThatThrownBy(() -> withScanRoot("infra").run(checkout, false, null, ScanListener.NO_OP))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not exist");
        verify(extractor, never()).extract(any());
    }

    @Test
    void scanRootCannotEscapeTheRepository(@TempDir Path checkout) {
        assertThatThrownBy(() -> withScanRoot("../elsewhere").resolveScanRoot(checkout))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("subdirectory");
        assertThatThrownBy(() -> withScanRoot("/etc").resolveScanRoot(checkout))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("subdirectory");
    }

    private ScanService withScanRoot(String scanRoot) {
        return new ScanService(
                List.of(extractor), updatePlanner, scanRunRepository, dependencyStateWriter,
                scanRunOutcomeWriter, metricsRecorder, prTextGenerator, pullRequestClient,
                "./build/test-metrics/homelab-watchman.prom", scanRoot);
    }

    private static UpdateGroup single(ProposedUpdate update) {
        return UpdateGroup.of(List.of(update)).get(0);
    }
}
