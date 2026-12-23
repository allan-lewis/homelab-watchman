# homelab-watchman

A dependency-update bot for [allans-home-lab](https://github.com/allan-lewis/allans-home-lab),
alongside Renovate (not a replacement — see
[docs/pr-lifecycle.md](docs/pr-lifecycle.md#why-we-sometimes-disagree-with-renovate-on-digest-but-never-on-version)
for how the two compare) for the parts of that repo Renovate doesn't
cleanly cover: container image refs and app versions embedded directly
in Nix modules, and Terraform provider version floors. Finds out-of-date
dependencies, drafts the change, and opens a PR with an AI-written
description.

**Start here:**
- [docs/usage.md](docs/usage.md) — every CLI flag, with examples and exact output.
- [docs/pr-lifecycle.md](docs/pr-lifecycle.md) — every PR state, every cleanup rule, and how this tool compares to Renovate.
- [docs/architecture.md](docs/architecture.md) — internals, package by package.

## MVP scope

Four dependency kinds, tracked in `allans-home-lab`:

1. Container image refs embedded in `.nix` files (`image = "repo:tag@sha256:digest"`)
2. Immich version (`nixos/profiles/immich/default.nix`)
3. Authentik version (`nixos/profiles/authentik/default.nix`)
4. Terraform provider version floors (`required_providers` blocks in any `.tf` file) — tracks the floor constraint only, never `.terraform.lock.hcl`; see [docs/architecture.md](docs/architecture.md#terraform-providers) for why.

Each OCI image update is classified as `DIGEST_REFRESH` (same tag,
upstream rebuilt the image) or `VERSION_BUMP` (newer tag/release/provider
version available), and the two are always opened as separate PRs — see
[docs/pr-lifecycle.md](docs/pr-lifecycle.md) for the full lifecycle,
including how one supersedes the other.

## Requirements

- Java 25 and Gradle 9 — on bellatrix these come from the `devops` NixOS
  profile (`nixos/modules/java`) in allans-home-lab, same as Go/Rust. No
  per-project dev shell needed.
- Doppler secrets (`homelab` project, `prd` config) — see
  [docs/usage.md#secrets](docs/usage.md#secrets) for the full list and
  what each one is for.

## Quickstart

```
# See what would change, no side effects - always scans a fresh copy of main
doppler run -- ./gradlew bootRun --args="scan"

# Do it for real: draft PR text, open/update PRs, run cleanup sweeps
doppler run -- ./gradlew bootRun --args="scan --apply"

# Try a single dependency first - the recommended way to test anything new
doppler run -- ./gradlew bootRun --args="scan --apply --only ghcr.io/linuxserver/sonarr"
```

Full flag reference, including `-v`/`--verbose` and exactly what
`--apply` does step by step: [docs/usage.md](docs/usage.md).

Each run persists state to a local H2 file DB (`./data/`) and writes
Prometheus metrics in textfile-collector format to `./metrics/homelab-watchman.prom`.
A server also serves them live on `GET /api/metrics`; see
[docs/usage.md](docs/usage.md#get-apimetrics) for the metric list.

## Running as a server

The same jar also runs as a long-lived server (`SPRING_PROFILES_ACTIVE=server`):
scans run on a cron schedule instead of on demand, always applying, and a
read-only REST API exposes run history and current dependency state. No
CLI `scan` command runs in this mode. See
[docs/usage.md#running-as-a-server](docs/usage.md#running-as-a-server) and
[docs/usage.md#api](docs/usage.md#api).

## Releasing the container image

Building and publishing is CI-driven, not manual - Docker Hub is purely a
push target, never a build system. CI validates every push/PR
(`compileJava test bootBuildImage`, no publish); pushing a version tag
builds the image again with that version baked in and publishes it.

**There's no release branch - you always tag `main`, after the change is
already on it, never before and never on a feature branch.** This repo
has no branch-protection/PR requirement today, so the usual flow is:

1. Push (or merge) your change to `main` as normal. CI's `build` job runs
   on that push and validates it, same as any other push - nothing about
   this step is release-specific yet.
2. Once `main` is in the state you actually want to publish, tag that
   commit (the tag defaults to `HEAD`, i.e. whatever `main` currently
   points to - make sure you've pulled/pushed first so your local `main`
   isn't behind):
   ```
   git checkout main && git pull
   git tag v2026.12.0
   git push origin v2026.12.0
   ```
3. The tag push triggers CI again, this time against that exact tagged
   commit, and the `publish` job (gated on the ref being a `v*` tag) runs
   and pushes the image.

This publishes both `allanelewis/homelab-watchman:v2026.12.0` and
`:latest`. See [.github/workflows/docker-image.yml](.github/workflows/docker-image.yml).

If you ever need to tag a commit other than the current tip of `main`
(e.g. re-releasing an older commit), pass that commit explicitly:
`git tag v2026.12.0 <commit-sha>`.

`./gradlew bootBuildImage` still works locally to build (not publish) the
image for testing - no Doppler secrets needed for the build itself, only
for publishing, which CI alone does.
