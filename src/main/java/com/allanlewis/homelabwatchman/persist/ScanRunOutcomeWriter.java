package com.allanlewis.homelabwatchman.persist;

import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Records per-run, per-dependency outcomes so the API's run history can
 * show what actually happened each run, not just ScanRun's aggregate
 * counts. Call only after scanRun has been saved - it needs a real id to
 * use as the foreign key.
 */
@Component
public class ScanRunOutcomeWriter {

    private final ScanRunOutcomeRepository repository;

    public ScanRunOutcomeWriter(ScanRunOutcomeRepository repository) {
        this.repository = repository;
    }

    public void save(
            ScanRun scanRun,
            Path repoRoot,
            List<CandidateDependency> candidates,
            Map<CandidateDependency, ProposedUpdate> byCandidate,
            Map<CandidateDependency, PrOutcome> prOutcomesByCandidate) {
        for (CandidateDependency candidate : candidates) {
            ScanRunOutcome outcome = new ScanRunOutcome();
            outcome.setScanRun(scanRun);
            outcome.setIdentifier(candidate.identifier());
            outcome.setFile(RepoPaths.relative(repoRoot, candidate.file()));

            ProposedUpdate update = byCandidate.get(candidate);
            outcome.setUpdateKind(update != null ? update.kind() : null);

            PrOutcome prOutcome = prOutcomesByCandidate.get(candidate);
            if (prOutcome != null) {
                outcome.setPrStatus(prOutcome.status().name());
                outcome.setPrUrl(prOutcome.prUrl());
            }

            repository.save(outcome);
        }
    }
}
