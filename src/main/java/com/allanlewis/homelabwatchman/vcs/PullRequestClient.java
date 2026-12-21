package com.allanlewis.homelabwatchman.vcs;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import java.nio.file.Path;

/**
 * Idempotent: safe to call every run for every pending update. Works on
 * an UpdateGroup - every lagging file for one identifier - so one PR
 * covers every file that pins it. One stable branch per (identifier, kind) means a newer value supersedes an older
 * one in place (same PR, force-pushed branch) rather than piling up a new
 * PR each time - e.g. an open v1->v2 PR becomes v1->v3 in place once v3 is
 * released, instead of leaving a stale v1->v2 PR next to a new one.
 *
 * Split into two calls so callers only draft AI text (a real cost) when
 * something will actually change: checkStatus() is a cheap, read-only
 * GitHub lookup; apply() does the actual write and is only meant to be
 * called when checkStatus() returned CREATED or UPDATED.
 */
public interface PullRequestClient {

    PrOutcome checkStatus(Path repoRoot, UpdateGroup group);

    PrOutcome apply(Path repoRoot, UpdateGroup group, PrText text);

    /**
     * Deletes the head branch for any of our merged PRs whose branch still
     * exists - independent of what's currently pending, since a merged
     * dependency's identifier won't appear in this run's candidates at
     * all. Matches Renovate's own behavior: this repo's "automatically
     * delete head branches" setting is off, so Renovate must be doing the
     * same thing itself. Returns the number of branches deleted.
     */
    int cleanupMergedBranches();

    /**
     * An identifier with no pending update in ANY file that pins it (and no
     * file that failed to resolve) means UpdatePlanner looked and found
     * every copy already current - so any still-open PR for either branch kind on
     * this identifier is stale by definition, no matter how it got that
     * way (merged by a different path, hand-edited, etc. - exactly what
     * happened to twingate/connector: main moved on independently of the
     * open PR proposing the same bump). Closes any found, with a comment
     * explaining why. Returns the number closed.
     */
    int closeStalePrs(String identifier);

    record PrOutcome(Status status, String prUrl) {

        public enum Status {
            /** No PR existed for this (identifier, kind); checkStatus() says one would be opened. */
            CREATED,
            /** An open PR existed but targeted an older value; would be force-pushed + retitled in place. */
            UPDATED,
            /** An open PR already targets exactly what's being proposed; nothing to do. */
            UNCHANGED,
            /** A closed (not merged) PR already proposed this exact value - respecting that rejection. */
            SKIPPED_REJECTED
        }
    }
}
