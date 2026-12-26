# Architecture

Single Gradle module, package-organized by pipeline stage. Data flows
`provision -> scan -> plan -> ai -> vcs`, with `resolve` feeding `plan`
and `persist`/`metrics` recording state at the end. `orchestrate` ties
that whole pipeline together behind one shared entry point, called by
either `cli` (one-shot, default Spring profile) or `scheduler` (cron-driven,
`server` profile) - see that section below for why the split exists. See
[usage.md](usage.md) for the CLI and [pr-lifecycle.md](pr-lifecycle.md)
for exactly how `vcs` decides what to do.

## provision

`RepoArchiveProvisioner` materializes the base branch's current contents
onto local disk for `scan`'s extractors to read, and cleans up afterward.
The only implementation, `GitHubZipballArchiveProvisioner`, downloads
`GET /repos/{owner}/{repo}/zipball/{ref}` and extracts it to an ephemeral
temp directory - no git CLI, no local checkout, extending to the read
side the same GitHub-API-only approach `vcs` already uses on the write
side (see `vcs`, below, and CLAUDE.md's "Things that aren't obvious").
Used by both the CLI and the scheduled server run, so there's exactly one
code path for "get a fresh copy of the repo to scan," not two.

GitHub documents this endpoint as a 302 redirect to `codeload.github.com`
- a different host. The default HTTP client redirect policy is **not**
trusted to carry the `Authorization` header across that hop (a private
repo needs it on both requests); instead the `RestClient` is built with
`HttpClient.Redirect.NEVER` and the redirect is followed by hand, with the
same Bearer token explicitly re-attached on the second request.

The zipball nests everything under one top-level `{repo}-{shortsha}/`
directory; extraction locates that single child directory and returns it
(throwing if the archive ever has zero or more than one top-level entry,
as a defensive check against GitHub changing this format). Extraction
also rejects any entry whose path would resolve outside the destination
directory (zip-slip protection).

This replaces what used to be `GitCheckoutGuard` plus a required
`--repo <path>` CLI flag: that guard shelled out to `git` (read-only) to
confirm a *user-supplied* local checkout was on the right branch and in
sync with `origin`, because `scan` otherwise had no way to know whether
disk state was trustworthy. Once nothing reads from a persistent local
checkout at all - every scan gets its own fresh, ephemeral one - there's
nothing left for that guard to protect, so it was deleted rather than
kept around for one mode only.

## scan

`DependencyExtractor` is the shared interface; each implementation owns one
extraction pattern and knows nothing about the others:

- `NixImageRefExtractor` — regex over every `.nix` file for
  `image = "registry/repo:tag@sha256:digest"`.
- `LinuxComposeImageRefExtractor` — the compose/YAML form,
  `image: "registry/repo:tag@sha256:digest"` (quoted or not), in
  `*.yaml`/`*.yml`/`*.yaml.j2`/`*.yml.j2` files under `linux/` only - e.g.
  the homelab-metrics container the Ansible `linux_services` role deploys.
  Deliberately not repo-wide (`appliance/` is out of scope). Templated
  `{{ ... }}` values and untagged refs don't match.
- `ImmichVersionExtractor` — the `immichVersion` let-binding in
  `nixos/profiles/immich/default.nix`.
- `AuthentikVersionExtractor` — the `authentikVersion` let-binding in
  `nixos/profiles/authentik/default.nix`.
- `NodeExporterVersionExtractor` — `node_exporter_version: "X.Y.Z"` in
  `linux/ansible/roles/linux_services/defaults/main.yaml`, tracking
  prometheus/node_exporter GitHub releases. The pin is bare (the role's
  download URL adds its own `v`), so `UpdatePlanner.matchVPrefix()` strips
  the release tag's `v` before comparing/writing. It also hands over the
  whole matched line as `CandidateDependency.sourceText`, so the edit
  replaces only that line - not every `1.10.2` in a defaults file. NixOS
  hosts get node_exporter from nixpkgs and aren't tracked.
- `TerraformProviderExtractor` — `version = ">= X.Y.Z"` floor constraints
  inside any `required_providers` block in any `.tf` file. Deliberately
  never touches `.terraform.lock.hcl` — see its own javadoc and
  "Terraform providers" below for why.

Each produces `CandidateDependency(identifier, file, currentValue, currentDigest, ecosystem)`.
`ecosystem` is an explicit `Ecosystem` enum (`OCI_IMAGE`, `GITHUB_RELEASE`,
`TERRAFORM_PROVIDER`) set by the extractor — this used to be inferred from
`currentDigest() != null`, which stopped being reliable once a third kind
with no digest existed.

Every extractor just reads whatever `Path` it's handed - the temp
directory `provision` just extracted, for both the CLI and the scheduled
run, or the `homelab.watchman.scan.root` subdirectory of it when that's
set (env `HOMELAB_WATCHMAN_SCAN_ROOT`, e.g. `infra` once allans-home-lab
moves its infrastructure under `infra/`). `ScanService.resolveScanRoot()`
does that resolution; the fixed paths above (`nixos/...`, `linux/...`) are
relative to the scan root, not the repository. Only extraction is scoped:
`vcs` still relativizes every file against the repository root, so PR
edits land on the full path (`infra/nixos/...`). A configured root that
doesn't exist, or that points outside the repository, fails the run
rather than quietly finding zero candidates, which would look identical
to "everything is up to date". Nothing in this package knows or cares that it used to
be a user-supplied `--repo <path>`.

## resolve

- `OciRegistryClient` — speaks the standard OCI Distribution HTTP API.
  One implementation covers docker.io, ghcr.io, and lscr.io (lscr.io is a
  pure proxy in front of ghcr.io - confirmed live, same auth realm).
  Request budget matters here, because every call is anonymous and
  ghcr.io/lscr.io rate-limit per IP (see pr-lifecycle.md's "A failed lookup
  is not a no-op" for the deneb incident):
  - The `/v2/` auth challenge is cached per registry host, and pull tokens
    per repository for up to 60s (shorter if the token's `expires_in` says
    so). Before this, every lookup cost three requests - probe, token,
    call. Measured on a full dry run: 290 registry requests before, 185
    after (ghcr.io 160 to 117). Most of the rest is paginated `tags/list`
    for the Servarr images, which caching can't reduce.
  - `resolve.RegistryRetryStrategy` retries 429/503 up to 5 times,
    honoring `Retry-After` and otherwise backing off 2s/4s/8s/16s/30s
    (about a minute in total, longer than the 20-40s 429 windows seen),
    instead of HttpClient's default single retry after 1s.
  Three operations:
  - `listTags` — paginated (`?n=1000`, following `Link: rel="next"`) tag
    enumeration. Needed because registry listing order isn't chronological
    and isn't even sorted; some repos (the Servarr apps, via
    architecture-suffixed and nightly tags) have tens of thousands of tags,
    so a naive single-page fetch can miss recent plain-version tags
    entirely.
  - `resolveDigest` — the *new* digest for a given tag, normalized to the
    `linux/amd64` child manifest if the tag resolves to a multi-arch index.
  - `normalizeDigest` — the same normalization, but starting from an
    already-pinned digest instead of a tag (the distribution API accepts
    either as `{reference}` interchangeably). Needed because an *existing*
    pin might itself be an un-normalized index digest; comparing it raw
    against a freshly-resolved amd64 digest looks like a change even when
    the image is identical. See [pr-lifecycle.md](pr-lifecycle.md#1-multi-arch-index-digest-vs-platform-specific-digest--a-bug-now-fixed).
- `GitHubReleaseClient` — latest release for immich-app/immich and
  goauthentik/authentik, via `/releases/latest` (already excludes drafts/
  prereleases). Strips everything up to the last `/` in the returned tag,
  since not every project's release tag matches the bare version string
  verbatim (authentik tags releases as `version/2026.8.6`, not `2026.8.6`).
  Also `findMatchingRelease(owner, repo, version)` — unlike
  `latestRelease`, this looks for a *specific* already-resolved version,
  since it's used for OCI images where the registry (not GitHub) decided
  what "latest" is. Tries formal releases first, falls back to plain git
  tags if none exist (Checkmk: real tags, no release bodies - gets a real
  link, `notes=null`, never a fabricated summary). The owner/repo for an
  OCI identifier comes from `OciImageRepositories`, a curated map verified
  live entry-by-entry - an OCI registry path is *not* reliably its GitHub
  source (`ghcr.io/linuxserver/<app>` is actually
  `linuxserver/docker-<app>`; Docker Hub orgs routinely don't match the
  GitHub org at all, e.g. `vaultwarden/server` → `dani-garcia/vaultwarden`).
  The tag-matching itself (`matchTag`) is one general rule, not per-repo
  cases, despite linuxserver's own repos disagreeing with each other on
  format (confirmed live: prowlarr/lidarr/radarr/sonarr/plex use
  `<version>.<build>-ls<N>`, bazarr uses `v<version>-ls<N>`, transmission
  inserts an `-r0` infix) - strip a leading `v`/`release-` from *both*
  sides, then accept an exact match or a prefix match followed by a
  non-digit.
- `TerraformRegistryClient` — all available versions for a provider, via
  the public, unauthenticated Terraform Registry API.

## plan

`UpdatePlanner` dispatches by `Ecosystem` (not digest presence) and emits
zero or one `ProposedUpdate` per candidate, tagged with `UpdateKind`:

- `DIGEST_REFRESH` — same tag, digest changed upstream (OCI images only;
  Terraform providers and GitHub-release deps have no digest concept here).
- `VERSION_BUMP` — newer tag/release/provider version exists.

These are never bundled into the same PR - see
[pr-lifecycle.md](pr-lifecycle.md) for how an open digest-refresh PR gets
closed once a version bump supersedes it.

Two pieces of logic are shared across OCI images and Terraform provider
versions (both are plain dotted-version strings; GitHub releases are
compared as opaque tag strings instead):

- `findNewerSameShapeVersion` — only considers candidates whose non-digit
  "shape" matches the current value exactly, via `skeleton()`.
- `skeleton()` — collapses every digit run to a single `#`, **except the
  last one**, which keeps its exact length. This two-tier rule exists
  because a single "collapse everything" or "preserve everything" rule
  each failed differently in practice:
  - Collapsing every digit run to one `#` let a wrong-epoch tag (lidarr's
    abandoned `8.1.2135` scheme, transmission's leftover 2021 date-stamped
    tags) outrank the real update, since both looked like the same shape
    as a normal `#.#.#` semver tag.
  - Preserving every digit run's exact length then over-corrected: it
    rejected a *real* minor-version bump that crosses a digit-count
    boundary in a middle segment (`bpg/proxmox` going `0.97.0` → `0.123.1`,
    97 → 123 is 2 digits → 3 digits, nothing to do with versioning scheme).
  - Only the trailing/patch segment turning out a wildly different length
    is the actual anomaly signal in every real case seen so far.
- `isTrailingCarry` — the exact-length rule above has its own real blind
  spot: an entirely ordinary patch bump that crosses a power-of-ten
  boundary (nginx going `1.31.9` → `1.31.10`, 1 digit → 2) has the *exact
  same* digit-length delta as the anomalies `skeleton()` exists to catch -
  confirmed live, missing a real Renovate-opened nginx update. Digit
  length alone can't tell these apart; the value can. A genuine boundary
  crossing only ever happens when the *current* value is already the
  largest possible at its own digit length (`9`, `99`, `999`, ...) -
  incrementing can't skip past a boundary, only land on it. Every known
  anomaly (lidarr's `6` → `2135`, transmission's `4` → `2021.11.18`) fails
  that check outright, since 4 and 6 are nowhere near 9 - that's what
  actually distinguishes them, not the size of the jump.
  Once the crossing itself is legitimate, *any* value one digit longer is
  accepted, not just current+1: current=`9` accepts `10`, `11`, `12`, ...
  equally, so a scan that lags behind by several releases (catching
  `1.31.12` instead of the day `1.31.10` shipped) still finds the real
  latest instead of getting stuck on the first post-boundary release.
  Covered by `UpdatePlannerTest`, since the multi-release-lag case doesn't
  reliably exist on the live registry to verify there.

`VERSION_BUMP` for an OCI image also resolves and includes a digest for
the *new* tag — not just the bare tag — matching both Renovate's own
convention and every other image ref in this repo (always `tag@digest`).
Skipping this once caused a real bug: a version bump that wrote a bare
tag left nothing for the next scan to compare a digest against, which
then looked identical to "the digest changed" on every subsequent run.

`oldText` for that same case has to be the *exact* substring
`GitHubPullRequestClient` will `String.replace()` out of the file -
`identifier:tag[@digest]`, always including the identifier, even when
`currentDigest()` is null. A real bug here wrote just the bare old tag
as `oldText` whenever no digest was previously pinned, which is honest
as a *display* string but not as a literal file substring - replacing
it left the original identifier duplicated in front of the new
`identifier:tag@digest` text. Confirmed live on nginx's `1.31.9` →
`1.31.10` bump (the only one of a batch of three concurrent proposals
with no digest already pinned beforehand - the other two had one, so
their `oldText` was already a full match and the bug stayed hidden).

`VERSION_BUMP` for an OCI image also tries to resolve real release notes
via `GitHubReleaseClient.findMatchingRelease` + `OciImageRepositories`
(see `resolve`, above) - `DIGEST_REFRESH` never does, since the version
hasn't changed and there's nothing new to look up.

## ai

`PrTextGenerator` writes PR title/body only — it does not decide whether
an update is safe; that's already decided deterministically by `plan`.
The only class touching Spring AI is `ChatClientPrTextGenerator`, and even
that only depends on the provider-agnostic `ChatClient`. Provider/model
are plain Spring AI config (`spring.ai.anthropic.*`), currently Anthropic
Claude Haiku on a pay-as-you-go API key — swapping providers later means
swapping the Spring AI starter dependency and that config, not touching
this package's code.

Uses Spring AI's structured output (`.call().entity(PrText.class)`)
rather than hand-parsing a response. The system prompt is deliberately
written to avoid two specific, observed failure modes: inventing specific
changes when no release notes are available, and mischaracterizing a
digest refresh as a version change (`"bump X from 4.0.20 to 4.0.20"` is
technically true but misleading — it reads as "update to the same
version", not "same version, new build" — so the prompt requires
`"refresh X image digest"` phrasing instead for that kind).

The user prompt also includes a `classifyVersionDelta` hint
(`MAJOR`/`MINOR`/`PATCH`, from the first differing numeric-group position
between old and new version only - e.g. `6.4.4 -> 7.0.3` is `MAJOR`,
`1.31.9 -> 1.31.10` is `PATCH`) and, for OCI images with a real match,
the actual release notes/link from `resolve.GitHubReleaseClient`. Both
are explicitly framed to the model as signals to calibrate *tone*
(a MAJOR delta deserves a stronger "worth checking before merging" note),
never as license to invent a specific compatibility break the notes
don't actually mention - same "never invent" rule as before, just now
covering compatibility commentary too. A release-notes URL with no body
(Checkmk's tag-only case) is passed through and must still be surfaced
in the body - an earlier version of this prompt-building code silently
dropped the URL whenever `releaseNotes` was blank, even if
`releaseNotesUrl` was real.

## vcs

Deliberately API-only, no local git checkout anywhere in this path -
every write goes through `GitHubApi`, a thin wrapper over the GitHub REST
API (branch refs via the Git Data API, file edits via the Contents API,
PRs/labels/comments via the Pulls/Issues APIs). This was a conscious
design choice, not just a convenience: it means `vcs` never touches the
*actual* local clone of `allans-home-lab` (which has its own in-progress
branch and commits at any given time) - every operation branches from
whatever the real remote base branch currently is, so it's immune to the
local checkout ever being wrong or stale. `scan` now gets the same
immunity a different way - see `provision`, above.

`GitHubPullRequestClient` implements the idempotent lifecycle in
[pr-lifecycle.md](pr-lifecycle.md): one stable branch per (identifier,
kind) - working on a `plan.UpdateGroup` (every lagging file for one
identifier, one commit per file on that one branch) rather than a single
`ProposedUpdate`, `checkStatus()`/`apply()` split so AI drafting only happens when
something will actually change, cross-kind supersession, and two cleanup
sweeps (merged-branch deletion, stale-PR closure for no-op candidates)
that run independently of whatever's currently pending.

One non-obvious operational detail: force-updating a branch ref via the
Git Data API does **not** trigger GitHub's PR "synchronize" event the way
a real `git push --force` does - an already-open PR's cached diff goes
stale and stays that way indefinitely otherwise. `apply()` closes and
reopens the PR immediately after any force-push to work around this;
see [pr-lifecycle.md](pr-lifecycle.md#why-updated-needs-an-explicit-resync-step).

## Terraform providers

Tracks only the floor constraint in `providers.tf`
(`version = ">= X.Y.Z"`), never `.terraform.lock.hcl`. Regenerating that
lock file's hashes correctly needs a real `terraform providers lock` run
with an explicit per-platform list that isn't recoverable from the file
itself (hashes aren't labeled by platform in the lock file format) - a
fundamentally different, much heavier mechanism than every other resolver
here, which is a plain text substitution.

Instead: bumping the floor constraint above whatever's currently locked
is itself a forcing function, with no lock-file regeneration needed from
this tool at all. `allans-home-lab`'s `provision.sh` runs
`terraform init -upgrade=false`, so once the floor exceeds the locked
version, `terraform init` hard-fails with an explicit message naming the
fix (`must use terraform init -upgrade`) until a human runs it - confirmed
live, including that `terraform init -upgrade` afterward correctly
re-resolves and re-locks.

## orchestrate

`ScanService` is the one shared "run a scan" entry point - extraction,
planning, the apply-branch (merged-branch cleanup, stale-PR cleanup,
reconciliation), persistence, and metrics, in that order. It used to be
`cli.ScanCommand` itself before the `server` profile needed the exact
same pipeline driven by a cron trigger instead of a human: rather than
duplicate the sequence or let it drift between two callers, the pipeline
moved here and both `cli.ScanCommand` and `scheduler.ScheduledScanRunner`
call into it.

`ScanService` knows nothing about printing or CLI arguments - it reports
facts through a `ScanListener` callback interface (`planned`,
`branchesCleaned`, `reconcileOutcome`, etc.) instead, in exactly the order
the real work happens. `ScanCommand` implements `ScanListener` itself and
prints from each callback, reproducing the CLI's original console output
line-for-line; `ScheduledScanRunner` passes `ScanListener.NO_OP` and just
logs a one-line summary of the returned `ScanResult` via SLF4J. One
`GitCheckoutGuard.verify()`-shaped concern deliberately did *not* move
here: there isn't one anymore (see `provision`, above) - both callers now
hand `ScanService` an already-fresh checkout.

## persist

`ScanRun`, `DependencyState`, and `ScanRunOutcome` (Spring Data JPA,
embedded H2 file DB) record every run's results. `DependencyState` holds
one row per dependency - current/latest value, `UpdateKind`, and PR
link/status - upserted every run for every candidate, not just the ones
with a pending update, so it always reflects latest-known state. Rows are
keyed by identifier plus the file's *repository-relative* path
(`persist.RepoPaths`). They used to be keyed by the candidate's absolute
path, which includes the fresh temp directory `provision` extracts into,
so no run ever matched the previous run's row and every run added a
duplicate row per dependency. `DependencyStateWriter` deletes any
remaining absolute-path rows before each save. After a `--only` run, only
that dependency is present until the next full scan re-records the rest.
`ScanRunOutcome.file` is stored repository-relative the same way.
`ScanRunOutcome` instead holds one row *per candidate per run*, linked to
that run's `ScanRun` row by foreign key: `DependencyState` alone can't
answer "what happened in run #42" once a later run overwrites it, and
`ScanRun`'s own `candidatesFound`/`prsOpened` are aggregate counts with no
per-dependency detail. `ScanRunOutcome` exists specifically to back the
[API](#api)'s run-history endpoint with that detail. Written right after
`ScanRun` itself is saved, since it needs that row's generated id as its
foreign key (`ScanRun` has no id setter - only Hibernate ever assigns it,
via `save()`).

This all exists from the MVP specifically so a future GUI has state to
render without needing its own storage design; the `server` profile's API
is the first thing that actually reads it.

## scheduler

Only active under the `server` Spring profile (`@Profile("server")`
throughout this package, plus a dedicated `@Configuration` class for
`@EnableScheduling` so the scheduling infrastructure itself doesn't exist
in the CLI's default profile). `ScheduledScanRunner.runScheduledScan()`
runs on `homelab.watchman.schedule.cron`, shifted by a random offset
within plus or minus `homelab.watchman.schedule.jitter` (default `5m`; `0`
disables) via `JitteredCronTrigger`, registered in `SchedulingConfig`. The
offset keeps runs off the exact top-of-the-hour second that deneb's
06:00:00 UTC runs got rate-limited at. Each run is anchored to its
unshifted cron time, so offsets never drift and an early run never picks
the same slot twice; each scheduled time is logged ("Next scheduled scan
at ..."). The run itself provisions a fresh checkout via
`RepoArchiveProvisioner`, calls `ScanService.run(..., apply=true,
only=null, ScanListener.NO_OP)`, logs the result, and always cleans up
the ephemeral checkout in a `finally` - even if the scan itself threw.
Catches broadly (`Exception`, not just `RuntimeException`) so one bad run
(a download failure, a GitHub API outage) never prevents the *next*
scheduled run from firing.

Always applies, unlike the CLI's dry-run-by-default - the entire point of
running unattended is to actually open/update PRs, not log candidates
nobody's watching.

## api

Also only active under `server` (`@Profile("server")` on every
controller). Read-only REST over the repositories in `persist`, projected
into plain DTO records rather than serializing the JPA entities directly
(mainly to avoid `ScanRunOutcome`'s `@ManyToOne` back-reference needing
Jackson-specific handling, and to keep the wire format decoupled from the
persistence mapping):

- `GET /api/runs` — paged `ScanRun` history, newest first.
- `GET /api/runs/{id}` — one run's detail plus its `ScanRunOutcome` rows.
- `GET /api/dependencies` — current `DependencyState` snapshot, ordered by
  identifier.

No write endpoints anywhere - only `scheduler` ever triggers a scan - and
no authentication, since this is meant to stay trusted-LAN-only (the GUI
that eventually consumes it lives elsewhere and isn't in scope here). See
[usage.md](usage.md#api) for exact response shapes.

## metrics

Micrometer `PrometheusMeterRegistry` (a plain bean in `MetricsConfig`;
deliberately still no actuator starter), exposed two ways from the same
registry:

- **Server mode: live on `GET /api/metrics`** (`api.MetricsController`),
  under `/api` like the rest of the server, so a scrape job sets
  `metrics_path = "/api/metrics"`. `MetricsConfig` also binds the standard
  JVM/process/system meters here, and only here.
- **Every run: a textfile-collector `.prom` file**, matching the pattern
  `allans-home-lab`'s `node-exporter` already uses
  (`--collector.textfile.directory`), for a one-shot CLI that has no
  process left to scrape. In the container this lands in
  `/var/lib/homelab-watchman/metrics`, which node_exporter doesn't read,
  so for a deployment it's the endpoint that matters.

`metrics.ScanMetricsRecorder` owns every `homelab_watchman_*` meter.
`ScanService` records errors at the same points it reports them to its
`ScanListener` (resolve failures, per-PR reconcile failures, both cleanup
sweeps), plus PR outcomes and the completed-run summary.
`ScheduledScanRunner` records runs that fail outright, tagged by whether
provisioning or the scan threw. `SchedulingConfig` records each next-run
time the jittered trigger picks. Error series are pre-registered at zero
for every stage, so an alert on `increase()` fires on the very first
error rather than missing it while the series springs into existence at 1.

Registry traffic is counted below all of that, on the Apache HttpClient
inside `DefaultOciRegistryClient`: a response interceptor counts every
attempt by host and status (retries included, so 429s are visible even
when a retry then succeeds), and `RegistryRetryStrategy` counts the
retries it decides on. Full metric list: [usage.md](usage.md#get-apimetrics).

## Secrets

MVP (manual CLI, local): Doppler, `homelab` project, `prd` config,
`HOMELAB_WATCHMAN_*` secrets. See [usage.md](usage.md#secrets) for exactly
which secrets and what each is for.

Deployed (post-MVP, once this runs as a scheduled container on a NixOS
host): the same `HOMELAB_WATCHMAN_*` env vars, plus `SPRING_PROFILES_ACTIVE=server`
to select the scheduler/API mode (see `scheduler`/`api`, above), supplied
by a new `nixos/profiles/homelab-watchman/` profile in `allans-home-lab`
with `sops.secrets`/`sops.templates`, rendered to an env file - the same
shape as the existing `authentik.env`/`immich.env` profiles. That NixOS
profile itself is still not written - genuinely out of scope here, not
just deferred busywork, since it lives in a different repo entirely.
