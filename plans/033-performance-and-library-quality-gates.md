# Plan 033: Performance regression gate and library quality checks

> **Executor instructions**: This plan is ten independent PRs, A to J. Execute **one PR section per run**, on its own branch from the latest `origin/master`.
>
> - Follow the section step by step. Run every **Verify** command and confirm the expected result before moving on.
> - If a **STOP** condition occurs, stop and report. Do not improvise.
> - Open the PR with the commit title as the PR title and link this plan and the spec in the body. Do **not** merge it; the maintainer or the coordinator merges. Never change branch protection or repository settings. Where a section needs that, it ends with a **Maintainer step** for the maintainer to run.
> - Repo conventions apply everywhere:
>   - gitmoji commit and PR titles;
>   - no `//` line comments in Kotlin (KDoc only), docstrings instead of inline `#` comments in Python, and a short header comment at most in shell and YAML;
>   - explicit API mode and `allWarningsAsErrors`: Kotlin 2.5's unused-return-value checker is on, so write `val _ = …` for an intentionally ignored result;
>   - 2-space indent; explicit imports, no wildcards;
>   - `./gradlew build` as the global gate.
> - When done, update plan 033's row in `plans/README.md` if the row exists. The maintainer adds the row, because the index has uncommitted edits in the main checkout.
>
> **Drift check (run first, every section)**: `git diff --stat f461789..origin/master -- .github/ convention-plugins/ build.gradle.kts settings.gradle.kts gradle/ anchor/build.gradle.kts anchor/src/commonMain scripts/ CLAUDE.md .editorconfig`
> On drift in a file your section edits, re-read that file and adapt the step. Treat it as a STOP only when an excerpt the step depends on no longer exists. Expected drift:
> - PR #278 (plan 026) rewrites `AnchorRuntime.cancellable`. The benchmarks use only its signature.
> - Plan 029 may have landed B0, which is PR B here.
> - Plan 007 may have added `InternalAnchorApi`.
> - Plan 027 may have created `CHANGELOG.md`.

## Status

- **Delivered (2026-12-22)**: A #313, B #314, C #315, D #317, E #318 (stacked on D), F #320 (stacked on E), H #316. Deferred: G (calibration window), I (needs plan 027 CHANGELOG.md), J (needs empty PR queue).
- **Priority**: P2. These are test-infra gaps that let regressions ship unnoticed.
- **Effort**: L overall. Per PR: A S, B S, C S, D M, E M, F S, G S, H S, I S, J S.
- **Risk**: LOW. No runtime behavior changes. The only edits to published modules are build configuration (ABI validation, dependency locking, a benchmark compilation that is not published) and, in J, formatting.
- **Category**: CI / test-infra / tech-debt
- **Planned at**: origin/master `f461789`, 2026-12-22 (Kotlin 2.5.0, Gradle 9.9.4)
- **Spec**: [`plans/specs/033-performance-and-library-quality-gates.md`](specs/033-performance-and-library-quality-gates.md). Read §3 (what is adopted and why), §4.2–4.5 (gate design) and §6 (open questions and defaults) before starting.
- **Gating**: All PRs proceed on the spec's defaults (Q1–Q7). PR G additionally needs the calibration criteria in §4.5 to pass. PR I needs plan 027's `CHANGELOG.md` on master. PR J must land with no other open PR.

## Why this matters

Six commits rewrote the runtime's hot paths in one quarter, and none of them was measured. Nothing in CI would stop a 2× slowdown, or a new allocation on every `reduce`, `post` or `emit`. At the same time, the library's consumer contract drifts without review:

- There is no ABI baseline.
- #311 auto-merged a Kotlin 2.5.0 stdlib floor onto every consumer.
- 0.1.9's breaking changes had no CHANGELOG entries.
- CI broke for weeks on an untracked Action.
- The declared code style (282 ktlint violations) and the no-`//` rule are enforced by hand.

This plan adds a base-vs-head benchmark gate tuned for noisy shared runners, and a few cheap, deterministic contract checks. Each one names the failure it prevents (spec §3).

## Current state (at `f461789`)

- **`.github/workflows/pr_check.yml`**: jobs `verify doc versions`, `verify llms-full.txt is up to date`, and `build and test`. The last is the only required check (branch protection: strict, linear history, squash-only, 1 approval, `dismiss_stale_reviews`). It runs:

  ```yaml
      - name: run tests
        run: ./gradlew build --no-daemon

      # publish_docs.yml only deploys the site when Dokka succeeds, so break the
      # build here instead of silently stalling docs deploys after a merge.
      - name: generate API reference
        run: ./gradlew :dokkaGenerate --no-daemon
  ```

- **`.github/dependabot.yml`**: one `gradle` entry, cron `0 10 * * mon%2`, group `gradle-minor-patch`.
- **`.github/workflows/dependabot-auto-merge.yml`**: `pull_request_target`; when `github.actor == 'dependabot[bot]'` and the update is not semver-major, it approves and runs `gh pr merge --auto --squash`.
- **`convention-plugins/src/main/kotlin/`**:
  - `dev.kioba.kmp-library.gradle.kts`: `explicitApi()`, `allWarningsAsErrors`, targets `jvm("desktop")`, `android { … }`, `iosArm64()`, `iosSimulatorArm64()`. Applied only by `anchor`, `anchor-compose` and `anchor-test`.
  - `dev.kioba.publish.gradle.kts`: vanniktech publishing; applies `dev.kioba.dokka`.
  - `dev.kioba.dokka.gradle.kts`.
- **`anchor/build.gradle.kts`**: plugins `dev.kioba.kmp-library` and `dev.kioba.publish`. `commonMain` uses `libs.kotlin.coroutinesCore` and `libs.lifecycle.viewmodel.core`; `commonTest` uses `kotlin-test` and `coroutines-test`.
- **Root `build.gradle.kts`**: plugin aliases with `apply(false)`, plus `dokka` aggregation.
- **`gradle.properties`**: `org.gradle.configuration-cache=true`, `org.gradle.caching=true`.
- **Ubuntu CI cross-compiles the iOS klibs.** Run `51086270148` shows `:anchor:compileKotlinIosArm64` on `ubuntu-latest`.
- **Hot paths** (`anchor/src/commonMain/kotlin/dev/kioba/anchor/`):
  - `internal/AnchorRuntime.kt`: `subscribe()` :138, `reduce` :165, `cancellable` :213, `post` :250, `emit` :257, `consumeInitial()` :91.
  - `internal/SignalBus.kt`: `post` :52, `signals` :71, `signalsMatching` :83.
  - `internal/Inbox.kt`: `deliver` :65.
  - `internal/CollectSupervised.kt`: undispatched launches in the caller's context.
  - `viewmodel/ContainerViewModel.kt`: `execute` :70, `init` :94; both use `viewModelScope.launch(Dispatchers.Default)`.
- **Precedent for building a `ContainerViewModel` on desktop**: `anchor/src/desktopTest/kotlin/dev/kioba/anchor/InitUnhandledFailureJvmTest.kt:48-56` uses `ViewModelStore` + `ViewModelProvider.create(owner, factory)[ContainerViewModel::class]`.
- **Not present**: `*/api/`, lockfiles, `CHANGELOG.md`, any benchmark, any ktlint or Spotless config beyond `.editorconfig`.
- **Line comments**: 45 `//` comments in tracked `*.kt` files. Example: `git grep -n -E '(^|[[:space:]])//' -- '*.kt'`.

## Commands you will need

| Purpose | Command | Expected |
|---|---|---|
| Fast loop (anchor) | `./gradlew :anchor:desktopTest` | BUILD SUCCESSFUL |
| Global gate | `./gradlew build` | BUILD SUCCESSFUL |
| Docs gate | `./gradlew :dokkaGenerate` | BUILD SUCCESSFUL |
| ABI dump / check (after B) | `./gradlew updateKotlinAbi` / `./gradlew checkKotlinAbi` | files under `*/api/` / exit 0 |
| Dependency lock refresh / check (after C) | `./gradlew checkDependencySurface --write-locks` / `./gradlew checkDependencySurface` | lockfiles written / exit 0 |
| Benchmark smoke (after D) | `./gradlew :anchor:desktopBenchmarkSmokeBenchmark` | all 11 entries run |
| Benchmark jar (after D) | `./gradlew :anchor:desktopBenchmarkBenchmarkJar` | one jar in `anchor/build/benchmarks/desktopBenchmark/jars/` |
| Metrics script tests (after E) | `python3 -m unittest discover -s scripts/metrics -p 'test_*.py'` | OK |
| Workflow lint (after A) | `docker run --rm -v "$PWD:/repo" --workdir /repo rhysd/actionlint:1.7.12 -color` | no output, exit 0 |

## Execution order and dependencies

