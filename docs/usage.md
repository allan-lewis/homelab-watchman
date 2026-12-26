# Usage

Every example below runs via Gradle, with secrets supplied by Doppler:

```
doppler run -- ./gradlew bootRun --args="<arguments go here>"
```

The same arguments work unchanged once this is packaged as a jar (`java -jar homelab-watchman.jar <arguments>`). The container image is normally run in [server mode](#running-as-a-server) instead, which takes no CLI arguments at all.

## The command

There's exactly one subcommand: `scan`. If the first argument isn't `scan`, or no arguments are given at all, the usage line prints and nothing else happens:

```
Usage: scan [--apply] [-v|--verbose] [--only <identifier>]
```

Every `scan` always operates on a freshly-downloaded copy of the configured base branch (`main` by default — `homelab.watchman.github.base-branch`), fetched straight from GitHub via `provision.GitHubZipballArchiveProvisioner` and discarded when the run finishes. There's no `--repo <path>` flag and no local checkout involved — nothing to keep in sync with `origin`, nothing to accidentally run against the wrong branch.

## Flags

### (no flag) — dry run, the default

Without `--apply`, nothing gets written to GitHub and no AI calls happen. A run:

1. Scans every dependency.
2. Resolves each one's latest known value.
3. Prints one line per dependency.
4. Prints a one-line summary.
5. Still persists this run's results locally (H2 + a Prometheus textfile) — that part isn't gated by `--apply`, since it's purely local bookkeeping with no external effect.

```
$ doppler run -- ./gradlew bootRun --args="scan"
25 dependencies in scope
goauthentik/authentik          2026.8.5 -> 2026.8.6
immich-app/immich              v3.3.5 -> v3.4.2
ghcr.io/gethomepage/homepage   no-op
allanelewis/homelab-dashboard  no-op
twingate/connector             no-op
vaultwarden/server             1.37.4 -> 1.37.5
...
bpg/proxmox                    no-op
hashicorp/local                no-op

7 version bump(s), 0 digest refresh(es), 18 up to date
Pass --apply to draft PR text and open/update PRs for these updates.
```

### `--apply`

Turns the dry run into the real thing. In order:

1. Everything the dry run does (scan, resolve, print, persist).
2. **Merged-branch cleanup** — deletes the head branch for any of our merged PRs whose branch still exists.
3. **Stale-PR cleanup** — for every dependency that's `no-op` this run, closes any still-open PR for it. (A dependency can go `no-op` through a path this tool never saw — you merged it by hand, or a different merge happened to include the same change — and nothing else would otherwise notice.)
4. **Reconciliation** — for every dependency with a pending update, checks GitHub's actual current state for its branch, and only if something will actually change, drafts PR text via Claude and opens/updates the PR.

Full detail on steps 2–4, including every outcome and a couple of real bugs this exact sequence caught, is in [pr-lifecycle.md](pr-lifecycle.md).

One dependency failing (a transient GitHub/registry/AI error) doesn't abort the run for the rest — it prints `<identifier>: FAILED - <message>` and moves on:

```
ghcr.io/linuxserver/sonarr: FAILED - 503 Service Unavailable: ...
```

The same applies one step earlier, while *resolving* a dependency's latest value. If a registry/GitHub lookup fails (e.g. ghcr.io answering `429 Too Many Requests`), that dependency's report line becomes `FAILED` instead of `no-op`, the summary counts it separately, and the rest of the run carries on:

```
ghcr.io/linuxserver/sonarr     FAILED - GET https://ghcr.io/v2/linuxserver/sonarr/manifests/4.0.20 returned 429
...
3 version bump(s), 5 digest refresh(es), 15 up to date, 2 FAILED (left untouched)
```

A dependency that failed to resolve is left completely alone for that run: no stale-PR cleanup, no PR changes, and its persisted state/run outcome isn't written (so it keeps whatever it had from the last run that did resolve it). See [pr-lifecycle.md](pr-lifecycle.md#a-failed-lookup-is-not-a-no-op) for the real incident this prevents.

### `-v` / `--verbose`

Changes only the per-dependency report line — nothing about what gets written. Default is terse (bare version, or a label):

```
ghcr.io/linuxserver/sonarr      no-op
ghcr.io/linuxserver/radarr      6.4.4 -> 7.0.3
ghcr.io/linuxserver/prowlarr    digest refresh
```

Verbose shows the full registry/tag/digest on both sides, plus the update kind:

```
ghcr.io/linuxserver/sonarr      no-op (ghcr.io/linuxserver/sonarr:4.0.20@sha256:765ab7a05af218eb3c1adfb7cc5b900f608cb4e2754d157ce980bc5a769ccb06)
ghcr.io/linuxserver/radarr      VERSION_BUMP  ghcr.io/linuxserver/radarr:6.4.4@sha256:7a20f20... -> ghcr.io/linuxserver/radarr:7.0.3@sha256:ff1b1f21...
```

Combine freely with `--apply`; it only affects what's printed, not what's done.

### `--only <identifier>`

Restricts the run — scan, plan, persisted state, and (if `--apply` is also given) the stale-PR sweep and reconciliation — to one dependency, matched by its exact identifier string. If that identifier is pinned in more than one file, every file is in scope, since they share one PR.

The one exception is **merged-branch cleanup**: it still runs across *all* of this tool's merged PRs on every `--apply`, scoped or not. It's keyed off merged PRs rather than this run's candidates, so there's no "one dependency" to narrow it to, and it's safe to run regardless: it only deletes the leftover head branch of an already-merged PR, and never a branch an open PR is currently using (see [pr-lifecycle.md](pr-lifecycle.md#merged-branch-cleanup)). In practice that means a scoped `--apply` can print `Deleted N merged PR branch(es).` for dependencies other than the one you named. Identifiers are the first column of every report line, so copy from there: `ghcr.io/linuxserver/sonarr`, `twingate/connector`, `bpg/proxmox`, `immich-app/immich`, etc.

This is the main tool for safely validating a change before trusting it against everything else:

```
# See what would happen for one dependency, no side effects
doppler run -- ./gradlew bootRun --args="scan --only ghcr.io/linuxserver/sonarr"

# Actually do it, scoped to just that one dependency
doppler run -- ./gradlew bootRun --args="scan --apply --only ghcr.io/linuxserver/sonarr"
```

Every new resolver and every vcs change in this project's history was verified this way first — scoped to one low-stakes dependency, checked directly against the GitHub API, *then* run broadly. It's how several real bugs got caught before they spread to the other 20+ dependencies (see [pr-lifecycle.md](pr-lifecycle.md) for specifics).

## Secrets

All consumed via Doppler (`homelab` project, `prd` config):

| Secret | Used for |
|---|---|
| `HOMELAB_WATCHMAN_AI_API_KEY` | Claude Haiku calls (PR text drafting). Separate from a Claude Code subscription — this is pay-per-token Anthropic API usage. The provider is swappable (Spring AI starter + `spring.ai.*` config), so this name deliberately doesn't say "Anthropic". |
| `HOMELAB_WATCHMAN_GITHUB_TOKEN` | Every `vcs` operation — reading/writing branches, file contents, PRs, labels, and comments on `allans-home-lab`. Fine-grained PAT scoped to that one repo, with Contents and Pull requests read/write. |

`HOMELAB_WATCHMAN_DOCKERHUB_USERNAME` / `_TOKEN` exist too, but aren't needed to *run* `scan` — they're only for `./gradlew bootBuildImage` + `docker push`, i.e. publishing this tool itself.

## Scan root

By default every extractor scans from the repository root. Set
`homelab.watchman.scan.root` (env `HOMELAB_WATCHMAN_SCAN_ROOT`) to a
subdirectory, e.g. `infra`, to scan only that part of the repository. The
fixed paths some extractors read (`nixos/profiles/...`, `linux/...`) are
then relative to it. PRs still edit the full repository path. A root that
doesn't exist in the downloaded copy fails the run with
`homelab.watchman.scan.root does not exist in the repository: <root>`
instead of reporting nothing to update.

## Local state

Every run, dry or `--apply`, writes to:

- `./data/homelab-watchman.mv.db` — H2 file DB (`ScanRun` + `DependencyState` + `ScanRunOutcome` tables). Gitignored.
- `./metrics/homelab-watchman.prom` — Prometheus textfile-collector format, matching `allans-home-lab`'s existing `node_exporter --collector.textfile.directory` pattern. Gitignored. The same metrics are served live by a server on [`GET /api/metrics`](#get-apimetrics); see that section for what they are.

Both accumulate across runs. Neither is needed to understand a single run's console output, but they're there to give a future GUI or dashboard real history to render — and, as of the `server` profile, the [API](#api) below reads directly from them.

## Running as a server

Setting `SPRING_PROFILES_ACTIVE=server` switches the same jar into a different mode entirely:

```
doppler run -- env SPRING_PROFILES_ACTIVE=server ./gradlew bootRun
```

- No `scan` CLI command runs — the `ScanCommand` CommandLineRunner is disabled in this profile (`@Profile("!server")`).
- An embedded web server starts instead (`WebApplicationType.SERVLET`, decided in `HomelabWatchmanApplication.main()` before Spring's own profile machinery is even available, by reading `SPRING_PROFILES_ACTIVE`/`spring.profiles.active` directly).
- A scan runs automatically on a cron schedule (`homelab.watchman.schedule.cron`, default `0 0 6 * * *`; env `HOMELAB_WATCHMAN_SCHEDULE_CRON`) via `scheduler.ScheduledScanRunner`, each run shifted by a random offset of up to plus or minus `homelab.watchman.schedule.jitter` (default `5m`; env `HOMELAB_WATCHMAN_SCHEDULE_JITTER`, `0` disables). The chosen time is logged as `Next scheduled scan at ...`. Unlike the CLI's dry-run default, the scheduled scan **always applies** — it's meant to run unattended, so there's no point in a scan that reports and does nothing.
- The [API](#api) below becomes available.
- One failed scheduled run (a download failure, a GitHub API outage) is logged and does not stop future scheduled runs — `ScheduledScanRunner` catches broadly and always cleans up its ephemeral checkout.

This is the mode the container image (`allanelewis/homelab-watchman`) is meant to run in on a server. Secrets for a deployed container come from sops-nix, not Doppler — see `architecture.md`'s Secrets section.

## API

Read-only, no authentication (trusted-LAN-only — the GUI that eventually consumes this lives elsewhere and isn't in scope here), only available when the `server` profile is active.

### `GET /api/runs`

Paged run history, newest first.

```json
{
  "content": [
    { "id": 42, "startedAt": "2026-12-11T06:00:00Z", "finishedAt": "2026-12-11T06:01:12Z", "candidatesFound": 25, "prsOpened": 2 }
  ],
  "page": { "size": 20, "number": 0, "totalElements": 118, "totalPages": 6 }
}
```

### `GET /api/runs/{id}`

One run's detail, including the per-dependency outcome of that specific run (not just the aggregate counts above).

```json
{
  "id": 42,
  "startedAt": "2026-12-11T06:00:00Z",
  "finishedAt": "2026-12-11T06:01:12Z",
  "candidatesFound": 25,
  "prsOpened": 2,
  "outcomes": [
    { "identifier": "ghcr.io/linuxserver/radarr", "file": "radarr.nix", "updateKind": "VERSION_BUMP", "prStatus": "CREATED", "prUrl": "https://github.com/allan-lewis/allans-home-lab/pull/123" },
    { "identifier": "twingate/connector", "file": "twingate.nix", "updateKind": null, "prStatus": null, "prUrl": null }
  ]
}
```

404s if the id doesn't exist.

### `GET /api/dependencies`

Current state of every tracked dependency (the same `DependencyState` rows the CLI's console report is built from), ordered by identifier.

```json
[
  { "identifier": "ghcr.io/linuxserver/radarr", "file": "radarr.nix", "currentValue": "6.4.4", "latestKnownValue": "7.0.3", "updateKind": "VERSION_BUMP", "lastPrUrl": "https://github.com/allan-lewis/allans-home-lab/pull/123", "lastPrStatus": "CREATED", "lastCheckedAt": "2026-12-11T06:00:45Z" }
]
```

### `GET /api/health`

Plain liveness check - no data, just confirms the app is up and the embedded web server is answering requests.

```json
{ "status": "ok", "service": "homelab-watchman" }
```

### `GET /api/metrics`

Prometheus text exposition format (`text/plain;version=0.0.4`), served from the same registry the textfile above is written from. It lives under `/api` like everything else, so a scrape job needs `metrics_path = "/api/metrics"` rather than Prometheus's default `/metrics`.

Counters are cumulative since the process started (one run for the CLI, the container's lifetime for a server, so use `increase()`/`rate()`). `last_run_*` gauges describe only the most recent completed run.

| Metric | Labels | Meaning |
|---|---|---|
| `homelab_watchman_errors_total` | `stage` | Errors by stage. `resolve` counts each dependency that couldn't be resolved, `reconcile` each PR that failed to open or update, and `branch_cleanup` / `stale_pr_cleanup` each failed cleanup call. `provision` (zipball download) and `scan` (anything else) count scheduled runs that failed outright. Every stage is present at 0 from startup, so `increase(...[6h]) > 0` catches the first one. |
| `homelab_watchman_runs_total` | `outcome` | `completed` (possibly with per-dependency errors above) or `failed` (never finished). |
| `homelab_watchman_run_duration_seconds` | | Summary (`_count`/`_sum`/`_max`) of completed runs' wall-clock time. |
| `homelab_watchman_last_run_timestamp_seconds` | | When the last run completed. `time() - this` is the "has it stopped running?" alert. |
| `homelab_watchman_last_failure_timestamp_seconds` | | When a scheduled run last failed outright (0 = not since startup). |
| `homelab_watchman_next_scheduled_scan_timestamp_seconds` | | When the next scheduled scan starts, jitter included (server mode). |
| `homelab_watchman_last_run_candidates` | | Dependencies in scope last run. |
| `homelab_watchman_last_run_updates` | `kind` | Pending updates found last run (`VERSION_BUMP` / `DIGEST_REFRESH`). |
| `homelab_watchman_last_run_resolve_failures` | | Dependencies that failed to resolve last run. |
| `homelab_watchman_pr_outcomes_total` | `status` | Reconciled PRs, one per PR: `CREATED` / `UPDATED` / `UNCHANGED` / `SKIPPED_REJECTED`. |
| `homelab_watchman_stale_prs_closed_total`, `homelab_watchman_branches_deleted_total` | | The two cleanup sweeps' work. |
| `homelab_watchman_registry_requests_total` | `host`, `status` | Every OCI registry HTTP attempt, retries included, so a `status="429"` series is exactly the rate limiting. Appears per host/status on first use. |
| `homelab_watchman_registry_retries_total` | `host`, `status` | Retries `RegistryRetryStrategy` decided on (429/503). Appears on the first retry. |
| `homelab_watchman_candidates_total`, `homelab_watchman_prs_opened_total` | `kind` / | Older cumulative counters, kept as they were. |

Server mode also exports the standard Micrometer `jvm_*`, `process_*` (including `process_start_time_seconds`, i.e. restarts) and `system_*` meters. The CLI's textfile leaves those out.
