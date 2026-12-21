# Copilot / AI agent instructions for JFalkorDB

Guidance for GitHub Copilot and other AI agents (and human contributors) working in this repository.
It encodes the team's engineering conventions so changes land clean on the first try.

JFalkorDB is the official **Java client for FalkorDB** (a Redis-module graph database). It targets
**Java 8** and is published to Maven Central. The transport is Jedis (blocking), pooled via
commons-pool2.

## Golden rule: drive everything through `just`

For any action CI performs (build, test, coverage, format, …), run the **exact same `just` recipe CI
uses** rather than an ad-hoc `mvn …` — this now includes the publish workflows, which call
`just deploy-snapshot` / `just deploy-release`. If a check needs changing, update the
`just` recipe **and** the CI workflow together so they stay identical. Run `just --list` to see every
recipe; recipes call the pinned Maven Wrapper (`./mvnw`).

| Recipe | Purpose |
| --- | --- |
| `just verify` | Build + tests + coverage (the CI `build` gate). Auto-starts FalkorDB via Testcontainers (Docker). |
| `just verify-local` | Run `verify` against a `just db-up` server (reused via `FALKORDB_HOST/PORT`), then tear it down — handy when Testcontainers can't reach your Docker. |
| `just verify-matrix` | Run `verify` on every server line × protocol: the pinned minimum (v4.20.1), the newest 4.x, 6.0.x and 6.x, each over RESP2 and RESP3, on servers of its own. CI runs the same eight legs as `build` (min/RESP2) and the **`verify-servers`** matrix (the other seven). Slow; run it before a PR that changes how the client talks to the server. |
| `just verify-tests <file>` | `verify` running only the tests listed in `<file>` (one Auryn test id per line, `path::Class::method`), as `-Dtest=` / `-Dit.test=`. On a PR, the CI `build` and `verify-servers` legs run this with the tests **Auryn test impact** ([FalkorDB/auryn-test-impact](https://github.com/FalkorDB/auryn-test-impact), the `auryn-select` job) picked; when in doubt (no graph yet, a build file changed, Auryn failed) they run the whole `just verify`, and pushes to `master` always do. |
| `just auryn-mvn` | The Maven command Auryn records each test's coverage with (named in `.auryn/tests.toml`; the `auryn-record` job on every push to `master`). Its `auryn-record` profile runs the `*IT` suite in the `test` phase too, so ITs are recorded. Not for local use. |
| `just falkordb-image <line>` | Print the image of a release line (`min`, `4`, `6.0`, `6`, `edge`, `latest`) for `FALKORDB_IMAGE`: the newest release from Docker Hub, with a pinned fallback. `just falkordb-image-test` unit-tests the resolver. |
| `just build` / `just test` | Compile-only / fast **unit** tests only (`*Test`, no server). |
| `just fmt` / `just fmt-check` | Apply / check palantir-java-format (runs in the `-Pquality` profile). |
| `just lint` | Static analysis (the CI `lint` gate): format check + **SpotBugs/FindSecBugs** + **Error Prone**, all in the off-by-default `-Pquality` profile. |
| `just audit` | OWASP dependency-check CVE scan of the shipped deps. Slow + needs `NVD_API_KEY`; run by the scheduled/manual **`audit`** workflow, not on every PR. |
| `just mutation` | PITest mutation testing of the pure-unit packages (observability, **not** a gate); run by the scheduled/manual **`mutation`** workflow, in the off-by-default `-Pquality` profile. |
| `just pin-check` | Virtual-thread **pinning check** (Wave 5 / Project Loom): warms the pool, then runs a virtual-thread workload under JFR with `-Djdk.tracePinnedThreads=full` and fails if a frame holding the monitor on a pinned stack is in our `com.falkordb.impl` client internals (i.e. we pin carriers; pins whose monitor a dependency holds, such as commons-pool2 2.13+ returning a connection, are reported, not failed). Needs JDK 21–23 for the attribution; run by the **`pin-check`** workflow weekly, on demand, and on PRs that change `pin-check/`. |
| `just api-diff` | Public-API compatibility diff vs the last release on Maven Central (japicmp, the CI **`api-diff`** gate): fails on binary/source-incompatible changes to the public/protected API (`com.falkordb.impl` excluded), in the off-by-default `-Pquality` profile. Approve a reviewed break with the `breaking-change` PR label. It only sees our own classes, so `just api-surface` covers what we inherit. |
| `just api-surface` | Full public-API surface gate (`ApiSurfaceTest`, so it also runs in `just test` / `just verify`, and as a step of the CI **`api-diff`** workflow): `api/jfalkordb.api` must list every public/protected member of every exported type, **including the thousand-odd each `GraphPipeline` / `GraphTransaction` inherit from Jedis**, plus the public instance members of the Jedis types our own signatures name (`Jedis` from `Driver.getConnection()`, `Response`). Fails with a per-type diff; a mismatch is fixed by regenerating, never by a label. |
| `just api-surface-update` | Regenerate `api/jfalkordb.api` after a reviewed API change (ours or a dependency's), then commit it so the change shows in the PR diff. |
| `just api-surface-breaks <base_ref> [allow]` | Fails when `api/jfalkordb.api` changes in a breaking way relative to `<base_ref>`, even when a dependency bump causes it: a removed or changed line (callers break) or a new abstract method on an existing exported interface or abstract class (implementations break). Other additions, new types included, and deprecations pass. A step of the CI **`api-diff`** workflow, which passes `allow` when the PR has the `breaking-change` label, the same approval as japicmp. |
| `just javadoc` | Javadoc gate (the CI **`javadoc`** gate): strict `doclint=all` + `failOnWarnings` on the public/protected API (`com.falkordb.impl` excluded), in the off-by-default `-Pquality` profile. |
| `just spellcheck` | Spellcheck the Markdown docs (the CI `spellcheck` gate). |
| `just examples` | Compile the standalone `examples/` module (runnable public-API examples) with `--release 8` against the built jar — the CI **`examples`** gate. Run one via the Exec plugin (see `examples/README.md`). |
| `just db-up` / `just db-down` | Manage a local FalkorDB container. |
| `just nix-check [nixpkgs]` | Prove the `flake.nix` dev shell (for NixOS / Nix contributors) still works: `nix flake check`, its JDK matches `.sdkmanrc`, then `test` + `spellcheck` + `falkordb-image-test` and the JDK-8 smoke inside it. The CI **`nix`** workflow runs it on PRs that touch the shell's inputs (`flake.*`, `Justfile`, `.sdkmanrc`, …), and weekly against the newest nixpkgs too (opens an issue on failure). Needs Nix + Docker. Keep the flake's JDK in step with `.sdkmanrc`. |
| `just bench` / `just bench-one <loads>` | Client load-sweep benchmark — client latency (total − server) vs throughput across concurrency levels; feeds the `master` gh-pages trend radar + Pages curve. |
| `just bench-compare <base_ref>` | Same-machine A/B: benchmark HEAD vs `<base_ref>` back-to-back on one machine and compare (the CI **`benchmark-pr`** job). Cancels hosted-runner speed variance, unlike the cross-runner stored-baseline radar. Needs a clean tree + a server (like `just bench`). |

Server-backed **system tests are `*IT`** (run by Failsafe in `verify`) and start a FalkorDB
automatically via **Testcontainers** (Docker required) — no manual server setup; set both
`FALKORDB_HOST`/`FALKORDB_PORT` (or use `just verify-local`) to reuse an existing server instead.
Pure **unit tests are `*Test`** (Surefire, no server) and run in `just test`. Name new tests
accordingly, and use the `TestServer` helper for server access.

The suite runs against **several servers and both protocols**. `FALKORDB_IMAGE` picks the server
(`just falkordb-image` resolves a release line), and `FALKORDB_PROTOCOL=resp3` makes the drivers
`TestServer` hands out speak RESP3 (the default is `resp2`). CI's **`verify-servers`** matrix runs
every combination. So get drivers from `TestServer` / `TestProtocol` rather than `FalkorDB.driver(host,
port)`, which always speaks RESP2. Only `FalkorDB.driver(URI)` with `?protocol=3` can choose RESP3: a test
that needs a `FalkorDB.builder()` option covers RESP2 only. A test whose result depends on the server
version asserts **each** version's result with `TestServer.moduleVersion()` / `ServerVersion`, and one
whose subject is the wire format runs both protocols itself (see `ProtocolIT`). Never skip a version or a
protocol.

## Definition of done

1. **Design first** for non-trivial work, and **rubber-duck review** the design before coding.
2. **Implement** the change with **code + tests + docs** (Javadoc / an example where it helps).
3. **Validate locally via `just`** — `just verify` (or `just verify-local`) green, and **`just
   spellcheck`** whenever you touch Markdown (new technical terms go in `.github/wordlist.txt`).
4. Open a PR on a **Conventional-Commit** branch (`feat:` / `fix:` / `perf:` / `build:` / `docs:` / `ci:` /
   `chore:` / `bench:`); the PR **title** must be a Conventional Commit (enforced by the **`PR
   title`** check).
   **Pick the type by the release it should cause** (release-please reads it on merge; while the
   project is pre-1.0 with `bump-minor-pre-major`): `feat:` = new user-visible capability → **minor**
   (`0.13.x` → `0.14.0`); `fix:` / `perf:` → **patch**; a breaking change (`feat!:` / `fix!:` or a
   `BREAKING CHANGE:` footer) → also **minor** pre-1.0, **major** after. The `breaking-change` label
   only approves the `api-diff` gate; it does not choose the bump, and the `PR title` check requires a
   `!`-marked title whenever it is set. `build:` / `ci:` / `docs:` / `chore:` / `test:` / `bench:` cut
   no release
   on their own. Purely additive public API (new builder methods, new classes) is `feat:`, not
   breaking. State the expected next version in the PR description.
5. **Resolve every AI review thread** — Copilot **and** CodeRabbit — reply *and* mark resolved —
   before merge.
6. **Never self-merge to `master`.** Open the PR, get it green, and wait for a maintainer to approve
   and merge.

## Backward compatibility & the Java-8 guarantee (important)

- The published artifact must keep running on **Java 8**, but the build now runs on **JDK 21**
  (PR, snapshot, and release) compiling with **`maven.compiler.release = 8`** — it emits Java-8
  bytecode (class-file 52) while compiling against the real Java-8 API.
- Four automated guardrails keep the Java-8 promise (all reachable via `just`):
  - **`--release 8`** — our source compiles against the Java-8 API and emits class-file 52.
  - **Animal Sniffer** (`java18` signature, at `verify`) — our main code calls only the Java-8 API.
  - **Enforcer `enforceBytecodeVersion`** (`maxJdkVersion=1.8`, test scope excluded, at `validate`) —
    every **shipped** dependency is Java-8 bytecode.
  - **`just verify-jdk8`** (the `smoke-jdk8` CI job) — runs the packaged jar + full runtime graph on a
    real **JDK 8** against FalkorDB via the no-arg `driver()`, proving Java-8 *runtime* compatibility.
    The generalized **`just verify-jdk <home>`** runs that same smoke on any JDK, and the **`smoke-jdk`**
    CI matrix exercises **JDK 11/17/21** too (8 stays in `smoke-jdk8` for its branch-protection context).
- **`junit-jupiter` stays on 5.x** and **`equalsverifier` on 3.x** (Dependabot ignores their
  semver-major bumps). The JDK-21 build *could* now compile their 6.x/4.x, but raising them is a
  deliberate later change, not automatic — so keep the pins for now.
- Any Java-11+ tool (e.g. Spotless / palantir-java-format, SpotBugs/FindSecBugs, Error Prone, OWASP
  dependency-check, japicmp) still lives in the **off-by-default `quality` Maven profile**, kept as a
  separate explicit gate off the aggregate lifecycle (`just lint` / `just audit` / `just api-diff`).
  Static analysis is in-build and reproducible; there is no external DeepSource integration.
- The **`api-diff`** gate (japicmp, `just api-diff`) is a **PR-only** check that diffs the built jar
  against the last release on Maven Central and fails on public/protected-API breaks
  (`com.falkordb.impl` is internal and excluded); approve a reviewed, intentional break with the
  `breaking-change` PR label. A user-facing break is at least a **minor** bump (the project is
  pre-1.0).
- japicmp compares only the classes **inside our jar**, so it can't see a dependency change what
  callers reach through us: the thousand-odd methods `GraphPipeline` / `GraphTransaction` inherit from Jedis'
  pipeline interfaces, or the `Jedis` that `Driver.getConnection()` returns. (The Jedis 8 bump
  re-typed `jsonNumIncrBy(String, Path2, double)` to `Number` and removed `Jedis.aclLogBinary()`
  unnoticed.) The **`just api-surface`** gate closes that gap: the committed `api/jfalkordb.api` is the
  full surface, generated by reflection, and `ApiSurfaceTest` fails with a per-type diff when the code
  no longer matches it. When you change the public API, run **`just api-surface-update`** and commit the
  snapshot with the change. A **Dependabot** bump of Jedis (or any dependency whose types we expose)
  that changes that surface **fails `build` and `api-diff` on purpose** until someone runs `just
  api-surface-update` on the PR branch, reviews the snapshot diff, and pushes it. If the diff removes
  or changes a line, or adds an abstract method to `GraphPipeline` / `GraphTransaction` (which any
  Jedis release adding commands does), that is a break we inherit, and **`just api-surface-breaks`**
  keeps `api-diff` red until the PR gets the `breaking-change` label and a `!` title (or the bump is
  declined). japicmp already treats a new abstract method on our own interfaces the same way. A
  change that only adds or removes `@Deprecated` is not a break. Dependency types are covered one
  level deep (the ones our declarations name, `Jedis` and `Response`), not the types their members
  return in turn (e.g. `Jedis.getClient()`'s `Connection`). Dependabot stops rebasing a PR once someone else has pushed to it, so rebase it by hand
  afterwards if needed. Concurrent API PRs conflict on the snapshot: rebase, then rerun `just
  api-surface-update`.

## Releasing

Releases are automated by **release-please** (`release-please.yml`, run under a GitHub **App** token —
see `docs/release-please-setup.md`). Conventional-commit merges to `master` accrue into a **Release
PR** that bumps the root `pom.xml` `<version>` and `CHANGELOG.md`. **Merging that Release PR** tags
`vX.Y.Z`, creates the GitHub Release, and (via `version-and-release.yml`) deploys to Maven Central;
release-please then opens the next `-SNAPSHOT` PR. `bump-minor-pre-major` means a pre-1.0
breaking change bumps `0.x` → `0.(x+1)` (semver §6). After a release publishes, bump the
`api.diff.baseline` property to the just-released version (a manual step for now, so the **`api-diff`**
gate compares against the new release; a safe post-publish automation is a possible later enhancement),
and delete the japicmp `<exclude>` entries for approved breaks that release ships. Those entries carry a
merged, labeled break until it's released: the label approves only its own PR, so without one every later
PR's `api-diff` would re-flag it against the old baseline.
`version-and-release.yml` also has a `workflow_dispatch(tag)` recovery path to re-deploy a specific
tag manually.
