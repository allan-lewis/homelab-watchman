package com.allanlewis.homelabwatchman.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.allanlewis.homelabwatchman.metrics.ScanMetricsRecorder;
import com.allanlewis.homelabwatchman.orchestrate.ScanResult;
import com.allanlewis.homelabwatchman.orchestrate.ScanService;
import com.allanlewis.homelabwatchman.persist.ScanRun;
import com.allanlewis.homelabwatchman.provision.RepoArchiveProvisioner;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class ScheduledScanRunnerTest {

    private final RepoArchiveProvisioner archiveProvisioner = mock(RepoArchiveProvisioner.class);
    private final ScanService scanService = mock(ScanService.class);
    private final ScanMetricsRecorder metricsRecorder = mock(ScanMetricsRecorder.class);
    private final ScheduledScanRunner runner = new ScheduledScanRunner(archiveProvisioner, scanService, metricsRecorder);

    @Test
    void provisionsRunsAndCleansUpInOrder() {
        Path repoRoot = Path.of("/tmp/extracted");
        when(archiveProvisioner.provision()).thenReturn(repoRoot);
        when(scanService.run(eq(repoRoot), eq(true), eq(null), any()))
                .thenReturn(new ScanResult(List.of(), Map.of(), List.of(), Map.of(), Map.of(), 0, new ScanRun()));

        runner.runScheduledScan();

        InOrder order = inOrder(archiveProvisioner, scanService);
        order.verify(archiveProvisioner).provision();
        order.verify(scanService).run(eq(repoRoot), eq(true), eq(null), any());
        order.verify(archiveProvisioner).cleanup(repoRoot);
    }

    @Test
    void cleansUpEvenWhenTheScanThrows() {
        Path repoRoot = Path.of("/tmp/extracted");
        when(archiveProvisioner.provision()).thenReturn(repoRoot);
        when(scanService.run(eq(repoRoot), eq(true), eq(null), any())).thenThrow(new RuntimeException("boom"));

        runner.runScheduledScan();

        verify(archiveProvisioner).cleanup(repoRoot);
        verify(metricsRecorder).recordRunFailed(ScanMetricsRecorder.STAGE_SCAN);
    }

    @Test
    void neverCleansUpWithANullPathWhenProvisioningItselfFails() {
        when(archiveProvisioner.provision()).thenThrow(new RuntimeException("download failed"));

        runner.runScheduledScan();

        verify(archiveProvisioner, never()).cleanup(any());
        verify(metricsRecorder).recordRunFailed(ScanMetricsRecorder.STAGE_PROVISION);
    }

    @Test
    void aSuccessfulRunRecordsNoRunFailure() {
        Path repoRoot = Path.of("/tmp/extracted");
        when(archiveProvisioner.provision()).thenReturn(repoRoot);
        when(scanService.run(eq(repoRoot), eq(true), eq(null), any()))
                .thenReturn(new ScanResult(List.of(), Map.of(), List.of(), Map.of(), Map.of(), 0, new ScanRun()));

        runner.runScheduledScan();

        verify(metricsRecorder, never()).recordRunFailed(any());
    }
}
