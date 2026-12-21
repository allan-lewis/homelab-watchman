package com.allanlewis.homelabwatchman.plan;

import com.allanlewis.homelabwatchman.resolve.GitHubReleaseClient;
import com.allanlewis.homelabwatchman.resolve.NaturalVersionComparator;
import com.allanlewis.homelabwatchman.resolve.OciImageRepositories;
import com.allanlewis.homelabwatchman.resolve.OciRegistryClient;
import com.allanlewis.homelabwatchman.resolve.TerraformRegistryClient;
import com.allanlewis.homelabwatchman.scan.CandidateDependency;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Matches each CandidateDependency to its resolver (dispatched explicitly
 * by Ecosystem) and diffs current vs. latest to produce zero or one
 * ProposedUpdate per candidate.
 */
@Service
public class UpdatePlanner {

    // Excludes arch-prefixed ("amd64-...") and branch-like ("latest", "main")
    // tags, which aren't comparable to a plain pinned version.
    private static final Pattern VERSION_LIKE = Pattern.compile("^v?\\d[0-9a-zA-Z.\\-]*$");
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d+|\\D+");

    private final OciRegistryClient ociRegistryClient;
    private final GitHubReleaseClient gitHubReleaseClient;
    private final TerraformRegistryClient terraformRegistryClient;
    private final Comparator<String> versionComparator = new NaturalVersionComparator();

    public UpdatePlanner(
            OciRegistryClient ociRegistryClient,
            GitHubReleaseClient gitHubReleaseClient,
            TerraformRegistryClient terraformRegistryClient) {
        this.ociRegistryClient = ociRegistryClient;
        this.gitHubReleaseClient = gitHubReleaseClient;
        this.terraformRegistryClient = terraformRegistryClient;
    }

    /**
     * One candidate's resolver failing (registry 429, GitHub outage, ...)
     * is recorded against that candidate and planning carries on for the
     * rest - it must never surface as "no update", see PlanResult.
     */
    public PlanResult plan(List<CandidateDependency> candidates) {
        List<ProposedUpdate> updates = new ArrayList<>();
        Map<CandidateDependency, String> failures = new LinkedHashMap<>();
        for (CandidateDependency candidate : candidates) {
            try {
                planOne(candidate).ifPresent(updates::add);
            } catch (RuntimeException e) {
                failures.put(candidate, e.getMessage());
            }
        }
        return new PlanResult(updates, failures);
    }

    private Optional<ProposedUpdate> planOne(CandidateDependency candidate) {
        return switch (candidate.ecosystem()) {
            case OCI_IMAGE -> planOciImage(candidate);
            case GITHUB_RELEASE -> planGitHubBackedVersion(candidate);
            case TERRAFORM_PROVIDER -> planTerraformProvider(candidate);
        };
    }

