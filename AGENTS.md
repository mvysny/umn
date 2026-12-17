# U.M.N. — AGENTS.md

## What this is

The U.M.N. is a NoSQL data storage designed to have the following properties:
* The basic storage interface only offers a very simple key-value storage capabilities
* Designed to be enhanced easily with indices and synchronization capabilities
* Blazingly fast - [H2's MVStore](https://www.h2database.com/html/mvstore.html) storage is 10-100x faster than sqlite3 or any other SQL database.

## Promises

- **Runs on Android, minSdk 24 (7.0)**, Aedict's and Aedict Reader's floor. `umn-core`, `umn-proxy-protocol` and `umn-proxy-client` target Java 17 bytecode, which Android Gradle Plugin 8+ desugars, and keep to the Java APIs and dependencies API 24 has.
- **A dumb core.** The storage is a UUID → blob map with three mutations; every other capability is a layer over it, behind the one `UMN` facade. See `D_three_op_log`, `D_one_facade`.
- **0.15-compatible on the wire both ways, on disk one way.** Every later release syncs with 0.15 nodes and proxy servers, and opens any file 0.9 or a later release wrote, migrating it in place; an older release never opens a newer file, as no node or proxy server is ever downgraded. See `D_frozen_0_15_formats`.

## Design docs

| File | Owns | Loaded |
|---|---|---|
| `README.md`, module `README.md`s | the pitch, usage, the user-facing sync and proxy-server docs | — |
| `CONTRIBUTING.md` | running the tests by hand, and the release flow | — |
| `CHANGELOG.md` | what each release changes for a user; a `Breaking:` line and its migration | — |
| `AGENTS.md` (this) | promises, invariants, the module map, conventions, commands | every turn |
| `design/decisions.md` | why this and not that — `D_` entries, FAQ-shaped | lazy |
| `design/research.md` | what H2 MVStore and the off-the-shelf sync databases actually do — `R_` entries, each claim with its provenance | lazy |
| KDoc | what one symbol does and why it is shaped so | at the symbol |

Every fact lives in exactly one of these; the others link to it. `design/ideas/` holds ideas not
yet acted on, one per file; an idea is deleted once implemented or rejected, its lasting facts
moved to the files above first.

## Invariants

- **A local change goes through `UMN`'s writes, a pulled record through `UMN.applyPulled()`.** A write to the store below them leaves the indices stale and, if local, is never sent; a pulled record through the writes is recorded again and echoes through the global log forever.
- **Applying a `LogRecord` is idempotent.** The pusher re-sends unACKed records and every node replays its own records back.
- **Utility maps are node-local, never synced.** Indices, the mutation log and the log pointer live there; each node rebuilds its own.
- **A `GlobalLogClient` announces records in global-log order, append-only.** Nodes replaying a different order diverge.
- **One `UMN` per `MVStore`.** Two, which only `UMN.open(store: MVStore, …)` allows, share the outgoing buffer unsafely and double-send every change.

## Module map

- `umn-core` — the `UMN` facade, and behind it the MVStore store, indexing, the sync engine.
- `umn-sync-tester` — shared test batteries every `GlobalLogClient` implementation runs; unpublished, for backends built in this repo.
- `umn-proxy-protocol` — the proxy's wire messages (`AbstractMessage`), shared by client and server, so the server carries no okhttp; stdlib only, a record opaque bytes.
- `umn-proxy-client` — websocket `GlobalLogClient` for Android, okhttp only.
- `umn-proxy-server` — standalone websocket proxy server with an MVStore global log and REST admin; Docker image, and a library to embed (`Main`).
- `umn-proxy-server-adminclient` — Kotlin client for the proxy server's REST admin API.
- `umn-compat-0.15` — guards `D_frozen_0_15_formats`: forked UMN 0.15 nodes and HEAD sync through the production proxy-server image (Testcontainers, skipped without Docker) and through HEAD's, in-process; unpublished.
- `umn-kotlinx-test` — proves the README's kotlinx.serialization `DocumentSerializer` example; unpublished, so the serialization compiler plugin never runs on `umn-core`.

## Conventions

- **Kotlin targeting Java 17, Gradle 9 Kotlin DSL.** `kotlin("stdlib")`, never `-jdk8`, in anything Android loads.
- **Library modules use `explicitApi()`**; every public declaration states its visibility.
- **Tests: JUnit 6 Jupiter with `kotlin.test` assertions**; a reusable battery is an abstract class, run as a `@Nested inner class` subclass; every `GlobalLogClient` via the `umn-sync-tester` batteries.
- **Logging through slf4j-api**; `slf4j-simple` only in the proxy server's distribution and in tests.
- **Dependencies live in `gradle/libs.versions.toml`**; an Android-forced pin carries its reason as a comment there.
- **A user-visible change adds a `CHANGELOG.md` line in the same commit.** An API break stays, as a `Breaking:` line with its migration step.
- **Release: Maven Central** through the root build's `publish(artifactId, description)`; a module without the call stays unpublished. The steps are in `CONTRIBUTING.md`.

## Commands

- Any JDK from 17 up runs Gradle, a release included: `-Xjdk-release=17` and `options.release` keep calls on the Java 17 API. CI runs 17, 21 and 25.
- `./gradlew build` — compile and test everything.
- `./gradlew umn-core:test` — one module's tests.
- `./gradlew koverHtmlReport` — line coverage of the shipped modules, merged, in `build/reports/kover/html/`.
- `./gradlew build -x verifyDesignTripwires` and `./gradlew clean umn-proxy-client:build -x test` — what GitHub Actions runs on push, on JDK 17, 21 and 25 (`.github/workflows/build.yml`). CI has Docker but no Caddy, so the Testcontainers tests (`OnProdServerTest`, `ServerUpgradeTest`) run there and `CaddyTest` skips; only a local build runs it.
- CI status, with `gh`: `gh run list --commit $(git rev-parse HEAD)` finds the run, `gh run view <id>` its jobs, `gh run view <id> --log-failed` a failed job's log.
- `./gradlew check` also runs `design/verify_design_tripwires.sh`; CI runs it as a job of its own.
- `./gradlew umn-proxy-server:build -x test` — the proxy server zip, in `umn-proxy-server/build/distributions/`.

## Maintenance of this file

Loaded every turn; cap 34 KB. Over it, in this order:
delete what has no home — status, history, class lists, what the code already says; trim
each line to its fact plus one clause and send the explanation home — why →
`design/decisions.md`, how across symbols → `design/architecture.md`, how in one symbol →
its doc comment, what upstream does → `design/research.md`; only then a module's own
`AGENTS.md`, peripheral modules first, never the core. Never paraphrase a lazy entry into a
line here. `design/verify_design_tripwires.sh` checks the cap and the cites.
