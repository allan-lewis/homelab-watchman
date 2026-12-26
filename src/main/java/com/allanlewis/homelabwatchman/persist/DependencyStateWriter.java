package com.allanlewis.homelabwatchman.persist;

import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Upserts DependencyState for every candidate from a run, not just the ones
 * with a pending update - so a future GUI has full coverage to render, not
 * just deltas.
 */
@Component
public class DependencyStateWriter {

    private final DependencyStateRepository repository;
    private final UpdatePlanner updatePlanner;

    public DependencyStateWriter(DependencyStateRepository repository, UpdatePlanner updatePlanner) {
        this.repository = repository;
        this.updatePlanner = updatePlanner;
    }

    /**
     * Rows are keyed by (identifier, repository-relative file) - see
     * RepoPaths. Rows written before that, under an absolute temp-directory
     * path, are dropped here: each one is a stale duplicate of a dependency
     * the current run re-records under its relative path.
     */
    @Transactional
    public void save(
            Path repoRoot,
            List<CandidateDependency> candidates,
            Map<CandidateDependency, ProposedUpdate> byCandidate,
            Map<CandidateDependency, PrOutcome> prOutcomesByCandidate) {
        Instant now = Instant.now();
        repository.deleteByFileStartingWith("/");

        for (CandidateDependency candidate : candidates) {
            String file = RepoPaths.relative(repoRoot, candidate.file());
            DependencyState state = repository.findByIdentifierAndFile(candidate.identifier(), file)
                    .orElseGet(DependencyState::new);

            ProposedUpdate update = byCandidate.get(candidate);
            String current = updatePlanner.describeCurrent(candidate);

            state.setIdentifier(candidate.identifier());
            state.setFile(file);
            state.setCurrentValue(current);
            // A sourceText-backed edit's newText is a whole line, not a
            // value - persist the bare version so it lines up with current.
            String latest = update == null ? current
                    : candidate.sourceText() != null ? update.newBareVersion() : update.newText();
            state.setLatestKnownValue(latest);
            state.setUpdateKind(update != null ? update.kind() : null);
            state.setLastCheckedAt(now);

            PrOutcome prOutcome = prOutcomesByCandidate.get(candidate);
            if (prOutcome != null) {
                state.setLastPrStatus(prOutcome.status().name());
                if (prOutcome.prUrl() != null) {
                    state.setLastPrUrl(prOutcome.prUrl());
                }
            }

            repository.save(state);
        }
    }
}