    private Optional<ProposedUpdate> planOciImage(CandidateDependency candidate) {
        Optional<String> newerTag = findNewerSameShapeVersion(
                ociRegistryClient.listTags(candidate.identifier()), candidate.currentValue());

        if (newerTag.isPresent()) {
            // Re-pin a digest for the new tag too, matching both Renovate's
            // own behavior and every other image ref in this repo (always
            // tag+digest). Skipping this is what caused the
            // homepage/nginx/seerr bug: a version bump that wrote a bare
            // tag left nothing for the next scan to compare a digest
            // against, which looked identical to "the digest changed".
            // Resolving here applies even if the candidate had no digest
            // pinned before, so an unpinned dependency becomes pinned again
            // the next time it gets a real version bump.
            String newText = candidate.identifier() + ":" + newerTag.get();
            Optional<String> newDigest = ociRegistryClient.resolveDigest(candidate.identifier(), newerTag.get());
            if (newDigest.isPresent()) {
                newText = newText + "@" + newDigest.get();
            }

            // oldText has to be the exact substring GitHubPullRequestClient
            // will String.replace() out of the file, not describeCurrent()'s
            // display-only text: describeCurrent() drops the identifier
            // prefix whenever there was no pinned digest, but the .nix file
            // always has it (image = "identifier:tag"), so replacing just
            // the bare old tag left the identifier duplicated into the new
            // "identifier:tag@digest" text - confirmed live on nginx's
            // 1.31.9 -> 1.31.10 bump.
            String oldText = candidate.currentDigest() != null
                    ? candidate.identifier() + ":" + candidate.currentValue() + "@" + candidate.currentDigest()
                    : candidate.identifier() + ":" + candidate.currentValue();

            OciChangelog changelog = resolveOciChangelog(candidate.identifier(), newerTag.get());

            return Optional.of(new ProposedUpdate(candidate, UpdateKind.VERSION_BUMP,
                    oldText, newText, changelog.url(), changelog.notes(), newerTag.get()));
        }

        // currentDigest() == null means the file never pinned a digest at
        // all (e.g. a VERSION_BUMP merge only ever writes "identifier:tag",
        // no digest) - there's nothing to "refresh" in that case. Without
        // this guard, any resolved digest trivially satisfies
        // !digest.equals(null), so this falsely fired on every single run
        // for an unpinned tag regardless of whether anything upstream
        // actually changed - confirmed live: ghcr.io/gethomepage/homepage's
        // real digest for v2.8.0 was stable across repeated checks.
        if (candidate.currentDigest() == null) {
            return Optional.empty();
        }

        // The pinned digest might itself be an un-normalized index digest
        // (e.g. set by Renovate, or by this tool before this normalization
        // existed) - comparing it raw against a freshly-resolved amd64
        // digest looks like a change even when the image is identical.
        // Confirmed live: sonarr and it-tools both had an index digest
        // pinned whose own amd64 child digest exactly matched the "new"
        // value this planner was about to propose as a refresh.
        Optional<String> normalizedCurrentDigest =
                ociRegistryClient.normalizeDigest(candidate.identifier(), candidate.currentDigest());
        if (normalizedCurrentDigest.isEmpty()) {
            return Optional.empty();
        }

        Optional<String> latestDigest = ociRegistryClient.resolveDigest(candidate.identifier(), candidate.currentValue());
        if (latestDigest.isPresent() && !latestDigest.get().equals(normalizedCurrentDigest.get())) {
            return Optional.of(new ProposedUpdate(candidate, UpdateKind.DIGEST_REFRESH,
                    describeCurrent(candidate),
                    candidate.identifier() + ":" + candidate.currentValue() + "@" + latestDigest.get(),
                    null, null, candidate.currentValue()));
        }

        return Optional.empty();
    }

    /**
     * OCI_IMAGE's identifier is a registry path, not reliably a GitHub
     * repo - OciImageRepositories is the curated, verified exception list
     * (confirmed live per entry, not guessed). Checkmk-style supplemental
     * docs get appended to whatever notes (or lack of notes) the tag/
     * release lookup found, never substituted for honesty about there
     * being no real per-version changelog.
     */
    private OciChangelog resolveOciChangelog(String identifier, String newVersion) {
        Optional<GitHubReleaseClient.Release> release = OciImageRepositories.githubRepoFor(identifier)
                .map(repo -> repo.split("/", 2))
                .flatMap(ownerRepo -> gitHubReleaseClient.findMatchingRelease(ownerRepo[0], ownerRepo[1], newVersion));

        String url = release.map(GitHubReleaseClient.Release::url).orElse(null);
        String notes = release.map(GitHubReleaseClient.Release::notes).orElse(null);

        Optional<String> supplementalDocs = OciImageRepositories.supplementalDocsFor(identifier);
        if (supplementalDocs.isPresent()) {
            String supplementalLine = "Additional reference (not per-version release notes): " + supplementalDocs.get();
            notes = notes == null || notes.isBlank() ? supplementalLine : notes + "\n\n" + supplementalLine;
        }

        return new OciChangelog(url, notes);
    }

    private record OciChangelog(String url, String notes) {
    }