| Order | PR | Title (commit + PR) | Depends on |
|---|---|---|---|
| 1 | A | `👷 Track GitHub Actions with Dependabot and lint workflows with actionlint` | none |
| 2 | B | `🏗️ Enable Kotlin ABI validation for the published modules` | none (this is plan 029's B0) |
| 3 | C | `🏗️ Lock the dependency graphs the published modules hand to consumers` | none |
| 4 | D | `🧪 Add JMH benchmarks for the anchor runtime hot paths` | none (B helps: proves benchmarks stay out of the ABI dump) |
| 5 | E | `👷 Compare runtime benchmarks against the base branch on every PR` | D merged |
| 6 | F | `👷 Report artifact sizes and contract changes on every PR` | E merged |
| 7 | H | `🔥 Remove line comments from Kotlin sources and fail the build on new ones` | none (can land any time) |
| 8 | I | `👷 Require a CHANGELOG entry for consumer-visible changes` | plan 027's `CHANGELOG.md` on master; best after B and C |
| 9 | G | `👷 Enforce the metrics gate` | E and F merged, plus the calibration window (spec §4.5) |
| 10 | J | `🎨 Format Kotlin sources with ktlint through Spotless` | last; no other open PR |

Every PR leaves CI green on its own. The new metrics workflow stays non-blocking (shadow mode) until G.

---

## PR A: Dependabot for GitHub Actions and actionlint

**Branch**: `ci/033a-workflow-hygiene` · **Commit**: `👷 Track GitHub Actions with Dependabot and lint workflows with actionlint`

**Delivered note**: Dependabot auto-merge now excludes the `github_actions` ecosystem.

**Prevents**: the next setup-android-v3-style breakage or Node runtime deprecation going unnoticed, and expression or shell mistakes in release-only workflows (`cut-release.yml`, `package-publish.yml`) surfacing only at release time.

**Files**: `.github/dependabot.yml`, `.github/workflows/workflow-lint.yml` (create), plus any workflow that actionlint flags.

**Steps**

1. Append to `.github/dependabot.yml`, under `updates:`, after the `gradle` entry:

   ```yaml
     - package-ecosystem: "github-actions"
       directory: "/"
       schedule:
         interval: "cron"
         cronjob: "0 10 * * mon%2"
         timezone: "UTC"
       groups:
         github-actions-minor-patch:
           patterns:
             - "*"
           update-types:
             - "minor"
             - "patch"
   ```

2. Create `.github/workflows/workflow-lint.yml`:

   ```yaml
   name: 'workflow lint'

   on:
     pull_request:
       paths:
         - '.github/workflows/**'
         - '.github/dependabot.yml'
     push:
       branches:
         - master
       paths:
         - '.github/workflows/**'

   jobs:
     actionlint:
       name: 'actionlint'
       runs-on: ubuntu-latest
       permissions:
         contents: read
       steps:
         - name: checkout project
           uses: actions/checkout@v4

         - name: Lint workflows (actionlint + shellcheck)
           run: docker run --rm -v "$PWD:/repo" --workdir /repo rhysd/actionlint:1.7.12 -color
   ```

3. Run actionlint locally with the "Workflow lint" command. Fix every finding in the existing workflows with the smallest change that keeps behavior identical: typically quoting `"$VAR"`, or moving `${{ }}` interpolation inside `run:` into `env:`.

**Verify**

- The actionlint command prints nothing and exits 0.
- `git diff --stat` touches only `.github/`.
- On the PR, the `actionlint` job is green.

**Acceptance**: Dependabot lists a `github-actions` ecosystem; `workflow lint` runs on workflow PRs; existing workflows are lint-clean.

**STOP if** fixing a finding would change what `cut-release.yml` or `package-publish.yml` does, as opposed to how it is quoted. Report the finding instead.

---

## PR B: Kotlin ABI validation (plan 029 B0)

**Branch**: `build/033b-abi-validation` · **Commit**: `🏗️ Enable Kotlin ABI validation for the published modules`

**Delivered note**: Kotlin 2.5.0's DSL is `exclude { }`, not `excluded { }`. The Android target produces its own dump, so there are nine dump files (desktop, android, klib × 3 modules).

**Prevents**: binary-incompatible changes shipping unnoticed, such as the facade-class rename spec 029 §1.3 measured. Intentional breaks become reviewed dump diffs.

**Pre-check**: if `git grep -n abiValidation -- convention-plugins` already matches (plan 029 B0 landed), skip to Verify. Then add only the `filters` block from step 1 if it is missing, and stop there.

**Files**: `convention-plugins/src/main/kotlin/dev.kioba.kmp-library.gradle.kts`, `anchor/api/**`, `anchor-compose/api/**`, `anchor-test/api/**` (generated), `CLAUDE.md`.

**Steps**

1. In `dev.kioba.kmp-library.gradle.kts`:
   - add `import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation`;
   - inside `kotlin { }`, directly after `explicitApi()`, add:

   ```kotlin
     @OptIn(ExperimentalAbiValidation::class)
     abiValidation {
       filters {
         exclude {
           annotatedWith.add("dev.kioba.anchor.InternalAnchorApi")
         }
       }
     }
   ```

   Add one sentence to a file-level KDoc block at the top of the file. If the file has no KDoc block, create one in the style of `dev.kioba.dokka.gradle.kts`. The sentence says that this convention enables KGP ABI validation for every published module, that `checkKotlinAbi` runs in `check`, and that `@InternalAnchorApi` declarations (plan 007, `BINARY` retention) are excluded from the dumps.
2. Run `./gradlew updateKotlinAbi`, then `find anchor/api anchor-compose/api anchor-test/api -type f | sort`.
3. Negative control. This is plan 029 A3; it proves the gate bites.
   1. Run `git mv anchor-compose/src/commonMain/kotlin/dev/kioba/anchor/compose/LocalScope.kt anchor-compose/src/commonMain/kotlin/dev/kioba/anchor/compose/LocalAnchor.kt`.
   2. Run `./gradlew :anchor-compose:checkKotlinAbi`. It must fail with `ABI has changed`, and the diff shows `LocalScopeKt` → `LocalAnchorKt`.
   3. Undo the rename with `git mv` back.
   4. Run `./gradlew :anchor-compose:checkKotlinAbi`, which must exit 0.
4. In `CLAUDE.md` → "Code Quality", add:

   ```bash
   # Public API (ABI) dumps: committed under <module>/api/, checked by `check`
   ./gradlew checkKotlinAbi            # fails on any public/binary API change
   ./gradlew updateKotlinAbi           # after an intended API change; commit the dump diff
   ```

**Verify**

- Step 2 lists a desktop dump (`api/desktop/`), an Android dump (`api/android/`) and one `*.klib.api` per module: nine files in total.
- `head -20 anchor/api/*.klib.api` shows a `Targets:` line naming `iosArm64` and `iosSimulatorArm64`.
- `./gradlew checkKotlinAbi` exits 0, and `./gradlew build` exits 0.
- `./gradlew :dokkaGenerate` exits 0.
- On the PR, `build and test` is green on ubuntu.

**Acceptance**: the dumps are committed; `check` includes `checkKotlinAbi`; the negative control failed then passed; `CLAUDE.md` documents the update command.

**STOP if**:
- `abiValidation` or `exclude` does not resolve under Kotlin 2.5.x. Report the KGP error; do not switch to the BCV plugin.
- The klib dump is missing the iOS targets on CI.
- Step 3 does not fail.

**After merge**: plan 029's executor skips B0 and runs A3 against these committed dumps. Plan 007 must run `updateKotlinAbi`; its annotated declarations drop out of the dumps.

---

## PR C: Dependency-surface lock for the published modules

**Branch**: `build/033c-dependency-surface` · **Commit**: `🏗️ Lock the dependency graphs the published modules hand to consumers`

**Delivered note**: `files(...)` resolution hits Android variant ambiguity, so the task walks the resolved graph instead and fails on unresolved results. `--write-locks` also writes a root `settings-gradle.lockfile`. It pins nothing and is committed so the command stays idempotent.

**Prevents**: a dependency bump silently changing what consumers receive. #311 auto-merged a `kotlin-stdlib` 2.5.0 floor for every consumer. After this PR, such a bump fails `build and test` until someone accepts it on purpose (spec §4.6).

**Files**: `convention-plugins/src/main/kotlin/dev.kioba.dependency-surface.gradle.kts` (create), `convention-plugins/src/main/kotlin/dev.kioba.publish.gradle.kts`, `anchor/dependency-surface.lockfile`, `anchor-compose/dependency-surface.lockfile`, `anchor-test/dependency-surface.lockfile` (generated), `CLAUDE.md`.

**Steps**

1. Discover the configuration names:

   ```bash
   ./gradlew -q :anchor:resolvableConfigurations | grep -E '^Configuration ' | grep -iE 'runtimeclasspath|compileklibraries'
   ```

   Pick exactly these four per module:
   - `desktopRuntimeClasspath`;
   - the Android **main** runtime classpath (likely `androidRuntimeClasspath` or `androidMainRuntimeClasspath`; never a `*Test*` / `*HostTest*` / `*DeviceTest*` one);
   - `iosArm64CompileKlibraries`;
   - `iosSimulatorArm64CompileKlibraries`.

   Record the exact names in the PR description.
2. Create `dev.kioba.dependency-surface.gradle.kts`, with the names from step 1 substituted:

   ```kotlin
   /**
    * Locks the dependency graphs that consumers of a published module receive, so that a change to them fails the
    * build until it is accepted on purpose.
    *
    * The locked configurations are the runtime classpath of each platform the module publishes for. Their lock state is
    * kept in `dependency-surface.lockfile` next to the module's build file. The name is deliberately not
    * `gradle.lockfile`: Dependabot rewrites files with that name, and a human should see every change to what consumers
    * receive. `checkDependencySurface` runs in `check` and resolves the locked graphs; resolution fails when a graph
    * differs from the lock state. To accept a change, run `./gradlew checkDependencySurface --write-locks`, commit the
    * lockfiles and add a CHANGELOG entry.
    */
   val surfaceConfigurations: List<String> =
     listOf(
       "desktopRuntimeClasspath",
       "androidRuntimeClasspath",
       "iosArm64CompileKlibraries",
       "iosSimulatorArm64CompileKlibraries",
     )

   dependencyLocking {
     lockFile.set(layout.projectDirectory.file("dependency-surface.lockfile"))
     lockMode.set(LockMode.STRICT)
   }

   configurations.configureEach {
     if (name in surfaceConfigurations) {
       resolutionStrategy.activateDependencyLocking()
     }
   }

   tasks.register("checkDependencySurface") {
     group = LifecycleBasePlugin.VERIFICATION_GROUP
     description = "Resolves the dependency graphs consumers receive and fails when they differ from the lockfile."
     val graphs: FileCollection = files(surfaceConfigurations.map { configurations.named(it) })
     inputs.files(graphs).withPropertyName("surface")
     doLast { logger.lifecycle("Dependency surface matches dependency-surface.lockfile ({} files).", graphs.files.size) }
   }

   tasks.named("check") { dependsOn("checkDependencySurface") }
   ```

   Add whatever imports the kotlin-dsl compiler requests (for example `org.gradle.api.artifacts.dsl.LockMode`). Configuration-cache rule: the `doLast` action may capture only the task-local `graphs` value, never a script-level property. A captured script instance fails to serialize. Resolving the files inside the action is what triggers lock validation.
3. In `dev.kioba.publish.gradle.kts`, add `id("dev.kioba.dependency-surface")` to its `plugins {}` block, and extend its KDoc with one sentence saying so.
4. Run `./gradlew checkDependencySurface --write-locks`. Then check:
   - `ls */dependency-surface.lockfile` lists three files;
   - in each, the configuration list after `=` names all four configurations, and the last line is `empty=…`.
5. Run the negative control without network:
   1. Delete the `org.jetbrains.kotlinx:kotlinx-coroutines-core…` line(s) from `anchor/dependency-surface.lockfile`.
   2. Run `./gradlew :anchor:checkDependencySurface`. It must fail, naming the coroutines module as "not part of the dependency lock state".
   3. Restore the file with `git checkout -- anchor/dependency-surface.lockfile` and re-run, which must pass.
6. Add to `CLAUDE.md` → "Code Quality":

   ```bash
   # Dependencies consumers receive: locked in <module>/dependency-surface.lockfile, checked by `check`
   ./gradlew checkDependencySurface --write-locks   # accept a change; commit the lockfiles + a CHANGELOG entry
   ```

**Verify**

- Run `./gradlew checkDependencySurface` twice. The second run prints `Reusing configuration cache.`
- Running `--write-locks` again leaves `git status` clean (idempotent).
- `./gradlew build` exits 0, and `./gradlew :dokkaGenerate` exits 0.
- On the PR, `build and test` is green on ubuntu, and `ios check` (macOS) is green when triggered manually with `gh workflow run ios_check.yml --ref build/033c-dependency-surface`.

**Acceptance**: three lockfiles are committed; `check` fails on graph drift; the negative control behaved as described; `CLAUDE.md` documents the refresh command; `dependabot-auto-merge.yml` is unchanged (spec §4.6 explains why).

**STOP if**:
- A configuration from step 1 does not exist for a module.
- Locking makes any task other than `checkDependencySurface` fail on a fresh lockfile.
- The configuration cache reports a problem from this script.
- `ios check` fails on macOS with a lock error. That would mean the graph is host-dependent. Report the differing lines.

**Maintainer note**: from now on, a Dependabot bump of Kotlin, coroutines, lifecycle or Compose Multiplatform runtime fails `build and test`. Check out the branch, run the refresh command, commit, review, and approve. Spec Q3 covers this.

---

## PR D: JMH benchmarks for the runtime hot paths

**Branch**: `perf/033d-benchmarks` · **Commit**: `🧪 Add JMH benchmarks for the anchor runtime hot paths`

**Delivered note**: `check` depends on `compileBenchmarkKotlinDesktop`, not on the JMH jar. Building the jar in `check` added 2 to 3 min to `build and test`; compiling the Kotlin sources still stops benchmark rot, and the metrics workflow builds the jar.

**Prevents**: nothing by itself. It provides the measurements E compares. Compiling the benchmarks in `check` prevents benchmark rot.

**Files**: `gradle/libs.versions.toml`, root `build.gradle.kts`, `anchor/build.gradle.kts`, `anchor/src/desktopBenchmark/kotlin/dev/kioba/anchor/benchmark/*.kt` (create), `CLAUDE.md`, and possibly `convention-plugins/src/main/kotlin/dev.kioba.dokka.gradle.kts` (step 6).

**Steps**

1. Catalog: add the version `kotlinxBenchmark = "0.6.0"`, the library `kotlinx-benchmark-runtime = { module = "org.jetbrains.kotlinx:kotlinx-benchmark-runtime", version.ref = "kotlinxBenchmark" }`, and the plugin `kotlinx-benchmark = { id = "org.jetbrains.kotlinx.benchmark", version.ref = "kotlinxBenchmark" }`. In the root `build.gradle.kts`, add `alias(libs.plugins.kotlinx.benchmark).apply(false)`.
2. In `anchor/build.gradle.kts`, add `alias(libs.plugins.kotlinx.benchmark)` to `plugins {}`, and add:

   ```kotlin
   kotlin {
     jvm("desktop") {
       compilations.create("benchmark") {
         associateWith(this@jvm.compilations.getByName("main"))
       }
     }

     sourceSets {
       named("desktopBenchmark") {
         dependencies {
           implementation(libs.kotlinx.benchmark.runtime)
         }
       }
     }
   }

   benchmark {
     targets {
       register("desktopBenchmark")
     }
     configurations {
       named("main") {
         warmups = 3
         iterations = 5
         iterationTime = 300
         iterationTimeUnit = "ms"
         mode = "avgt"
         outputTimeUnit = "ns"
       }
       register("smoke") {
         warmups = 1
         iterations = 1
         iterationTime = 100
         iterationTimeUnit = "ms"
         mode = "avgt"
         outputTimeUnit = "ns"
       }
     }
   }

   tasks.named("check") {
     dependsOn("compileBenchmarkKotlinDesktop")
   }
   ```

   Merge the `sourceSets` entry into the existing `sourceSets {}` block. Then run `./gradlew :anchor:tasks --all | grep -i benchmark` and confirm the three task names used in this plan: `desktopBenchmarkBenchmarkJar`, `desktopBenchmarkBenchmark` and `desktopBenchmarkSmokeBenchmark`. If the names differ, use the real names consistently in this PR and in E, and note them in the PR description.
3. Write the benchmarks in `anchor/src/desktopBenchmark/kotlin/dev/kioba/anchor/benchmark/`.

   **Normative rules (spec §4.1)**:
   - each `@State` class is `public open class` with `@State(Scope.Thread)`;
   - JMH annotations come from `org.openjdk.jmh.annotations`;
   - suspend paths run in one `runBlocking` per invocation over a batch, with `@OperationsPerInvocation`;
   - each benchmark returns an `Int` derived from its work;
   - waits use `>=`, never `==`, so a semantic change cannot hang a benchmark;
   - each class carries KDoc naming the path it measures and the regression it guards;
   - no `//` comments.

   The code below is the reference implementation. Small compile fixes are expected; the measured paths, parameters and batch sizes are normative.

   `BenchFixtures.kt`:

   ```kotlin
   package dev.kioba.anchor.benchmark

   import dev.kioba.anchor.EmptyEffect
   import dev.kioba.anchor.Event
   import dev.kioba.anchor.Signal
   import dev.kioba.anchor.ViewState
   import dev.kioba.anchor.internal.AnchorRuntime

   /** Operations per JMH invocation for the batched single-threaded benchmarks. */
   internal const val BATCH: Int = 256

   /** Events per JMH invocation for [EventBenchmark]; larger, so per-invocation start-up stays a few percent. */
   internal const val EVENT_BATCH: Int = 512

   /** Actions per JMH invocation for the ViewModel round trip. */
   internal const val VM_BATCH: Int = 64

   /** State of every benchmark anchor: a counter reducers increment, and how many handlers have seen `Created`. */
   internal data class BenchState(
     val count: Int = 0,
     val ready: Int = 0,
   ) : ViewState

   /** The signal benchmarks post. */
   internal data object Ping : Signal

   /** The event benchmarks emit. */
   internal data object Bump : Event

   /** The runtime the single-threaded benchmarks drive directly, through internal API, on the benchmark thread. */
   internal typealias BenchRuntime = AnchorRuntime<EmptyEffect, BenchState, Nothing>

   /** A runtime with no init and no subscriptions. */
   internal fun plainRuntime(): BenchRuntime =
     BenchRuntime(
       initialState = { BenchState() },
       effectScope = { EmptyEffect },
     )
   ```

   `ReduceBenchmark.kt`. This measures one `reduce {}`: the reducer call plus the `MutableStateFlow.update` compare-and-set.

   ```kotlin
   @State(Scope.Thread)
   public open class ReduceBenchmark {
     private val runtime: BenchRuntime = plainRuntime()

     @Benchmark
     public fun reduce(): Int {
       runtime.reduce { copy(count = count + 1) }
       return runtime.state.count
     }
   }
   ```

   `SignalBenchmark.kt`. With `mode`:
   - `live`: `post` to an accept-all collector;
   - `typed`: `post` to a `signalsMatching` collector, the `HandleSignal` path;
   - `held`: no collector, so every post takes the hold-until-accepted path at capacity.

   ```kotlin
   @State(Scope.Thread)
   public open class SignalBenchmark {
     @Param("live", "typed", "held")
     public var mode: String = "live"

     private val runtime: BenchRuntime = plainRuntime()

     @Benchmark
     @OperationsPerInvocation(BATCH)
     public fun post(): Int =
       runBlocking {
         var received = 0
         val collector =
           when (mode) {
             "live" -> launch(start = CoroutineStart.UNDISPATCHED) { runtime.signals.collect { received++ } }
             "typed" ->
               launch(start = CoroutineStart.UNDISPATCHED) {
                 runtime.signalsMatching { it is Ping }.collect { received++ }
               }
             else -> null
           }
         repeat(BATCH) { runtime.post { Ping } }
         if (collector != null) {
           while (received < BATCH) yield()
           collector.cancelAndJoin()
         }
         received + runtime.state.count
       }
   }
   ```

   `EventBenchmark.kt`. With `handlers` ∈ {1, 4}, it emits `EVENT_BATCH` events through `subscribe()` into `handlers` `connect<Bump>` handlers. Each handler reduces through `.anchor {}`.

   ```kotlin
   @State(Scope.Thread)
   public open class EventBenchmark {
     @Param("1", "4")
     public var handlers: Int = 1

     @Benchmark
     @OperationsPerInvocation(EVENT_BATCH)
     public fun emit(): Int =
       runBlocking {
         val fanOut = handlers
         val runtime =
           BenchRuntime(
             initialState = { BenchState() },
             effectScope = { EmptyEffect },
             subscriptions = {
               repeat(fanOut) {
                 connect<Bump> { events -> events.anchor { reduce { copy(count = count + 1) } } }
               }
             },
           )
         val subscriber = launch(start = CoroutineStart.UNDISPATCHED) { runtime.subscribe() }
         repeat(EVENT_BATCH) { runtime.emit { Bump } }
         val done = runtime.viewState.first { it.count >= EVENT_BATCH * fanOut }.count
         subscriber.cancelAndJoin()
         done
       }
   }
   ```

   `CancellableBenchmark.kt`. With `mode`:
   - `sequential`: each call completes before the next;
   - `replace`: `BATCH` callers, each cancelling the previous caller's still-running same-key job, which is the debounce pattern.

   ```kotlin
   @State(Scope.Thread)
   public open class CancellableBenchmark {
     @Param("sequential", "replace")
     public var mode: String = "sequential"

     private val runtime: BenchRuntime = plainRuntime()

     @Benchmark
     @OperationsPerInvocation(BATCH)
     public fun cancellable(): Int =
       runBlocking {
         var started = 0
         if (mode == "sequential") {
           repeat(BATCH) { runtime.cancellable(KEY) { started++ } }
         } else {
           val callers =
             List(BATCH) {
               launch(start = CoroutineStart.UNDISPATCHED) {
                 runtime.cancellable(KEY) {
                   started++
                   awaitCancellation()
                 }
               }
             }
           callers.dropLast(1).joinAll()
           callers.last().cancelAndJoin()
         }
         started
       }

     private companion object {
       const val KEY: String = "bench"
     }
   }
   ```

   `StartupBenchmark.kt`. One full start of an anchor: construction, `init`, `subscribe()` with two handlers until the first has seen `Created`, then teardown. It mirrors `ContainerViewModel.init` without the ViewModel.

   ```kotlin
   @State(Scope.Thread)
   public open class StartupBenchmark {
     @Benchmark
     public fun startup(): Int =
       runBlocking {
         val runtime =
           BenchRuntime(
             initialState = { BenchState() },
             effectScope = { EmptyEffect },
             init = { reduce { copy(count = 1) } },
             subscriptions = {
               connect<Created> { events -> events.anchor { reduce { copy(ready = ready + 1) } } }
               connect<Bump> { events -> events.anchor { reduce { copy(count = count + 1) } } }
             },
           )
         runtime.consumeInitial()
         val subscriber = launch(start = CoroutineStart.UNDISPATCHED) { runtime.subscribe() }
         val state = runtime.viewState.first { it.ready >= 1 }
         subscriber.cancelAndJoin()
         state.count
       }
   }
   ```

   `ContainerViewModelBenchmark.kt`. This is report-only (spec §4.1). It uses the public path a consumer uses: `anchorContainerViewModelFactory`, then `ViewModelProvider.create`, then `ContainerViewModel` on `Dispatchers.Default`, cleared through `ViewModelStore.clear()`.

   ```kotlin
   @State(Scope.Thread)
   public open class ContainerViewModelBenchmark {
     private val store: ViewModelStore = ViewModelStore()
     private val viewModel: ContainerViewModel<EmptyEffect, BenchState, Nothing> = provideViewModel(store)
     private var expected: Int = 0

     @TearDown(Level.Trial)
     public fun tearDown() {
       store.clear()
     }

     @Benchmark
     @OperationsPerInvocation(VM_BATCH)
     public fun executeRoundTrip(): Int =
       runBlocking {
         expected += VM_BATCH
         repeat(VM_BATCH) { viewModel.execute { reduce { copy(count = count + 1) } } }
         viewModel.viewState.first { it.count >= expected }.count
       }

     @Benchmark
     public fun startupAndClear(): Int =
       runBlocking {
         val scratch = ViewModelStore()
         val ready = provideViewModel(scratch).viewState.first { it.ready >= 1 }.ready
         scratch.clear()
         ready
       }
   }

   /** Builds a [ContainerViewModel] the way `RememberAnchor` does, through the public factory. */
   private fun provideViewModel(
     store: ViewModelStore,
   ): ContainerViewModel<EmptyEffect, BenchState, Nothing> {
     val factory =
       anchorContainerViewModelFactory<EmptyEffect, BenchState> {
         create<EmptyEffect, BenchState, Nothing>(
           effectScope = { EmptyEffect },
           initialState = { BenchState() },
           subscriptions = {
             connect<Created> { events -> events.anchor { reduce { copy(ready = ready + 1) } } }
           },
         )
       }
     val owner =
       object : ViewModelStoreOwner {
         override val viewModelStore: ViewModelStore = store
       }
     @Suppress("UNCHECKED_CAST")
     return ViewModelProvider.create(owner, factory)[ContainerViewModel::class] as
       ContainerViewModel<EmptyEffect, BenchState, Nothing>
   }
   ```

   If JMH rejects a Kotlin `@Param var` (private backing field), add `@JvmField` to the property and keep it `public`.
4. Run `./gradlew :anchor:desktopBenchmarkSmokeBenchmark`. All 11 entries must run:
   - `ReduceBenchmark.reduce`;
   - `SignalBenchmark.post` × 3;
   - `EventBenchmark.emit` × 2;
   - `CancellableBenchmark.cancellable` × 2;
   - `StartupBenchmark.startup`;
   - `ContainerViewModelBenchmark` × 2.
5. Check that the jar is runnable and the GC profiler works:

   ```bash
   ./gradlew :anchor:desktopBenchmarkBenchmarkJar
   JAR=$(ls anchor/build/benchmarks/desktopBenchmark/jars/*.jar)
   java -jar "$JAR" -l
   java -jar "$JAR" -f 1 -wi 1 -i 1 -w 100ms -r 100ms -bm avgt -tu ns -prof gc -rf json -rff /tmp/jmh-smoke.json 'ReduceBenchmark'
   python3 -c 'import json;r=json.load(open("/tmp/jmh-smoke.json"))[0];print(r["primaryMetric"]["score"], [k for k in r["secondaryMetrics"] if "alloc.rate.norm" in k])'
   ```

   `-l` lists 7 benchmark methods. The last command prints a score and a key containing `alloc.rate.norm`.
6. Containment:
   - `./gradlew checkKotlinAbi` (if B landed) exits 0, and `git status anchor/api` is clean: the benchmark classes are not in the dump.
   - Run `./gradlew :dokkaGenerate` and then `grep -rl "dev.kioba.anchor.benchmark" build/dokka/html | head`. It must print nothing. If it prints files, add to `dev.kioba.dokka.gradle.kts`, inside `dokka { }`, `dokkaSourceSets.matching { it.name.endsWith("Benchmark") }.configureEach { suppress.set(true) }` with one KDoc sentence, and re-check.
   - Run `./gradlew :anchor:publishToMavenLocal -Dmaven.repo.local=/tmp/m2-033d` and then `unzip -l /tmp/m2-033d/dev/kioba/anchor/anchor-desktop/*/anchor-desktop-*[0-9].jar | grep -c benchmark`. It must print `0`.
7. Add to `CLAUDE.md`, as a new "### Benchmarks" subsection under "Build Commands":

   ```bash
   ./gradlew :anchor:desktopBenchmarkSmokeBenchmark   # every benchmark once, quickly (~20 s)
   ./gradlew :anchor:desktopBenchmarkBenchmark        # full local run
   # Sources: anchor/src/desktopBenchmark (internal access via associateWith). CI compares base vs head (plan 033).
   ```

**Verify**: `./gradlew build` exits 0 (it now includes the jar), and `build and test` is green on the PR.

**Acceptance**: 11 JMH entries run; the jar is self-contained and runs with `-prof gc`; benchmarks are compiled in `check`; they are absent from the ABI dump, Dokka and the published jar; `CLAUDE.md` documents the commands.

**STOP if**:
- kotlinx-benchmark 0.6.0 fails to apply or generate. Retry with `0.5.0`, and if that also fails, report.
- `java -jar … -l` fails with a missing class, which means the jar is not self-contained. Report it; the fallback design is in spec §5, a `Sync` task plus `java -cp 'lib/*' org.openjdk.jmh.Main`.
- `ContainerViewModel` cannot be created on the benchmark classpath because of a `Dispatchers.Main` error.
- Any benchmark hangs in the smoke run.
- The benchmark compilation forces a change to a `commonMain` file.

---

## PR E: Benchmark comparison workflow (shadow mode)

**Branch**: `ci/033e-benchmark-comparison` · **Commit**: `👷 Compare runtime benchmarks against the base branch on every PR`

**Delivered note**: the positive control gave an allocation FAIL (+272 B/op) and a time WARN (19 → 25 ns, ×1.32), as the time FAIL threshold is coarse. The drift report headline has its own wording for `workflow_dispatch` runs.

**Prevents**: hot-path time and allocation regressions merging unnoticed. They are reported now, and fail the gate after G. The design and every threshold come from spec §4.2–4.5.

**Depends on**: D merged, so the base has benchmarks.

**Files** (all created):
- `.github/workflows/metrics.yml`;
- `scripts/metrics/scope.sh`, `scripts/metrics/run_ab.sh`, `scripts/metrics/comment.sh`;
- `scripts/metrics/bench.py`, `scripts/metrics/gate.py`;
- `scripts/metrics/test_bench.py`, `scripts/metrics/test_gate.py`;
- edits to `CLAUDE.md`.

**Steps**

1. `scripts/metrics/scope.sh`. It prints step outputs and uses here-strings, not pipes into `grep -q`, because `pipefail` plus SIGPIPE would report false negatives.

   ```bash
   #!/usr/bin/env bash
   # Prints GitHub step outputs saying what the metrics workflow measures for a change.
   # Usage: scope.sh <event-name> <base-sha> <head-ref>
   set -euo pipefail
   EVENT="$1"
   BASE="$2"
   HEAD="$3"

   if [ "$EVENT" != "pull_request" ]; then
     printf 'bench=true\nbench_sources_changed=false\n'
     exit 0
   fi

   CHANGED=$(git diff --name-only "$BASE" "$HEAD")
   BENCH_PATHS='^(anchor/(src/(commonMain|desktopMain|desktopBenchmark)/|build\.gradle\.kts$)|convention-plugins/|gradle/|build\.gradle\.kts$|settings\.gradle\.kts$|gradle\.properties$|scripts/metrics/|\.github/workflows/metrics\.yml$)'

   if grep -qE "$BENCH_PATHS" <<< "$CHANGED"; then echo "bench=true"; else echo "bench=false"; fi
   if grep -q '^anchor/src/desktopBenchmark/' <<< "$CHANGED"; then
     echo "bench_sources_changed=true"
   else
     echo "bench_sources_changed=false"
   fi
   ```

2. `scripts/metrics/run_ab.sh`. This is the only place the JMH flags live; the spec §4.2 explains each flag.

   ```bash
   #!/usr/bin/env bash
   # Runs two JMH benchmark jars on this machine in alternating rounds (ABBA...), so slow drift in machine
   # speed affects both sides alike. Writes <out>/base-<n>.json, <out>/head-<n>.json and <out>/env.txt.
   # Usage: run_ab.sh <base-jar or -> <head-jar> <out-dir> [rounds=5] [benchmark-regex=.*]
   set -euo pipefail

   BASE_JAR="$1"
   HEAD_JAR="$2"
   OUT="$3"
   ROUNDS="${4:-5}"
   INCLUDE="${5:-.*}"
   JVM_ARGS="-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:+UseParallelGC -XX:-DoEscapeAnalysis"

   mkdir -p "$OUT"
   CPU=$(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2- || sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)
   {
     java -version 2>&1
     echo "cpu: ${CPU# }"
     echo "cores: $(getconf _NPROCESSORS_ONLN)"
     echo "rounds: $ROUNDS"
     echo "jvm args: $JVM_ARGS"
   } > "$OUT/env.txt"

   run() {
     local side="$1" jar="$2" round="$3" fail_on_error="$4"
     java -jar "$jar" -f 1 -wi 3 -w 300ms -i 5 -r 300ms -bm avgt -tu ns -prof gc -to 60s \
       -foe "$fail_on_error" -rf json -rff "$OUT/$side-$round.json" -jvmArgsAppend "$JVM_ARGS" "$INCLUDE"
   }

   for round in $(seq 1 "$ROUNDS"); do
     if [ $((round % 2)) -eq 1 ]; then order="base head"; else order="head base"; fi
     for side in $order; do
       if [ "$side" = "head" ]; then
         run head "$HEAD_JAR" "$round" true
       elif [ "$BASE_JAR" != "-" ]; then
         run base "$BASE_JAR" "$round" false || echo "::warning::base round $round exited non-zero; missing base results count as no baseline"
       fi
     done
   done
   ```

3. `scripts/metrics/bench.py` (Python 3 stdlib only; docstrings, no inline comments).

   **CLI**:

   ```
   bench.py --in DIR --ungated REGEX --sources-changed true|false --json OUT.json --md OUT.md
            [--time-warn 1.15] [--time-fail 1.50] [--alloc-fail-bytes 16] [--alloc-fail-rel 0.05]
            [--alloc-warn-bytes 8] [--alloc-warn-rel 0.02]
   ```

   **Status**, written as the top-level `status`:

   | Status | When |
   |---|---|
   | `skipped` | `DIR` is missing (nothing was wanted) |
   | `no-benchmarks` | `DIR/no-benchmarks.txt` exists |
   | `no-baseline` | There are no `base-*.json`; every head key is reported as `NEW` with head numbers |
   | `compared` | Otherwise |

   **Parsing** (JMH `-rf json` is a list of results):
   - The key is `benchmark` with the prefix `dev.kioba.anchor.benchmark.` stripped, plus, when `params` is non-empty, `[k=v,…]` sorted by k. Example: `SignalBenchmark.post[mode=live]`.
   - Time is `primaryMetric.score` (ns/op).
   - Allocation is the `score` of the `secondaryMetrics` entry whose key, after stripping leading `·` characters, equals `gc.alloc.rate.norm` (B/op). If it is absent, the allocation verdict is `n/a`.
   - Each side gets one value per round file. Round files are matched by side prefix; the round number is not otherwise used.

   **Verdicts**: exactly the spec §4.3 tables. Time ratio `r = median(head)/median(base)`:
   - FAIL: `r ≥ time-fail` and `min(head) > max(base)`;
   - WARN: `r ≥ time-warn` and `min(head) > max(base)`;
   - IMPROVED: `r ≤ 1/time-warn` and `max(head) < min(base)`;
   - otherwise OK.

   Allocation, with `t = max(fail-bytes, fail-rel × median(base))`:
   - FAIL: `min(head) − max(base) ≥ t`;
   - IMPROVED: `min(base) − max(head) ≥ t`;
   - WARN: `median(head) − median(base) ≥ max(warn-bytes, warn-rel × median(base))`;
   - otherwise OK.

   A key on one side only is `NEW` or `REMOVED`. The key's verdict is the worst of the two, ranked FAIL > WARN > NEW = REMOVED > IMPROVED > OK. `gated = not re.search(ungated, key)`.

   **JSON**:

   ```
   {status, sources_changed, env, results: [{key, gated, verdict,
     time: {base, head, ratio, verdict}, alloc: {base, head, delta, verdict}}]}
   ```

   **Markdown**: a `### Benchmarks` heading, notices (status other than `compared`; "benchmark sources changed in this PR, compared by name"), then the table:

   ```
   | Benchmark | time base | time head | Δ time | alloc base | alloc head | Δ alloc | verdict |
   ```

   Use medians, ns with no decimals, B/op with no decimals. Mark report-only rows with ` (report-only)`. End with a one-line `env.txt` summary (JDK, CPU, rounds).

   **Exit codes**: 0, or 2 on malformed input.
4. `scripts/metrics/gate.py`.

   **CLI**:

   ```
   gate.py --bench bench.json --bench-md bench.md --labels "a,b" --enforce true|false --event NAME
           --bench-wanted true|false --results "scope=…,build=…,bench=…" --base SHA --head SHA
           --out-md report.md --out-verdict verdict.txt
   ```

   **Logic**:
   - `infra_fail` is true when `scope != success`, or when bench is wanted and `build` or `bench` is not `success`.
   - `perf_fail` is true when any gated result has verdict FAIL.
   - The label `perf-regression-accepted` overrides `perf_fail` and adds a note.
   - `blocking = infra_fail or (event == "pull_request" and enforce and perf_fail)`, with `perf_fail` taken after the override. Infrastructure failures (head build, head benchmark crash or hang) block even in shadow mode. Threshold failures block only when enforced, and never on `workflow_dispatch` (the drift report).
   - **Headline**, one of:
     - `## Library metrics: FAIL`;
     - `## Library metrics: PASS (shadow mode: would FAIL)`;
     - `## Library metrics: WARN` (any WARN, NEW or REMOVED, or a report-only FAIL);
     - `## Library metrics: PASS`;
     - `## Library metrics: PASS (nothing to measure)` when nothing was wanted.
   - **`report.md`** = headline, then a line `base <short> vs head <short>`, then `bench.md`, then a footer giving the thresholds and the override instructions: add the label, then "Re-run failed jobs".
   - **`verdict.txt`** = `pass` or `fail`.
   - Print `::error::` or `::warning::` annotations. Exit 0, or 2 on malformed input.
5. `scripts/metrics/comment.sh`. It upserts one comment by marker, using no third-party action.

   ```bash
   #!/usr/bin/env bash
   # Creates or updates the single metrics comment on a pull request.
   # Usage: comment.sh <pr-number> <markdown-file>
   set -euo pipefail
   PR="$1"
   FILE="$2"
   MARKER='<!-- anchor-metrics -->'
   BODY="$MARKER
   $(head -c 60000 "$FILE")"
   IDS=$(gh api --paginate "repos/$GITHUB_REPOSITORY/issues/$PR/comments" \
     --jq ".[] | select(.user.login == \"github-actions[bot]\" and (.body | startswith(\"$MARKER\"))) | .id")
   ID="${IDS%%$'\n'*}"
   if [ -n "$ID" ]; then
     gh api -X PATCH "repos/$GITHUB_REPOSITORY/issues/comments/$ID" -f body="$BODY" > /dev/null
   else
     gh pr comment "$PR" --repo "$GITHUB_REPOSITORY" --body "$BODY" > /dev/null
   fi
   ```

6. Tests: `test_bench.py` and `test_gate.py`, with stdlib `unittest`. Build JMH-shaped dicts in a helper and write them to a `tempfile.TemporaryDirectory()`; do not commit fixtures. Each case below is a test.

   **`test_bench.py`**:
   1. Identical sides give all OK.
   2. Allocation 96 → 120 B in every round gives an allocation FAIL.
   3. ±1 B allocation jitter gives OK.
   4. An allocation median +10 B with overlapping rounds gives WARN.
   5. Time 1.6× with complete separation gives FAIL.
   6. Time 1.6× with one head round below one base round is not FAIL.
   7. Time 1.2× with separation gives WARN.
   8. Time 0.8× with separation gives IMPROVED.
   9. A head-only key gives NEW; a base-only key gives REMOVED.
   10. A `·gc.alloc.rate.norm` key is parsed.
   11. The params key is `SignalBenchmark.post[mode=live]`.
   12. An ungated key has `gated == false`.
   13. A missing dir gives `skipped`; no base files gives `no-baseline`; `no-benchmarks.txt` gives `no-benchmarks`.

   **`test_gate.py`**:
   1. Shadow mode with a gated FAIL gives `pass` and a "would FAIL" headline.
   2. Enforced with a gated FAIL gives `fail`.
   3. Enforced with a gated FAIL and the label gives `pass` plus a note.
   4. An ungated FAIL gives `pass` with a WARN headline.
   5. Bench wanted with `bench=failure` gives `fail`, even in shadow mode.
   6. `workflow_dispatch`, enforced, with a FAIL gives `pass`.
   7. Nothing wanted gives `pass` with "nothing to measure".

7. `.github/workflows/metrics.yml`:

   ```yaml
   name: 'metrics'

   on:
     pull_request:
     workflow_dispatch:
       inputs:
         base:
           description: 'Base ref (default: the latest release tag)'
           required: false
           default: ''
         head:
           description: 'Head ref'
           required: false
           default: 'master'

   concurrency:
     group: metrics-${{ github.event.pull_request.number || github.run_id }}
     cancel-in-progress: true

   env:
     METRICS_ENFORCE: 'false'
     BENCH_ROUNDS: '5'
     BENCH_UNGATED: 'ContainerViewModelBenchmark'

   jobs:
     scope:
       name: 'metrics: scope'
       runs-on: ubuntu-latest
       permissions:
         contents: read
       outputs:
         base_sha: ${{ steps.refs.outputs.base_sha }}
         head_sha: ${{ steps.refs.outputs.head_sha }}
         bench: ${{ steps.scope.outputs.bench }}
         bench_sources_changed: ${{ steps.scope.outputs.bench_sources_changed }}
       steps:
         - name: checkout project
           uses: actions/checkout@v4
           with:
             ref: ${{ github.event_name == 'workflow_dispatch' && inputs.head || '' }}
             fetch-depth: 0

         - name: Resolve base and head
           id: refs
           env:
             INPUT_BASE: ${{ inputs.base }}
           run: |
             HEAD_SHA=$(git rev-parse HEAD)
             if [ "$GITHUB_EVENT_NAME" = "pull_request" ]; then
               BASE_SHA=$(git rev-parse HEAD^1)
             elif [ -n "$INPUT_BASE" ]; then
               BASE_SHA=$(git rev-parse "${INPUT_BASE}^{commit}")
             else
               BASE_SHA=$(git rev-parse "$(git describe --tags --abbrev=0 HEAD)^{commit}")
             fi
             echo "base_sha=$BASE_SHA" >> "$GITHUB_OUTPUT"
             echo "head_sha=$HEAD_SHA" >> "$GITHUB_OUTPUT"

         - name: Decide what to measure
           id: scope
           env:
             BASE_SHA: ${{ steps.refs.outputs.base_sha }}
           run: bash scripts/metrics/scope.sh "$GITHUB_EVENT_NAME" "$BASE_SHA" HEAD >> "$GITHUB_OUTPUT"

     build:
       name: 'metrics: build ${{ matrix.side }}'
       needs: scope
       if: needs.scope.outputs.bench == 'true'
       runs-on: ubuntu-latest
       timeout-minutes: 25
       continue-on-error: ${{ matrix.side == 'base' }}
       permissions:
         contents: read
       strategy:
         fail-fast: false
         matrix:
           side: [base, head]
       steps:
         - name: checkout ${{ matrix.side }}
           uses: actions/checkout@v4
           with:
             ref: ${{ matrix.side == 'base' && needs.scope.outputs.base_sha || needs.scope.outputs.head_sha }}

         - name: set up JDK
           uses: actions/setup-java@v4
           with:
             distribution: 'zulu'
             java-version: '21'

         - name: Setup Android SDK
           uses: android-actions/setup-android@v4

         - name: Setup Gradle
           uses: gradle/actions/setup-gradle@v4

         - name: Build the benchmark jar
           run: |
             mkdir -p "$RUNNER_TEMP/metrics"
             if [ -d anchor/src/desktopBenchmark ]; then
               ./gradlew :anchor:desktopBenchmarkBenchmarkJar --no-daemon
               JARS=(anchor/build/benchmarks/desktopBenchmark/jars/*.jar)
               if [ "${#JARS[@]}" -ne 1 ]; then echo "::error::expected one benchmark jar, found ${#JARS[@]}"; exit 1; fi
               cp "${JARS[0]}" "$RUNNER_TEMP/metrics/jmh.jar"
             else
               echo "no benchmarks in this tree" > "$RUNNER_TEMP/metrics/no-benchmarks.txt"
             fi

         - name: upload
           uses: actions/upload-artifact@v4
           with:
             name: metrics-${{ matrix.side }}
             path: ${{ runner.temp }}/metrics
             retention-days: 7

     bench:
       name: 'metrics: benchmark'
       needs: [scope, build]
       if: needs.scope.outputs.bench == 'true' && needs.build.result == 'success'
       runs-on: ubuntu-latest
       timeout-minutes: 30
       permissions:
         contents: read
       steps:
         - name: checkout metrics scripts
           uses: actions/checkout@v4
           with:
             ref: ${{ needs.scope.outputs.head_sha }}
             sparse-checkout: scripts/metrics

         - name: set up JDK
           uses: actions/setup-java@v4
           with:
             distribution: 'zulu'
             java-version: '21'

         - name: download jars
           uses: actions/download-artifact@v4
           with:
             pattern: metrics-*
             path: ${{ runner.temp }}/in

         - name: Run base and head in alternating rounds
           run: |
             BASE_JAR="$RUNNER_TEMP/in/metrics-base/jmh.jar"
             HEAD_JAR="$RUNNER_TEMP/in/metrics-head/jmh.jar"
             [ -f "$BASE_JAR" ] || BASE_JAR=-
             mkdir -p "$RUNNER_TEMP/bench"
             if [ ! -f "$HEAD_JAR" ]; then
               echo "head has no benchmarks" > "$RUNNER_TEMP/bench/no-benchmarks.txt"
               exit 0
             fi
             bash scripts/metrics/run_ab.sh "$BASE_JAR" "$HEAD_JAR" "$RUNNER_TEMP/bench" "$BENCH_ROUNDS"

         - name: upload results
           uses: actions/upload-artifact@v4
           with:
             name: metrics-bench
             path: ${{ runner.temp }}/bench
             retention-days: 7

     gate:
       name: 'metrics gate'
       needs: [scope, build, bench]
       if: always()
       runs-on: ubuntu-latest
       timeout-minutes: 10
       permissions:
         contents: read
         pull-requests: write
       steps:
         - name: checkout project
           uses: actions/checkout@v4
           with:
             ref: ${{ needs.scope.outputs.head_sha || github.sha }}
             fetch-depth: 2

         - name: download results
           uses: actions/download-artifact@v4
           continue-on-error: true
           with:
             pattern: metrics-*
             path: ${{ runner.temp }}/in

         - name: Self-test the comparator
           run: python3 -m unittest discover -s scripts/metrics -p 'test_*.py'

         - name: Compare
           env:
             GH_TOKEN: ${{ github.token }}
             PR: ${{ github.event.pull_request.number }}
             RESULTS: scope=${{ needs.scope.result }},build=${{ needs.build.result }},bench=${{ needs.bench.result }}
             BENCH_WANTED: ${{ needs.scope.outputs.bench }}
             SOURCES_CHANGED: ${{ needs.scope.outputs.bench_sources_changed }}
             BASE_SHA: ${{ needs.scope.outputs.base_sha }}
             HEAD_SHA: ${{ needs.scope.outputs.head_sha }}
           run: |
             LABELS=""
             if [ -n "$PR" ]; then
               LABELS=$(gh pr view "$PR" --json labels --jq '[.labels[].name] | join(",")')
             fi
             python3 scripts/metrics/bench.py --in "$RUNNER_TEMP/in/metrics-bench" --ungated "$BENCH_UNGATED" \
               --sources-changed "${SOURCES_CHANGED:-false}" --json bench.json --md bench.md
             python3 scripts/metrics/gate.py --bench bench.json --bench-md bench.md --labels "$LABELS" \
               --enforce "$METRICS_ENFORCE" --event "$GITHUB_EVENT_NAME" --bench-wanted "${BENCH_WANTED:-false}" \
               --results "$RESULTS" --base "$BASE_SHA" --head "$HEAD_SHA" \
               --out-md report.md --out-verdict verdict.txt
             cat report.md >> "$GITHUB_STEP_SUMMARY"

         - name: upload report
           uses: actions/upload-artifact@v4
           with:
             name: metrics-report
             path: |
               report.md
               bench.json
             retention-days: 30
             overwrite: true

         - name: Comment on the pull request
           if: github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name == github.repository && github.actor != 'dependabot[bot]'
           continue-on-error: true
           env:
             GH_TOKEN: ${{ github.token }}
             PR: ${{ github.event.pull_request.number }}
           run: bash scripts/metrics/comment.sh "$PR" report.md

         - name: Gate
           run: |
             VERDICT=$(cat verdict.txt)
             echo "metrics gate: $VERDICT"
             [ "$VERDICT" = "pass" ]
   ```

   Keep the invariants spec §4.5 lists:
   - the gate has `if: always()` and fails explicitly on upstream failure;
   - there is no `labeled` trigger;
   - path filtering happens only in `scope`;
   - labels are read live.
8. Add a "### Performance and size gate" subsection to `CLAUDE.md`, after "Code Quality". It has five lines:
   - what `metrics` does (base vs head, 5 interleaved rounds, allocation plus time);
   - that it runs in shadow mode until plan 033 G;
   - the local A/B commands, using a scratch worktree for the base:

     ```
     ./gradlew :anchor:desktopBenchmarkBenchmarkJar
     bash scripts/metrics/run_ab.sh <base-jar> <head-jar> build/ab 3
     python3 scripts/metrics/bench.py --in build/ab --ungated x --sources-changed false --json build/ab/b.json --md /dev/stdout
     ```

   - the override labels;
   - the drift report: Actions → metrics → Run workflow, defaulting to master vs the latest release tag, to run before `cut release`.

**Verify**

1. The script tests pass with the unittest command, and actionlint is clean (PR A's command, or `docker run …` locally).
2. **Null control**: on this PR's own run (`bench=true`, because `scripts/metrics/` and the workflow changed), every benchmark row is OK or IMPROVED, with none WARN or FAIL. In the PR description, record the largest time ratio, and the largest allocation spread (max − min across rounds) per gated key. Re-run the whole workflow once and record the same numbers.
3. **Positive control**:
   1. Push a throwaway branch `ci/033e-positive-control` off this branch that changes only `AnchorRuntime.reduce` to:

      ```kotlin
        override fun reduce(
          reducer: S.() -> S,
        ) {
          val padding = ByteArray(256)
          padding.fill(1)
          _viewState.update(reducer)
          val _ = padding.sum()
        }
      ```

   2. Open it as a **draft PR into `ci/033e-benchmark-comparison`**.
   3. Its metrics comment must show `ReduceBenchmark.reduce` with an allocation FAIL (about +270 B/op) and a time WARN or FAIL, and the headline `PASS (shadow mode: would FAIL)`.
   4. Close the draft PR and delete the branch. Paste the comment into this PR's description.
4. A docs-only change, for example editing `plans/`, gives `bench=false`. Show this by running `bash scripts/metrics/scope.sh pull_request origin/master HEAD` on a scratch commit; it prints `bench=false`. The gate passes with "nothing to measure".
5. Measure the wall-clock of the metrics workflow and record it in the PR. The target is at most 12 min.

**Acceptance**: the workflow runs on every PR, compares interleaved base and head rounds, posts the summary and one comment, passes in shadow mode, and fails only on infrastructure failure. The null control is clean, and the positive control would FAIL.

**STOP if**:
- The null control shows any WARN or FAIL. Report the per-round numbers; do not tune thresholds in this PR.
- The positive control does not show the allocation FAIL. (A time WARN instead of a FAIL is fine: the time FAIL threshold (×1.5) is deliberately coarse, so a 256-byte array can stay under it.)
- The wall-clock exceeds 15 min.
- `checkout` cannot fetch the merge-commit SHA in the build legs.

---

## PR F: Artifact sizes and contract changes in the metrics report

**Branch**: `ci/033f-size-report` · **Commit**: `👷 Report artifact sizes and contract changes on every PR`

**Delivered note**: size lists are uploaded as separate `sizes-base` and `sizes-head` artifacts, so the gate does not download benchmark jars. Contract patterns are `*/api/**` and `**/*.lockfile`. The workflow wall-clock is about 9.6 min.

**Prevents**: accidental artifact bloat (spec §4.4), and contract diffs (ABI dumps, dependency lock) getting lost among the changed files.

**Files**: `scripts/metrics/scope.sh`, `scripts/metrics/size.py` (create), `scripts/metrics/test_size.py` (create), `scripts/metrics/contract.sh` (create), `scripts/metrics/gate.py`, `scripts/metrics/test_gate.py`, `.github/workflows/metrics.yml`, `CLAUDE.md`.

**Steps**

1. `scope.sh`: add a `size` output.
   - On non-PR events, `size=true`.
   - On PRs, `size=true` when any changed path does **not** match `^(docs/|plans/|iosApp/|androidApp/|features/|[^/]+\.md$|mkdocs\.yml$|LICENSE$|\.github/|scripts/)`. Use `grep -vqE … <<< "$CHANGED"`.
   - Also `size=true` when `scripts/metrics/` or `.github/workflows/metrics.yml` changed.
   - Expose it from the `scope` job's `outputs`.
2. `metrics.yml` build legs:
   - change the job `if:` to `needs.scope.outputs.bench == 'true' || needs.scope.outputs.size == 'true'`;
   - guard the jar step with `if: needs.scope.outputs.bench == 'true'`;
   - add, after it:

   ```yaml
         - name: Publish to a scratch repository and list artifact sizes
           if: needs.scope.outputs.size == 'true'
           run: |
             mkdir -p "$RUNNER_TEMP/metrics"
             ./gradlew :anchor:publishToMavenLocal :anchor-compose:publishToMavenLocal :anchor-test:publishToMavenLocal \
               -Dmaven.repo.local="$RUNNER_TEMP/m2" --no-daemon
             (cd "$RUNNER_TEMP/m2/dev/kioba/anchor" && find . -type f \( -name '*.jar' -o -name '*.aar' -o -name '*.klib' \) \
               ! -name '*-sources.jar' ! -name '*-javadoc.jar' -printf '%P\t%s\n' | sort) > "$RUNNER_TEMP/metrics/sizes.tsv"
   ```

   If `publishToMavenLocal` reports a configuration-cache problem, add `--no-configuration-cache` to that command only.
3. `size.py compare --base base.tsv --head head.tsv --json size.json --md size.md`.
   - Each line is `<artifactId>/<version>/<file>\t<bytes>`. The key is `<artifactId>/<file with "-<version>" removed>`.
   - Verdicts per spec §4.4: FAIL at `Δ ≥ max(16384, 0.25 × base)`; WARN at `Δ ≥ max(2048, 0.05 × base)`; NEW / REMOVED; otherwise OK.
   - Status:
     - `skipped` when neither file exists;
     - `no-baseline` when the base file is missing;
     - `compared` otherwise.
   - Markdown is a `### Artifact sizes` table (artifact, base KiB, head KiB, Δ, verdict) followed by per-module totals.
   - `test_size.py` covers: identical gives OK; +20 KiB on 100 KiB gives WARN; +30 KiB on 100 KiB gives FAIL; +17 KiB on 40 KiB gives FAIL; version stripping; NEW / REMOVED; missing base gives `no-baseline`.
4. `contract.sh <base> <head>` prints a `### Contract changes` markdown section:
   - one line per changed `*/api/*` or `*/dependency-surface.lockfile` path, with its `git diff --numstat`;
   - then the diff in a `<details><summary>diff</summary>` block of a `diff` code fence, truncated to 300 lines;
   - or "none".

   In the gate job, run it after the checkout. `fetch-depth: 2` gives `HEAD^1`, which is enough on PRs. For `workflow_dispatch`, change the gate checkout to `fetch-depth: 0` and pass `$BASE_SHA`.
5. `gate.py`:
   - add `--size size.json --size-md size.md --contract-md contract.md --size-wanted`;
   - `size_fail` is any size FAIL, overridden by the label `size-increase-accepted`;
   - when size is wanted, `infra_fail` also covers the head build leg;
   - `report.md` = headline + benchmarks + sizes + contract + footer;
   - extend `test_gate.py` accordingly.
   - In the gate job, the Compare step computes the size verdicts by calling `size.py compare --base "$RUNNER_TEMP/in/metrics-base/sizes.tsv" --head "$RUNNER_TEMP/in/metrics-head/sizes.tsv" …` before `gate.py`.
6. In `CLAUDE.md`, add one line about the size thresholds and the `size-increase-accepted` label.

**Verify**

1. The script tests pass, and actionlint is clean.
2. On the PR's own run, the size table lists, for each of the three modules: the desktop jar, the Android aar, two iOS klibs and the metadata jar(s). Every row is OK (no source changed).
3. **Positive control**:
   1. On a draft PR into this branch, add a 64 KiB incompressible file: `head -c 65536 /dev/urandom > anchor/src/desktopMain/resources/padding.bin`.
   2. `anchor-desktop.jar` must show FAIL, with the headline `PASS (shadow mode: would FAIL)`.
   3. Close the draft and delete its branch.
4. For a PR that changes a dump, the contract section lists it. Prove this on the positive-control PR by also running `./gradlew :anchor:updateKotlinAbi` after adding a public function there.

**Acceptance**: sizes and contract diffs appear in the summary and the comment; thresholds behave as specified; the gate stays in shadow mode for thresholds.

**STOP if**:
- `publishToMavenLocal` on ubuntu cannot build the iOS klibs.
- The leg time grows by more than 3 min.

---

## PR G: Enforce the metrics gate

**Branch**: `ci/033g-enforce-metrics-gate` · **Commit**: `👷 Enforce the metrics gate`

**Known issue (from delivering E)**: `SignalBenchmark.post[mode=held]` allocation is bimodal per JMH fork on x86 GitHub runners (105.22 or 145.22 B/op, exactly +40 B; not seen on Apple M2). The 40 B/op spread breaks the 4 B/op calibration limit. Estimated head-median WARN in about 14% of runs, gated FAIL in about 0.04%. PR G must fix the benchmark or demote that key to report-only before enforcing.

**Depends on**: E and F merged, and the calibration window of spec §4.5: at least 10 `metrics` runs with `bench=true` on real PRs since E, or 3 weeks, whichever is longer.

**Steps**

1. Collect calibration data. Write a throwaway script in a scratch directory; do not commit it.

   ```bash
   gh run list --workflow metrics.yml --event pull_request --limit 100 --json databaseId,headBranch,createdAt > /tmp/runs.json
   for id in $(jq -r '.[].databaseId' /tmp/runs.json); do gh run download "$id" -n metrics-report -D "/tmp/cal/$id" 2>/dev/null || true; done
   ```

   For each `bench.json` with `status == compared`, tabulate every gated key's time ratio, its time and allocation verdicts, and its allocation spread (max − min across rounds, base and head). Exclude the deliberate control PRs.
2. Decide.
   - **Pass**: no `would FAIL` outside the controls; at most 2 runs with any WARN on PRs that do not intend a perf change; allocation spread at most 4 B/op for every gated key. Go to step 3.
   - **Fail**: do not enforce. Instead, apply the single smallest knob that addresses the evidence:
     - a key with allocation spread above 4 B/op: add it to `BENCH_UNGATED`;
     - repeated time WARN on one key: raise `--time-warn` for all keys to 1.20;
     - general time noise: `BENCH_ROUNDS: '7'`.

     Re-run the E and F positive controls. Title the PR `👷 Tune the metrics gate from calibration data` and STOP after opening it.
3. If calibration passed:
   - set `METRICS_ENFORCE: 'true'` in `metrics.yml`;
   - if the `ContainerViewModelBenchmark` allocation spread stayed at or below 4 B/op, you may leave it ungated (default); promoting it needs a separate maintainer GO;
   - update `CLAUDE.md`: the gate is enforced, and override with a label plus "Re-run failed jobs";
   - put the calibration table (step 1) in the PR description.
4. Create the labels, if they are missing:

   ```bash
   gh label create perf-regression-accepted --color d93f0b --description "Accept a benchmark regression flagged by the metrics gate" || true
   gh label create size-increase-accepted --color d93f0b --description "Accept an artifact size increase flagged by the metrics gate" || true
   ```

**Verify**: re-run the E positive control on a draft PR into this branch. The gate job now **fails**. Add the `perf-regression-accepted` label, then use "Re-run failed jobs". Only `metrics gate` re-runs, and it passes with an override note. Close the draft.

**Acceptance**: enforced; the override works through a live label read and a gate-only re-run; the calibration evidence is in the PR.

**Maintainer step (after merge)**: make the gate required:

```bash
gh api -X POST repos/kioba/anchor/branches/master/protection/required_status_checks/contexts --input - <<'EOF'
["metrics gate"]
EOF
```

---

## PR H: Line-comment guard

**Branch**: `chore/033h-line-comments` · **Commit**: `🔥 Remove line comments from Kotlin sources and fail the build on new ones`

**Delivered note**: the recount found about 85 `//` lines in 15 files, not 45.

**Prevents**: `//` comments creeping back after the maintainer's "KDoc only" rule (spec §3 row 8). Today every reviewer enforces it by hand.

**Files**: `scripts/check-line-comments.sh` (create), `.github/workflows/pr_check.yml`, every `*.kt` the script flags, `CLAUDE.md`.

**Steps**

1. Create `scripts/check-line-comments.sh`:

   ```bash
   #!/usr/bin/env bash
   # Fails when a tracked Kotlin source contains a // line comment. Code is documented with KDoc only.
   # A // that follows ':' (a URL) is not a comment; lines starting with '*' are KDoc.
   set -euo pipefail
   cd "$(git rev-parse --show-toplevel)"
   MATCHES=$(git grep -n -I -E '(^|[[:space:]])//' -- '*.kt' | grep -v -E '^[^:]+:[0-9]+:[[:space:]]*\*' || true)
   if [ -n "$MATCHES" ]; then
     printf '%s\n' "$MATCHES"
     echo "::error::Line comments (//) found. Move what matters into KDoc on the declaration, or delete them."
     exit 1
   fi
   echo "No line comments in Kotlin sources."
   ```

2. Run it. For each hit:
   - if the comment carries information a reader needs, move it into the KDoc of the enclosing declaration, or into the test's step or assertion description;
   - otherwise delete it.

   Examples at `f461789`:
   - `Recover.kt` section dividers: delete.
   - `AnchorScope.kt:58-59` safe-cast note: fold it into that function's KDoc, unless plan 029 B6 deleted the function.
   - `ComposeTestHarness.kt` file header: turn it into KDoc on `TestLifecycleOwner`, or delete it.
   - `SequenceTest.kt` / `CounterSequenceTest.kt` trailing `// 0 → 1`: delete them.
3. In `pr_check.yml`, in job `pr_check`, add a step directly after `checkout project`:

   ```yaml
         - name: Reject line comments in Kotlin sources
           run: bash scripts/check-line-comments.sh
   ```

4. In `CLAUDE.md` → "Important Notes", add: "Kotlin code is documented with KDoc only; `//` comments fail CI (`scripts/check-line-comments.sh`)."

**Verify**

- The script exits 0.
- `./gradlew build` exits 0; no test semantics changed, only comments.
- `git diff -U0 -- '*.kt' | grep -E '^\+' | grep -v '^+++'` shows only KDoc additions.
- On the PR, `build and test` is green.

**STOP if** a hit is inside a string literal (a false positive). Report it; do not weaken the regex without a GO.

---

## PR I: CHANGELOG enforcement

**Branch**: `ci/033i-changelog-check` · **Commit**: `👷 Require a CHANGELOG entry for consumer-visible changes`

**Depends on**: `CHANGELOG.md` on master (plan 027 B4). **STOP if `CHANGELOG.md` does not exist on `origin/master`.**

**Prevents**: releases whose CHANGELOG misses consumer-visible changes. 0.1.9 had to be reconstructed (spec §1.2).

**Files**: `scripts/check-changelog.sh` (create), `.github/workflows/changelog.yml` (create), `CLAUDE.md`.

**Steps**

1. Create `scripts/check-changelog.sh`:

   ```bash
   #!/usr/bin/env bash
   # Fails a pull request that changes what consumers of the published artifacts get, unless it also
   # updates CHANGELOG.md or carries the no-changelog label.
   # Usage: check-changelog.sh <base-sha> <head-sha> <comma-separated labels>
   set -euo pipefail
   BASE="$1"
   HEAD="$2"
   LABELS=",$3,"
   CHANGED=$(git diff --name-only "$BASE" "$HEAD")
   SURFACE=$(grep -E '^(anchor|anchor-compose|anchor-test)/(src/[A-Za-z0-9]*Main/|api/|build\.gradle\.kts$|dependency-surface\.lockfile$)' <<< "$CHANGED" || true)
   if [ -z "$SURFACE" ]; then echo "No consumer-visible change."; exit 0; fi
   if grep -qx 'CHANGELOG.md' <<< "$CHANGED"; then echo "CHANGELOG.md is updated."; exit 0; fi
   if [[ "$LABELS" == *",no-changelog,"* ]]; then echo "Label no-changelog is set."; exit 0; fi
   printf '%s\n' "$SURFACE"
   echo "::error file=CHANGELOG.md::These files change what consumers get. Add an entry under the unreleased version in CHANGELOG.md, or label the PR no-changelog."
   exit 1
   ```

2. Create `.github/workflows/changelog.yml`:

   ```yaml
   name: 'changelog'

   on:
     pull_request:
       types: [opened, synchronize, reopened, labeled, unlabeled]

   jobs:
     changelog:
       name: 'changelog'
       runs-on: ubuntu-latest
       permissions:
         contents: read
       steps:
         - name: checkout project
           uses: actions/checkout@v4
           with:
             fetch-depth: 2

         - name: Require a CHANGELOG entry for consumer-visible changes
           env:
             LABELS: ${{ join(github.event.pull_request.labels.*.name, ',') }}
           run: bash scripts/check-changelog.sh HEAD^1 HEAD "$LABELS"
   ```

   This job always runs fully, with no job-level `if:`, so on label events its result reflects the current labels (spec §4.5).
3. Create the label with `gh label create no-changelog --color ededed --description "This PR changes nothing consumers of the published artifacts see" || true`.
4. Add to `CLAUDE.md` → "Git Conventions": PRs that touch published `src/*Main`, `api/` dumps, published `build.gradle.kts` or `dependency-surface.lockfile` need a `CHANGELOG.md` entry, or the `no-changelog` label for pure refactors.

**Verify**

- Locally, on a scratch commit that touches `anchor/src/commonMain/...` only, `bash scripts/check-changelog.sh HEAD^1 HEAD ""` exits 1. With `"no-changelog"` it exits 0. On a docs-only commit it exits 0.
- actionlint is clean.
- On the PR (which touches no surface), `changelog` is green.

**Maintainer step (after merge)**: `gh api -X POST repos/kioba/anchor/branches/master/protection/required_status_checks/contexts --input - <<< '["changelog"]'`

---

## PR J: Formatter (Spotless + ktlint), optional and last

**Branch**: `style/033j-spotless` · **Commits**: `🔧 Check Kotlin formatting with Spotless and ktlint`, then `🎨 Format Kotlin sources with ktlint` · **PR title**: `🎨 Format Kotlin sources with ktlint through Spotless`

**Precondition**: `gh pr list --state open` returns no other PR. Spec Q5 is GO by default.

**Prevents**: the gap between the declared `.editorconfig` style and the code (282 violations in 56 library files at `f461789`), and the reformat noise and review comments it causes.

**Files**: `gradle/libs.versions.toml`, root `build.gradle.kts`, `.editorconfig`, `.github/workflows/pr_check.yml`, `CLAUDE.md`, plus the reformatted sources.

**Steps**

1. In the catalog, add the version `spotless = "<latest 8.x>"` and the plugin `spotless = { id = "com.diffplug.spotless", version.ref = "spotless" }`. Add `ktlint = "<latest ktlint 1.x that Spotless supports>"` as a version only.
2. Root `build.gradle.kts`: apply `alias(libs.plugins.spotless)` and add:

   ```kotlin
   spotless {
     kotlin {
       target("**/src/**/*.kt")
       targetExclude("**/build/**")
       ktlint(libs.versions.ktlint.get())
     }
     kotlinGradle {
       target("*.gradle.kts", "**/*.gradle.kts")
       targetExclude("**/build/**")
       ktlint(libs.versions.ktlint.get())
     }
   }
   ```

3. In `.editorconfig`, under `[*.{kt,kts}]`, add `ktlint_standard_filename = disabled`. This is **mandatory**: plan 029 pins file names that are JVM and Swift facade names, and a rename is a binary break.
4. Run `./gradlew spotlessCheck` and record the violation count. Commit steps 1–3 as the first commit.
5. Run `./gradlew spotlessApply` and commit the result as the second commit.
6. In `pr_check.yml`, job `pr_check`, add a step `./gradlew spotlessCheck --no-daemon` after "Reject line comments" (PR H) or after `checkout`, before `run tests`. Add `./gradlew spotlessApply` to `CLAUDE.md` → "Code Quality".

**Verify**

- `./gradlew spotlessCheck` exits 0.
- `./gradlew checkKotlinAbi` exits 0, so the reformat changed no ABI.
- `git diff --name-status origin/master...HEAD | grep -v '^M'` prints nothing (no renames or deletions).
- `./gradlew build` exits 0, and `bash scripts/check-line-comments.sh` exits 0.

**STOP if**:
- ktlint fails to parse a Kotlin 2.5 source file.
- `spotlessApply` renames a file.
- The maintainer, reviewing the reformat, objects to a rule. Then disable that rule in `.editorconfig` (`ktlint_standard_<rule> = disabled`), re-run `spotlessApply`, and update the PR. Do not argue the style.

**Follow-up PR (after the squash merge)**: `📝 Ignore the formatting commit in git blame`. Create `.git-blame-ignore-revs` containing the squash-merge SHA, with a short header comment.

---

## Maintenance notes

- **Plan 029**: PR B is its B0. After B merges, 029's executor skips B0, uses the committed dumps for A3, and must not regenerate them except deliberately.
- **Plan 007**: `@InternalAnchorApi` must have `@Retention(AnnotationRetention.BINARY)` for the PR B filter to apply. Run `./gradlew updateKotlinAbi` in 007. The annotated helpers leave the dumps, and that diff is expected.
- **Plan 026 / PR #278**: `CancellableBenchmark` exercises its path through `Anchor.cancellable` only. If #278 merges after D, no benchmark change is needed. Its metrics run (once E exists) is the first real use of the gate.
- **Plan 027**: PR I needs `CHANGELOG.md`. Entries go under the unreleased `## [x.y.z] - unreleased` section that `scripts/release-notes.sh` extracts.
- **Plan 021 / releases**: before `cut release`, run the metrics workflow manually (dispatch defaults: base = latest tag, head = master) and read the drift report.
- **A benchmark change** that changes its workload shows "benchmark sources changed" and can legitimately FAIL. Use the `perf-regression-accepted` label and explain in the PR.
- **Adding a hot path** means adding a benchmark in `anchor/src/desktopBenchmark` in the same PR. It reports as `NEW` until it reaches master.
- **PR #278 after B**: after B merges, PR #278 must run `./gradlew updateKotlinAbi` (its `@PublishedApi` `jobs` map type changes to `CancellableSlot`).
- **Merge order**: A, B, C, H, D. Then rebase E with `git rebase --onto origin/master <old D head>` before merging it, where `<old D head>` is the D commit E last merged (`b51ac32` as of 2026-12-22). Do the same for F with the E head it last merged (`5333f1e`). #312 can merge at any time.
- **Reviewer focus**: in E, check the required-check invariants (spec §4.5). In C, check that lockfiles are named `dependency-surface.lockfile`, not `gradle.lockfile`. In J, check that no file was renamed.
