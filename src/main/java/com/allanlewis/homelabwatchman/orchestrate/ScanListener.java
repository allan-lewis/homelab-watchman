package com.allanlewis.homelabwatchman.orchestrate;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.util.List;
import java.util.Map;

/**
 * Reports facts as ScanService discovers them, so the CLI can render its
 * existing console narrative and the scheduler can just log a summary -
 * ScanService itself knows nothing about printing. Methods fire in exactly
 * the same order the underlying work happens, so a listener that prints
 * immediately reproduces the original interleaved console output.
 */
public interface ScanListener {

    ScanListener NO_OP = new ScanListener() {
    };

    default void planned(
            List<CandidateDependency> candidates,
            Map<CandidateDependency, ProposedUpdate> byCandidate,
            List<ProposedUpdate> updates,
            Map<CandidateDependency, String> planFailures,
            boolean apply) {
    }

    default void branchesCleaned(int count) {
    }

    default void branchCleanupFailed(String message) {
    }

    default void stalePrsClosed(String identifier, int count) {
    }

    default void stalePrCleanupFailed(String identifier, String message) {
    }

    default void reconcileStarting() {
    }

    default void reconcileOutcome(UpdateGroup group, PrOutcome predicted, PrOutcome actual, PrText text) {
    }

    default void reconcileFailed(UpdateGroup group, String message) {
    }
}
