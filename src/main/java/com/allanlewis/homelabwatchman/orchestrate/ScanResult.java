package com.allanlewis.homelabwatchman.orchestrate;

import com.allanlewis.homelabwatchman.persist.ScanRun;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.util.List;
import java.util.Map;

public record ScanResult(
        List<CandidateDependency> candidates,
        Map<CandidateDependency, ProposedUpdate> byCandidate,
        List<ProposedUpdate> updates,
        Map<CandidateDependency, String> planFailures,
        Map<CandidateDependency, PrOutcome> prOutcomes,
        int prsOpened,
        ScanRun scanRun) {
}
