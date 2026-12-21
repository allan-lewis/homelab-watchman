package com.allanlewis.homelabwatchman.cli;

import com.allanlewis.homelabwatchman.ai.PrText;
import com.allanlewis.homelabwatchman.orchestrate.ScanListener;
import com.allanlewis.homelabwatchman.orchestrate.ScanService;
import com.allanlewis.homelabwatchman.plan.ProposedUpdate;
import com.allanlewis.homelabwatchman.plan.UpdateGroup;
import com.allanlewis.homelabwatchman.plan.UpdateKind;
import com.allanlewis.homelabwatchman.plan.UpdatePlanner;
import com.allanlewis.homelabwatchman.provision.RepoArchiveProvisioner;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import com.allanlewis.homelabwatchman.vcs.PullRequestClient.PrOutcome;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Entry point for `java -jar homelab-watchman.jar scan`. Always scans a
 * fresh copy of the base branch fetched from GitHub (via
 * RepoArchiveProvisioner, shared with the scheduled server run) - no local
 * checkout involved, so there's no branch to juggle.
 *
 * Dry-run by default: reports what would change, opens nothing. --apply
 * drafts PR text via AI and actually reconciles PRs via vcs (idempotent:
 * creates, updates an existing one in place, skips a previously-rejected
 * target, or no-ops if already current).
 *
 * Default output is one concise line per candidate in scope: "no-op", a
 * bare old->new version, or "digest refresh". --verbose/-v instead prints
 * full old/new refs (registry, tag, digest) for every candidate with a
 * pending update.
 */
@Component
@Profile("!server")
public class ScanCommand implements CommandLineRunner, ScanListener {

    private final ScanService scanService;
    private final UpdatePlanner updatePlanner;
    private final RepoArchiveProvisioner archiveProvisioner;

    private boolean verbose;

    public ScanCommand(ScanService scanService, UpdatePlanner updatePlanner, RepoArchiveProvisioner archiveProvisioner) {
        this.scanService = scanService;
        this.updatePlanner = updatePlanner;
        this.archiveProvisioner = archiveProvisioner;
    }

    @Override
    public void run(String... args) {
        if (args.length == 0 || !"scan".equals(args[0])) {
            System.out.println("Usage: scan [--apply] [-v|--verbose] [--only <identifier>]");
            return;
        }

        List<String> argList = Arrays.asList(args);
        boolean apply = argList.contains("--apply");
        verbose = argList.contains("-v") || argList.contains("--verbose");
        String only = parseOptionalArg(args, "--only");

        Path repoRoot = archiveProvisioner.provision();
        try {
            scanService.run(repoRoot, apply, only, this);
        } finally {
            archiveProvisioner.cleanup(repoRoot);
        }
    }

    @Override
    public void planned(
            List<CandidateDependency> candidates,
            Map<CandidateDependency, ProposedUpdate> byCandidate,
            List<ProposedUpdate> updates,
            Map<CandidateDependency, String> planFailures,
            boolean apply) {
        System.out.println(candidates.size() + " dependencies in scope");
        for (CandidateDependency candidate : candidates) {
            if (planFailures.containsKey(candidate)) {
                System.out.printf("%-30s FAILED - %s%n", candidate.identifier(), planFailures.get(candidate));
                continue;
            }
            printLine(candidate, byCandidate.get(candidate), verbose);
        }

        long versionBumps = updates.stream().filter(u -> u.kind() == UpdateKind.VERSION_BUMP).count();
        long digestRefreshes = updates.stream().filter(u -> u.kind() == UpdateKind.DIGEST_REFRESH).count();
        long noOps = candidates.size() - updates.size() - planFailures.size();

        System.out.println();
        System.out.printf("%d version bump(s), %d digest refresh(es), %d up to date",
                versionBumps, digestRefreshes, noOps);
        System.out.println(planFailures.isEmpty() ? "" : ", " + planFailures.size() + " FAILED (left untouched)");

        if (!apply && !updates.isEmpty()) {
            System.out.println("Pass --apply to draft PR text and open/update PRs for these updates.");
        }
    }

    @Override
    public void branchesCleaned(int count) {
        if (count > 0) {
            System.out.println();
            System.out.println("Deleted " + count + " merged PR branch(es).");
        }
    }

    @Override
    public void branchCleanupFailed(String message) {
        System.out.println();
        System.out.println("Merged-branch cleanup FAILED - " + message);
    }

    @Override
    public void stalePrsClosed(String identifier, int count) {
        if (count > 0) {
            System.out.println();
            System.out.println(identifier + ": closed " + count + " stale PR(s) - already up to date.");
        }
    }

    @Override
    public void stalePrCleanupFailed(String identifier, String message) {
        System.out.println();
        System.out.println(identifier + ": stale-PR cleanup FAILED - " + message);
    }

    @Override
    public void reconcileStarting() {
        System.out.println();
        System.out.println("Reconciling PRs:");
    }

    @Override
    public void reconcileOutcome(UpdateGroup group, PrOutcome predicted, PrOutcome actual, PrText text) {
        System.out.println();
        System.out.print(group.identifier() + ": " + predicted.status());
        if (group.files().size() > 1) {
            System.out.print(" (" + group.files().size() + " files)");
        }

        if (predicted.status() == PrOutcome.Status.CREATED || predicted.status() == PrOutcome.Status.UPDATED) {
            System.out.println(" " + actual.prUrl());
            System.out.println("  title: " + text.title());
            System.out.println("  body:  " + text.body());
        } else {
            System.out.println(predicted.prUrl() != null ? " " + predicted.prUrl() : "");
        }
    }

    @Override
    public void reconcileFailed(UpdateGroup group, String message) {
        System.out.println();
        System.out.println(group.identifier() + ": FAILED - " + message);
    }

    private void printLine(CandidateDependency candidate, ProposedUpdate update, boolean verbose) {
        if (verbose) {
            String status = update == null
                    ? "no-op (" + updatePlanner.describeCurrent(candidate) + ")"
                    : update.kind() + "  " + update.oldText() + " -> " + update.newText();
            System.out.printf("%-30s %s%n", candidate.identifier(), status);
            return;
        }

        String status = update == null
                ? "no-op"
                : switch (update.kind()) {
                    case VERSION_BUMP -> update.oldBareVersion() + " -> " + update.newBareVersion();
                    case DIGEST_REFRESH -> "digest refresh";
                };
        System.out.printf("%-30s %s%n", candidate.identifier(), status);
    }

    private String parseOptionalArg(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }
}
