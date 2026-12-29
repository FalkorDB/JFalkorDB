# Contributing to JFalkorDB

Thanks for contributing! This guide covers the local workflow and the `just` recipes that mirror CI.

## Prerequisites

- **JDK 21** (the build JDK for PRs, snapshots, and releases). The artifact still targets Java 8
  (compiled with `--release 8`); for day-to-day work you don't need a JDK 8 — only the
  `just verify-jdk8` runtime smoke uses one (`just verify-jdk <home>` runs the same smoke on any JDK;
  CI covers 8/11/17/21 via `smoke-jdk8` plus the `smoke-jdk` 11/17/21 matrix).
- **[`just`](https://github.com/casey/just)** — `brew install just`, `cargo install just`, or your
  package manager.
- **Docker** — for a local FalkorDB (the tests need a running server).
- Maven is provided by the wrapper (`./mvnw`); you don't need to install Maven.

### NixOS / Nix

`flake.nix` provides a dev shell with everything above except the Docker daemon: JDK 21, `just`,
Python with `pyspelling`, `aspell` (English), the Docker CLI, `git` and `gh`. It also exports
`JAVA_8_HOME`, `JAVA_11_HOME` and `JAVA_17_HOME` for the runtime smokes. Enter it with `nix develop`,
or let [direnv](https://direnv.net/) load it on `cd` (run `direnv allow` once to trust `.envrc`):

```bash
nix develop                          # or: direnv allow
just verify
just db-up && just verify-jdk8 "$JAVA_8_HOME"
```

Two things come from the host. The flake commands (`nix develop`, `just nix-check`, `nix flake
update`) need the `nix-command` and `flakes` experimental features of Nix, and the tests need a Docker
daemon. On NixOS, enable both in your system configuration and add yourself to the `docker` group;
with rootless Podman instead, point `DOCKER_HOST` at its socket. On other systems, add
`experimental-features = nix-command flakes` to `~/.config/nix/nix.conf`.

```nix
nix.settings.experimental-features = [ "nix-command" "flakes" ];
virtualisation.docker.enable = true;
users.users.<you>.extraGroups = [ "docker" ];
```

`just nix-check` (the CI **`nix`** workflow) proves the shell still runs the recipes, and checks that
its JDK matches `.sdkmanrc`. When you change the build JDK, update both. Run `nix flake update` to
bump `flake.lock`; a weekly CI run already tests the newest nixpkgs and opens an issue when it breaks.

## Development loop

This repo ships a [`just`](https://github.com/casey/just) file that mirrors the commands CI runs — it
is the recommended entry point. List every recipe:

```bash
just            # or: just --list
```

Common recipes:

```bash
just verify-local   # spin up FalkorDB (Docker), run the full build + tests, then tear it down
just verify         # same build + tests; auto-starts FalkorDB via Testcontainers (Docker)
FALKORDB_PROTOCOL=resp3 just verify          # the same suite over RESP3
FALKORDB_IMAGE=$(just falkordb-image 4) just verify   # against the newest FalkorDB 4.x release
just verify-matrix  # every server line x protocol CI runs (slow)
just verify-tests ids.txt  # verify, running only the tests listed (Auryn test ids; what PR CI runs)
just build          # compile + package, no tests
just test           # fast unit tests only (no server); system tests are *IT, run by just verify
just fmt            # apply palantir-java-format
just fmt-check      # check formatting
just lint           # static analysis: format check + SpotBugs/FindSecBugs + Error Prone (-Pquality)
just audit          # OWASP dependency-check CVE scan (slow; needs NVD_API_KEY; run by the audit workflow)
just api-diff       # public-API compatibility diff vs the last release (japicmp; the CI api-diff gate)
just api-surface    # full public-API surface vs the committed api/jfalkordb.api (inherited Jedis members included)
just api-surface-update  # regenerate api/jfalkordb.api after a reviewed API change
just api-surface-breaks origin/master  # breaking snapshot changes vs master (need the breaking-change label)
just db-up          # start a local FalkorDB container
just db-down        # stop it
just bench          # client load-sweep benchmark (client latency vs throughput; feeds the radar)
```

## Before opening a PR

- Run `just verify-local` and keep documentation in sync with your change.
- PR CI runs only the tests your change can reach: [Auryn test impact](https://github.com/FalkorDB/auryn-test-impact)
  picks them from the coverage each test recorded on `master`, and comments the count on the PR. When
  in doubt it runs the whole suite, and every push to `master` runs it all, so run `just verify-local`
  yourself rather than relying on the selection.
- If your change touches how the client talks to the server (commands, replies, connections), run
  `just verify-matrix`: CI runs the suite on the newest 4.x, 6.0.x and 6.x releases, each over RESP2
  and RESP3, and a reply can differ between them.
- If you changed the public API, run `just api-surface-update` and commit `api/jfalkordb.api` with it.
  The snapshot lists every public member, including the ones `GraphPipeline` and `GraphTransaction`
  inherit from Jedis, so the PR diff shows exactly what callers gain or lose. A Jedis bump that
  changes that surface fails `build` and `api-diff` until the regenerated snapshot is pushed to its
  branch and reviewed; that is intended, so a dependency can't change our API unnoticed. If the
  snapshot diff removes or changes a line, or adds an abstract method to an existing exported
  interface or abstract class (a new type is fine), code compiled against us can break: the `api-diff` check then also needs the
  `breaking-change` label and a `!` title. Adding or removing only `@Deprecated` is not a break.
  Dependency types are covered one level deep: those our own declarations name (`Jedis`,
  `Response`), not the types *their* methods return (such as the `Connection` from
  `Jedis.getClient()`).
- Use a **Conventional-Commit** branch and PR title (`feat:`, `fix:`, `perf:`, `build:`, `docs:`, `ci:`,
  `chore:`, `bench:`, `test:`); the PR title is checked by the **`PR title`** workflow.
  The type decides the release: `feat:` → minor, `fix:`/`perf:` → patch, a breaking change
  (`!` in the title or a `BREAKING CHANGE:` footer; the `breaking-change` label only approves the
  `api-diff` gate and requires a `!`-marked title) → minor before 1.0;
  the other types cut no release on their own.
- After opening the PR, **resolve every Copilot and CodeRabbit review thread** (reply + mark
  resolved).
- **Don't merge to `master` yourself** — a maintainer reviews and merges.

See [`.github/copilot-instructions.md`](.github/copilot-instructions.md) for the full engineering
conventions, including the Java-8 guarantee (JDK-21 build with `--release 8` plus the Java-8
guardrails).