    private Optional<ProposedUpdate> planGitHubBackedVersion(CandidateDependency candidate) {
        String[] ownerRepo = candidate.identifier().split("/", 2);

        return gitHubReleaseClient.latestRelease(ownerRepo[0], ownerRepo[1])
                .map(release -> new GitHubReleaseClient.Release(
                        matchVPrefix(release.tag(), candidate.currentValue()), release.notes(), release.url()))
                .filter(release -> !release.tag().equals(candidate.currentValue()))
                .map(release -> {
                    // sourceText (when the extractor gives one) narrows the
                    // edit to that exact text instead of every occurrence of
                    // the bare version in the file - see CandidateDependency.
                    String oldText = candidate.sourceText() != null ? candidate.sourceText() : describeCurrent(candidate);
                    String newText = candidate.sourceText() != null
                            ? candidate.sourceText().replace(candidate.currentValue(), release.tag())
                            : release.tag();
                    return new ProposedUpdate(candidate, UpdateKind.VERSION_BUMP,
                            oldText, newText, release.url(), release.notes(), release.tag());
                });
    }

    /**
     * Writes the new version in the same form as the pinned one. A release
     * tag of "v1.13.1" against a bare pin of "1.10.2" (node_exporter, whose
     * Ansible URL template adds its own "v") must be written as "1.13.1" -
     * written verbatim, the download URL would become ".../vv1.13.1/...".
     * A "v"-pinned value (immich's "v3.4.3") keeps the tag as-is.
     */
    static String matchVPrefix(String tag, String currentValue) {
        boolean pinnedBare = !currentValue.startsWith("v");
        return pinnedBare && tag.matches("v\\d.*") ? tag.substring(1) : tag;
    }

    /**
     * Only ever bumps the floor constraint in providers.tf, never
     * .terraform.lock.hcl - see TerraformProviderExtractor for why. oldText/
     * newText are the exact quoted constraint text (e.g. '">= 0.97.0"'),
     * matching the literal source, not just the bare version.
     */
    private Optional<ProposedUpdate> planTerraformProvider(CandidateDependency candidate) {
        Optional<String> newerVersion = findNewerSameShapeVersion(
                terraformRegistryClient.listVersions(candidate.identifier()), candidate.currentValue());

        return newerVersion.map(version -> new ProposedUpdate(candidate, UpdateKind.VERSION_BUMP,
                "\">= " + candidate.currentValue() + "\"",
                "\">= " + version + "\"",
                null, null, version));
    }

    /**
     * Shared by OCI tags and Terraform provider versions: only consider
     * values with the identical non-digit "shape" as the current one -
     * otherwise a differently-shaped value (a Docker tag variant like
     * "1.31.9-trixie-perl", or a Terraform provider prerelease like
     * "0.123.1-rc1") can out-sort the real update. See skeleton() for why
     * digit-run LENGTH also has to match, not just digit-run position.
     */
    Optional<String> findNewerSameShapeVersion(List<String> candidates, String currentValue) {
        String currentSkeleton = skeleton(currentValue);

        return candidates.stream()
                .filter(v -> VERSION_LIKE.matcher(v).matches())
                .filter(v -> skeleton(v).equals(currentSkeleton) || isTrailingCarry(v, currentValue))
                .max(versionComparator)
                .filter(v -> versionComparator.compare(v, currentValue) > 0);
    }

