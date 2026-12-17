package com.allanlewis.homelabwatchman.plan;

import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import java.util.List;
import java.util.Map;

/**
 * What planning produced: the updates it found, plus every candidate it
 * could NOT plan (resolver error, registry 429, ...) with the error message.
 *
 * A failed candidate is deliberately absent from both lists' "answers" - it
 * is neither an update nor a no-op. Callers must not treat "not in updates"
 * as "up to date" without also checking failures; that conflation is
 * exactly what let the stale-PR sweep close real PRs on a rate-limited run.
 */
public record PlanResult(List<ProposedUpdate> updates, Map<CandidateDependency, String> failures) {

    public boolean failed(CandidateDependency candidate) {
        return failures.containsKey(candidate);
    }
}
