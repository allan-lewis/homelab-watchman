package com.allanlewis.homelabwatchman.vcs;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome.Status;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class GitHubPullRequestClient implements PullRequestClient {

    private static final String LABEL = "watchman";

    private final GitHubApi api;
    private final String baseBranch;

    public GitHubPullRequestClient(GitHubApi api, @Value("${homelab.watchman.github.base-branch:main}") String baseBranch) {
        this.api = api;
        this.baseBranch = baseBranch;
    }

    @Override
    public PrOutcome checkStatus(Path repoRoot, UpdateGroup group) {
        group.requireSingleTarget();
        String branch = branchName(group.identifier(), group.kind());

        Optional<GitHubApi.PullRequest> openPr = api.findOpenPrByBranch(branch);
        if (openPr.isPresent()) {
            // Every lagging file has to already carry its new text on the
            // branch - a PR that covers only some of them (e.g. opened
            // before a second file started pinning this identifier) is
            // UPDATED, not UNCHANGED.
            boolean alreadyCurrent = group.members().stream().allMatch(member ->
                    api.getFileContent(relativePath(repoRoot, member), branch)
                            .map(f -> f.content().contains(member.newText()))
                            .orElse(false));
            return alreadyCurrent
                    ? new PrOutcome(Status.UNCHANGED, openPr.get().htmlUrl())
                    : new PrOutcome(Status.UPDATED, openPr.get().htmlUrl());
        }

        if (wasPreviouslyRejected(branch, group.primary())) {
            return new PrOutcome(Status.SKIPPED_REJECTED, null);
        }

        return new PrOutcome(Status.CREATED, null);
    }

    /** Only call when checkStatus() returned CREATED or UPDATED. */
    @Override
    public PrOutcome apply(Path repoRoot, UpdateGroup group, PrText text) {
        group.requireSingleTarget();
        String branch = branchName(group.identifier(), group.kind());

        Optional<GitHubApi.PullRequest> openPr = api.findOpenPrByBranch(branch);
        resetBranchToBaseAndApplyEdits(repoRoot, branch, group, text);

        PrOutcome outcome;
        if (openPr.isPresent()) {
            api.updatePr(openPr.get().number(), text.title(), text.body());
            // The ref reset above doesn't trigger GitHub's PR synchronize
            // event (confirmed live - the diff stayed stale indefinitely
            // without this), so force a resync or reviewers would see a
            // stale diff for an already-open PR we just updated in place.
            api.resyncPr(openPr.get().number());
            outcome = new PrOutcome(Status.UPDATED, openPr.get().htmlUrl());
        } else {
            GitHubApi.PullRequest pr = api.createPr(branch, baseBranch, text.title(), text.body());
            api.ensureLabelExists(LABEL);
            api.addLabel(pr.number(), LABEL);
            outcome = new PrOutcome(Status.CREATED, pr.htmlUrl());
        }

        if (group.kind() == UpdateKind.VERSION_BUMP) {
            supersedeDigestRefresh(group);
        }

        return outcome;
    }

    @Override
    public int cleanupMergedBranches() {
        int deleted = 0;
        for (long number : api.findMergedPrNumbers(LABEL)) {
            String branch = api.getPr(number).head().ref();

            // Branch names are stable per (identifier, kind) and get reused
            // by later proposals once a merged PR's branch is gone - a
            // merged PR matches this search forever, so on every later run
            // its head.ref() can point at a branch that now belongs to a
            // brand new, currently open PR. Deleting that branch would
            // auto-close the open PR as a GitHub side effect of removing
            // its head ref - confirmed live: this destroyed a freshly
            // created, legitimate sonarr digest-refresh PR. Never delete a
            // branch that's currently in use by an open PR, no matter which
            // merged PR historically used the same name.
            if (api.findOpenPrByBranch(branch).isPresent()) {
                continue;
            }

            if (api.deleteBranchIfExists(branch)) {
                deleted++;
            }
        }
        return deleted;
    }

    @Override
    public int closeStalePrs(String identifier) {
        int closed = 0;
        for (UpdateKind kind : UpdateKind.values()) {
            String branch = branchName(identifier, kind);
            Optional<GitHubApi.PullRequest> openPr = api.findOpenPrByBranch(branch);
            if (openPr.isPresent()) {
                api.addComment(openPr.get().number(),
                        "Closing: " + identifier + " is already up to date on " + baseBranch + ".");
                api.closePr(openPr.get().number());
                api.deleteBranchIfExists(branch);
                closed++;
            }
        }
        return closed;
    }

    /**
     * One commit per file, all on the freshly reset branch. Every member's
     * oldText is checked before anything is written for that file, so a
     * file whose content drifted from what was scanned fails loudly rather
     * than half-applying.
     */
    private void resetBranchToBaseAndApplyEdits(Path repoRoot, String branch, UpdateGroup group, PrText text) {
        String baseSha = api.getBranchSha(baseBranch);
        api.createOrResetBranch(branch, baseSha);

        for (Path file : group.files()) {
            String relativePath = repoRoot.relativize(file).toString();
            GitHubApi.FileContent content = api.getFileContent(relativePath, branch)
                    .orElseThrow(() -> new IllegalStateException("File not found on " + baseBranch + ": " + relativePath));

            String newContent = content.content();
            for (ProposedUpdate member : group.membersIn(file)) {
                if (!newContent.contains(member.oldText())) {
                    throw new IllegalStateException(
                            "Expected text not found in " + relativePath + " on " + baseBranch + ": " + member.oldText());
                }
                newContent = newContent.replace(member.oldText(), member.newText());
            }
            api.putFileContent(relativePath, branch, newContent, content.sha(), text.title());
        }
    }

    private static String relativePath(Path repoRoot, ProposedUpdate member) {
        return repoRoot.relativize(member.file()).toString();
    }

    /**
     * A version bump makes any still-open digest-refresh PR for the same
     * identifier moot: merging it would pin a tag that's about to be
     * replaced anyway, and once the version-bump PR merges, the
     * digest-refresh diff no longer applies. Close it with a trail.
     */
    private void supersedeDigestRefresh(UpdateGroup versionBump) {
        String digestBranch = branchName(versionBump.identifier(), UpdateKind.DIGEST_REFRESH);
        api.findOpenPrByBranch(digestBranch).ifPresent(pr -> {
            api.addComment(pr.number(), "Superseded by a version bump to " + versionBump.primary().newBareVersion() + ".");
            api.closePr(pr.number());
        });
    }

    /**
     * GitHub's "closed" state covers both merged and rejected PRs - check
     * mergedAt directly rather than inferring from file content. Inferring
     * ("if merged, the file would already show it, so it can't still be
     * proposed") breaks the moment the local checkout lags behind the
     * remote base branch at all, which is a real, not-rare case: it's
     * exactly what happened testing this against a checkout sitting on a
     * feature branch a couple commits behind main.
     *
     * The marker checked for must uniquely identify *this* proposed value,
     * not just the dependency. newBareVersion() is the tag for a
     * DIGEST_REFRESH - invariant across every digest refresh for that tag -
     * so matching on it would treat one rejected digest as a rejection of
     * every future digest forever, now that titles always embed the tag.
     * The digest itself is the only thing that actually varies.
     */
    private boolean wasPreviouslyRejected(String branch, ProposedUpdate update) {
        String marker = update.kind() == UpdateKind.DIGEST_REFRESH ? update.newDigestShort() : update.newBareVersion();
        List<GitHubApi.PullRequest> closed = api.findPrsByBranch(branch, "closed");
        return closed.stream()
                .filter(pr -> !pr.isMerged())
                .anyMatch(pr -> pr.title() != null && pr.title().contains(marker));
    }

    private String branchName(String identifier, UpdateKind kind) {
        String slug = identifier.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        String kindSegment = kind == UpdateKind.VERSION_BUMP ? "version-bump" : "digest-refresh";
        return "watchman/" + kindSegment + "/" + slug;
    }
}