    /**
     * skeleton()'s exact-length requirement on the trailing run has a real
     * blind spot: an entirely ordinary patch bump that crosses a power-of-
     * ten boundary (nginx going 1.31.9 -> 1.31.10, 1 digit -> 2) has the
     * exact same digit-length delta as the anomalies skeleton() exists to
     * catch (lidarr's abandoned "6" -> "2135", transmission's leftover
     * "4" -> "2021.11.18") - confirmed live, missing a real Renovate-opened
     * nginx update. Length alone can't tell these apart; the value can.
     *
     * A genuine boundary crossing only ever happens when the CURRENT value
     * is already the largest possible at its own digit length (9, 99, 999,
     * ...) - incrementing can't skip past a boundary, only land on it. Once
     * that's true, every candidate one digit longer is a legitimate
     * continuation of the same scheme, not just current+1: current=9
     * accepts 10, 11, 12, ... equally, so a scan that lags behind by
     * several releases (waiting until 1.31.12 is out instead of catching
     * 1.31.10 the day it shipped) still finds the real latest, not just the
     * first post-boundary release. Every known anomaly fails the "current
     * is maxed out" check outright (4 and 6 are nowhere near 9), which is
     * what actually distinguishes them from nginx's case - not the size of
     * the jump itself. Crossing more than one boundary in a single scan
     * (candidate two or more digits longer than current) isn't handled -
     * vanishingly unlikely in practice, and self-resolves one boundary at a
     * time over subsequent scans regardless.
     */
    private boolean isTrailingCarry(String candidate, String current) {
        if (!collapsedSkeleton(candidate).equals(collapsedSkeleton(current))) {
            return false;
        }
        Optional<String> currentTrailing = lastDigitRun(current);
        Optional<String> candidateTrailing = lastDigitRun(candidate);
        if (currentTrailing.isEmpty() || candidateTrailing.isEmpty()) {
            return false;
        }
        int currentLength = currentTrailing.get().length();
        if (candidateTrailing.get().length() != currentLength + 1) {
            return false;
        }
        long maxAtCurrentLength = Long.parseLong("9".repeat(currentLength));
        return Long.parseLong(currentTrailing.get()) == maxAtCurrentLength;
    }

    /** Like skeleton(), but collapses the trailing digit run too - used only to check every OTHER run still matches. */
    private static String collapsedSkeleton(String tag) {
        Matcher matcher = DIGIT_RUN.matcher(tag);
        StringBuilder skeleton = new StringBuilder();
        while (matcher.find()) {
            String token = matcher.group();
            skeleton.append(Character.isDigit(token.charAt(0)) ? "#" : token);
        }
        return skeleton.toString();
    }

    private static Optional<String> lastDigitRun(String tag) {
        Matcher matcher = DIGIT_RUN.matcher(tag);
        String lastDigitRun = null;
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.isDigit(token.charAt(0))) {
                lastDigitRun = token;
            }
        }
        return Optional.ofNullable(lastDigitRun);
    }

    /**
     * Collapses every digit run except the LAST one to a single "#";
     * the last digit run keeps its exact length. Plain "#" everywhere was
     * too loose: tag histories mix versioning schemes (e.g. lidarr's old
     * "3.1.6" and a since-abandoned "8.1.2135" scheme, or transmission's
     * leftover 2021 date-stamped tags like "2021.11.18") that share shape
     * "#.#.#" but represent incomparable epochs - caught because their
     * LAST segment's digit count differs ("#.#.#" vs "#.#.####" vs
     * "#.#.##"). But preserving length on EVERY run was too strict the
     * other way: a real, legitimate minor-version bump can cross a digit-
     * count boundary in a middle segment (bpg/proxmox going 0.97.0 ->
     * 0.123.1, 2 digits -> 3 digits) without that being a different
     * versioning scheme at all - only the trailing/patch segment turning
     * out a wildly different length is the actual anomaly signal.
     */
    private static String skeleton(String tag) {
        Matcher matcher = DIGIT_RUN.matcher(tag);
        List<String> tokens = new ArrayList<>();
        int lastDigitTokenIndex = -1;
        while (matcher.find()) {
            String token = matcher.group();
            tokens.add(token);
            if (Character.isDigit(token.charAt(0))) {
                lastDigitTokenIndex = tokens.size() - 1;
            }
        }

        StringBuilder skeleton = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if (!Character.isDigit(token.charAt(0))) {
                skeleton.append(token);
            } else if (i == lastDigitTokenIndex) {
                skeleton.append("#".repeat(token.length()));
            } else {
                skeleton.append("#");
            }
        }
        return skeleton.toString();
    }

    /**
     * The same granularity ProposedUpdate.oldText()/newText() use for each
     * ecosystem. Exposed so callers can describe a candidate's current
     * state even when it has no pending update (e.g. for persisting full
     * DependencyState coverage, not just deltas).
     */
    public String describeCurrent(CandidateDependency candidate) {
        return candidate.currentDigest() != null
                ? candidate.identifier() + ":" + candidate.currentValue() + "@" + candidate.currentDigest()
                : candidate.currentValue();
    }
}
