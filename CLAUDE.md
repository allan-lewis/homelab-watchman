# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Overview

A dependency-update bot for
[allans-home-lab](https://github.com/allan-lewis/allans-home-lab), built
to run *alongside* Renovate (not replace it), covering what Renovate
can't: container image refs and app versions embedded directly in Nix
modules, and Terraform provider version floors. Single Gradle module,
Java 25, Spring Boot 4 / Spring AI 2, no local git checkout anywhere at
all, read or write — see [docs/architecture.md](docs/architecture.md).

Runs two ways from the same jar: as a one-shot CLI (default profile,
`scan` on demand) or as a long-running server (`server` profile,
scheduled scans + a read-only REST API) for a container deployment. Both
always scan a freshly-downloaded copy of the base branch - see
`architecture.md`'s `provision`/`orchestrate`/`scheduler`/`api` sections.

**Read these before changing anything**, in this order:
1. [docs/usage.md](docs/usage.md) — the CLI, every flag, exact output.
2. [docs/pr-lifecycle.md](docs/pr-lifecycle.md) — every PR state and
   cleanup rule, several of which exist *because of a specific real bug*
   that's documented right next to the rule that fixes it. Also covers
   exactly how and why this tool and Renovate disagree sometimes.
3. [docs/architecture.md](docs/architecture.md) — package-by-package internals.

Those three docs are the actual source of truth for behavior; this file
is just the entry point and the things that don't fit cleanly into any
of them.

## Commands

No Justfile here (unlike allans-home-lab) — plain Gradle, run via Doppler
for secrets:

```bash
./gradlew compileJava test                 # compile + unit tests, no secrets needed
doppler run -- ./gradlew bootRun --args="scan"                        # dry run - always scans a fresh copy of main
doppler run -- ./gradlew bootRun --args="scan --apply"                # the real thing
doppler run -- ./gradlew bootRun --args="scan --apply --only <id>"    # scoped - use this for anything new
doppler run -- env SPRING_PROFILES_ACTIVE=server ./gradlew bootRun    # server mode locally: scheduler + API, no CLI scan
./gradlew bootBuildImage                   # build the container image locally, no publish, no secrets needed
```

Publishing is CI-driven, not manual: push a `v*` tag and
`.github/workflows/docker-image.yml` builds and pushes
`allanelewis/homelab-watchman:<tag>` + `:latest` to Docker Hub. Docker Hub
is purely a push target now — it never builds anything itself. See
[README.md](README.md#releasing-the-container-image).

Java 25 and Gradle 9 come from `allans-home-lab`'s `devops` NixOS profile
(`nixos/modules/java`) on bellatrix — there is **no per-project dev shell
or flake here**. One existed early on and was deliberately removed once
system packages covered it; don't re-add one without a real reason.

## Status as of this writing

**Fully built and live-verified against the real `allans-home-lab`
repo**: all six extractors (including `linux/` compose-style image refs and the
`linux/` Ansible node_exporter pin), all three resolver ecosystems (OCI
registries, GitHub releases, Terraform registry), persistence, metrics,
AI drafting (now including real release-notes/changelog links for OCI
version bumps, not just GitHub-release-backed deps - see
`resolve.OciImageRepositories` and `GitHubReleaseClient.findMatchingRelease`
in [architecture.md](docs/architecture.md#resolve)), and the full vcs PR
lifecycle including both cleanup sweeps. Also: a `server` Spring profile
that runs scans on a cron schedule (always applying - no dry-run default)
and exposes a read-only REST API over run history and current dependency
state, plus Prometheus metrics on `/api/metrics`, for a container deployment on a NixOS host - see architecture.md's
`provision`/`orchestrate`/`scheduler`/`api` sections. No auth on the API
(trusted LAN only) and no write endpoints; only the scheduler triggers
scans. Also: CI (`.github/workflows/docker-image.yml`) now validates every
push/PR and publishes to Docker Hub on a pushed `v*` tag — previously
this was entirely manual, same as its `homelab-dashboard`/`homelab-metrics`
siblings still are. Version tags follow those siblings' existing
`vYYYY.MM.N` convention (e.g. `v2026.12.0`), used verbatim as the Docker
tag too.
Every piece in this list has at some point been run for real against
`allan-lewis/allans-home-lab` and had its output checked directly against
the GitHub/registry APIs, not just trusted — that pattern (verify against
live state, not just "it compiled") is why most of the real bugs
described in `pr-lifecycle.md` got caught at all, several of them only
because the user asked "are you sure?" at the right moment. Keep doing
that; several "looks right" results in this project's history turned out
not to be.

**Not started / explicitly deferred**:
- Secrets for a *deployed* run would move from Doppler to sops-nix,
  mirroring `authentik.env`/`immich.env` in allans-home-lab — see
  architecture.md's Secrets section. Still Doppler-only today.
- Any GUI/dashboard. `persist` was deliberately shaped (full
  `DependencyState` coverage, not just deltas) to make this easier later,
  but nothing reads that data yet beyond this tool itself.
- `.terraform.lock.hcl` hash regeneration — intentionally out of scope,
  not just "not done yet". See architecture.md's "Terraform providers"
  section for why, and don't try to add it without re-reading that
  reasoning first (the platform list needed to do it correctly isn't
  recoverable from the lock file at all).

## Things that aren't obvious from the code

- **Everything in this tool is GitHub-API-only, on purpose — no JGit, no
  local git operations anywhere, read or write.** This used to be true
  only of `vcs` (to stay immune to a real local clone's state -
  in-progress branches, staleness); `scan` used to be the one exception,
  reading from a user-supplied `--repo <path>`, and `GitCheckoutGuard`
  existed solely to catch a stale/wrong-branch checkout before trusting
  it. `--repo` is gone now - `provision.GitHubZipballArchiveProvisioner`
  downloads a fresh zipball of the base branch for every scan (CLI or
  scheduled), so `GitCheckoutGuard` was deleted rather than kept: there's
  no longer a persistent local checkout for it to protect. If you're
  tempted to add a local checkout/clone step anywhere, stop.
- **The zipball download's redirect is followed by hand, not by the HTTP
  client's default policy.** GitHub's `.../zipball/{ref}` endpoint 302s
  to `codeload.github.com` - a different host. Letting a client follow
  that automatically risks it silently dropping the `Authorization`
  header on the cross-host hop (needed for a private repo), so
  `GitHubZipballArchiveProvisioner` builds its `RestClient` with
  `HttpClient.Redirect.NEVER` and manually re-`GET`s the `Location`
  header with the same Bearer token explicitly re-attached.
- **A digest, naively read, is the multi-arch index's digest, not the
  image's.** This bit twice: once for proposing phantom digest refreshes
  on unchanged images, and once more severely when the fix for that only
  normalized one side of a comparison. If you touch anything in
  `resolve.OciRegistryClient`, re-read
  [pr-lifecycle.md's digest section](docs/pr-lifecycle.md#why-we-sometimes-disagree-with-renovate-on-digest-but-never-on-version)
  first.
- **This homelab is x86-only.** The amd64-child-manifest extraction is
  hardcoded to `linux`/`amd64`. If allans-home-lab ever gets an arm host,
  this needs to become configurable, not just extended.
- **`--only <identifier>` is the default way to test anything new**, not
  a last resort. Every resolver and every vcs change in this project's
  history was verified scoped to one dependency, checked directly
  against the GitHub/registry API, *then* run broadly. Skipping that step
  is how the worst bug in this project's history (10 false-positive PRs
  in one run) made it as far as it did.
- **Doppler secret names deliberately don't name the AI provider**
  (`HOMELAB_WATCHMAN_AI_API_KEY`, not `..._ANTHROPIC_...`) — the provider
  is meant to stay swappable via Spring AI config alone.
- **`oldText` for an OCI `VERSION_BUMP` must be the exact file substring,
  not a display string.** It has to include the identifier even when no
  digest was previously pinned, because the file always does. Got this
  wrong once, live, on nginx — see architecture.md's `plan` section for
  the detail and pr-lifecycle.md's rejection section for how the PR
  actually ended up fixed (closing the bad PR and letting a normal
  re-run recreate it does **not** work — see the next bullet).
- **Closing a tool-written PR to fix a *content* bug (not a wrong
  *value*) permanently "rejects" that exact value too**, because
  `SKIPPED_REJECTED` can't tell the two apart from the GitHub API alone.
  Re-running `--apply` afterward will not recreate it. See
  [pr-lifecycle.md](docs/pr-lifecycle.md#closing-a-pr-to-fix-a-tool-written-bug-permanently-rejects-that-value-too)
  for exactly what to do instead (replicate `apply()`'s branch/edit/PR
  sequence by hand against the API).
- **`OciImageRepositories`' identifier → GitHub repo map is manually
  curated and verified, not derived.** A new OCI dependency gets no
  release notes at all until a verified entry (and, if the repo's tag
  format is actually new - not just a variant `matchTag()` already
  handles - a check of `matchTag()` against it) is added by hand. Don't
  guess an entry without confirming it live the way every existing one
  was; a wrong mapping produces a confidently-linked wrong release page,
  which is worse than the honest "no release notes available" this
  replaced.
