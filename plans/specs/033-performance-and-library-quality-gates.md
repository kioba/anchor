# Spec 033: Performance regression gate and library quality checks

- **Source**: a maintainer request (2026-12-22). There is no issue: "run automatic performance checks on CI so the solution would not regress with changes. Plus include any library goodies that the typical high maintained libraries offer: size checks, API layer, etc."
- **Planned at**: origin/master `f461789`, 2026-12-22. Toolchain at that commit: Kotlin 2.5.0, Gradle 9.9.4, AGP 9.5.3, kotlinx-coroutines 1.11.0, lifecycle 2.11.0, Compose Multiplatform 1.12.2.
- **Plan**: [`plans/033-performance-and-library-quality-gates.md`](../033-performance-and-library-quality-gates.md). It has ten PRs, A to J.
- **Related plans**:
  - **029**: its B0 step is "commit KGP ABI validation", and the maintainer gave Q3 a GO on 2026-09-29. PR B of this plan is that step.
  - **007**: `@InternalAnchorApi`. PR B already excludes the annotation from the dumps.
  - **027**: creates `CHANGELOG.md`. PR I needs it.
  - **021**: release pipeline. PR A lints its workflows.
  - **011**: wrapper checksum.
  - **025**: exact recomposition-count tests.
  - **026 / PR #278**: the `cancellable` rewrite now in review.
  - Spec 029 §1.3: measured evidence that file renames are silent binary breaks.

---

## 1. Problem

### 1.1 Hot-path rewrites ship unmeasured

The runtime's hot paths are rewritten often, and nothing measures them:

- `AnchorRuntime.reduce` / `post` / `emit` / `cancellable` / `subscribe`, in `anchor/src/commonMain/kotlin/dev/kioba/anchor/internal/AnchorRuntime.kt:138,165,213,250,257`.
- `SignalBus.post`, in `internal/SignalBus.kt:52`.
- `Inbox.deliver`, in `internal/Inbox.kt:65`.
- `ContainerViewModel.execute` / `init`, in `viewmodel/ContainerViewModel.kt:70,94`.

In the last quarter alone, six commits rewrote `internal/`:

| Commit | Change |
|---|---|
| `edc1ee3` #239 | SupervisorJob isolation |
| `687d4e5` | Native containment |
| `a6c64f2` #272 | Buffered event bus |
| `e6cb9e3` #273 | Init-first startup, later replaced by one 64-event channel, a forwarder and per-handler inboxes |
| `228ecbb` #277 | Mutex-guarded hold-until-accepted `SignalBus` |
| `9e2d05f` #283 | Error routing |

PR #278 (plan 026) is open now and replaces the `cancellable` mutex with a per-key chain.

Each rewrite was reviewed for correctness only. None of them stopped CI from merging a 2× slowdown, or an extra allocation on every `reduce`, `post` or `emit`, and such a regression would reach every consumer's UI thread. None of the CI jobs measures anything: `pr_check.yml` runs `./gradlew build` and `:dokkaGenerate`.

### 1.2 Library-hygiene gaps, each with evidence

- **No ABI baseline.** There are no `.api` files and no ABI check. Plan 029 measured that renaming a Kotlin file changes the JVM facade class (`LocalScopeKt` → `LocalAnchorKt`) and the Swift facade, and nothing catches it. #271 was an intentional binary break, and only a human noticed it.
- **The dependency surface changes silently.**
  - #311 (merged 2026-12-22, auto-approved and auto-merged by `dependabot-auto-merge.yml`) moved Kotlin from 2.4.21 to 2.5.0. That raised the `kotlin-stdlib` every consumer of `anchor`, `anchor-compose` and `anchor-test` receives, and no human decided it or wrote a CHANGELOG line.
  - #267 did the same for lifecycle 2.11.0 and CMP 1.12.1.
  - Over the last 6 months, about 1 in 4 dependency-bump commits changed a library the published modules expose: Kotlin, lifecycle or CMP runtime.
- **No CHANGELOG discipline.** 0.1.9 accumulated a source-breaking rename, a Maven-coordinate change and a dropped target, and none of them got an entry. Plan 027 had to reconstruct them.
- **GitHub Actions are not tracked.** `.github/dependabot.yml` lists only `gradle`. `android-actions/setup-android@v3` broke every Android-SDK job from about 2026-09-16 until #268, and the `@v4` actions still run on Node 20. (plans/README direction backlog item 3.)
- **Release workflows are only exercised at release time.** `cut-release.yml` and `package-publish.yml`, both rewritten by plan 021, run only when cutting a release, so a YAML or expression mistake surfaces at the worst moment.
- **The declared style is not the actual style.**
  - `.editorconfig` declares `ktlint_code_style = ktlint_official` plus repo-specific rules.
  - `ktlint 2.0.0` reports 282 violations in 56 files of the three library modules alone. Most are `function-signature` 87, `multiline-expression-wrapping` 54 and `class-signature` 42.
  - Nothing enforces the style, so IDE reformat-on-save adds unrelated hunks to PR diffs.
- **The "KDoc only, no `//` comments" rule is enforced by hand.** The maintainer asks reviewers to strip `//` comments on every PR, and master still has 45 line comments in `.kt` files: 32 full-line and 13 trailing.

## 2. Goals and non-goals

**Goals**

1. A PR that makes a runtime hot path clearly slower, or allocate more per operation, is flagged on the PR. Once calibrated, it fails a required check, with a deliberate per-PR override.
2. The false-positive rate stays low enough that the maintainer never learns to ignore the gate. The target is no false FAIL across the calibration window (§4.5).
3. Each consumer-visible contract change shows up as a reviewed diff: the binary API (JVM + klib), the dependency graph consumers receive, and artifact sizes.
4. Each adopted mechanism names the failure it prevents (§3). It must be cheap in CI time, add no macOS minutes, and keep the required "build and test" job within about +1 minute.
5. Every step lands as a small PR that is independently mergeable and leaves CI green.

**Non-goals**

- Absolute performance numbers, competitive benchmarks, or dashboards.
- On-device Android benchmarks (androidx.benchmark) and Kotlin/Native/iOS benchmarks (§3, rejected).
- Changing runtime behavior. This plan only measures it.
- Changing branch protection from an agent. The maintainer runs the given `gh api` commands.

## 3. Evaluation of each candidate

The verdicts are ADOPT, DEFER (revisit when the trigger occurs) and REJECT. "Failure prevented" must name something concrete.

| # | Candidate | Verdict | Failure it prevents (evidence) | Cost | PR |
|---|---|---|---|---|---|
| 1 | JVM microbenchmarks of the runtime hot paths (kotlinx-benchmark / JMH), base vs head in one workflow, with an allocation + time gate | **ADOPT** | Six unmeasured hot-path rewrites in one quarter (§1.1). Catches a 2× slowdown or any new per-operation allocation in `reduce` / `post` / `emit` / `cancellable` / startup. | About 10 min wall-clock, in parallel with the about 4 min "build and test", only on PRs that touch `anchor` runtime code. One source set; about 600 lines of scripts and tests. | D, E, G |
| 2 | KGP built-in ABI validation: JVM `.api` dump + klib dump, `checkKotlinAbi` in `check` | **ADOPT** (this is plan 029 B0, GO 2026-09-29) | A binary break ships unnoticed: file renames change facade classes (spec 029 §1.3), and default arguments or `@PublishedApi` signatures shift. Intentional breaks such as #271 become visible diffs. | Nine committed dump files (desktop, android and klib per module), about 10 s in `check`, and one `./gradlew updateKotlinAbi` after an intended API change | B |
| 2b | kotlinx binary-compatibility-validator plugin | REJECT | Same as 2. The plugin's README says it is in maintenance mode and new work goes into KGP's built-in validation. | n/a | n/a |
| 3 | Dependency-surface lock: Gradle's built-in dependency locking of the published modules' runtime classpaths, STRICT, with a check in `check` | **ADOPT** | A dependency bump silently changes what consumers receive. #311 auto-merged a `kotlin-stdlib` 2.5.0 floor for all consumers; #267 did the same with lifecycle 2.11.0. | About 5 s in `check`. About once a month a consumer-facing bump fails until someone runs one command and commits the lockfiles, which takes such bumps out of auto-merge on purpose. | C |
| 3b | dropbox `dependency-guard` plugin | REJECT | Same as 3, but the plugin has had no release since 0.5.0 (2024-02-05). It does not document KMP, is untested on Gradle 9, and would be one more third-party build plugin. Gradle's built-in locking does the same job. | n/a | n/a |
| 4 | Published-artifact size report (jar, aar, klib) vs base, failing only on a large jump | **ADOPT** (report; FAIL ≥ max(16 KiB, 25%) per artifact) | Accidental bloat, such as a bundled resource, a generated file, or a dependency shaded into the jar. No incident yet, so this is mostly a report. It also shows appearing or disappearing artifacts, though target removal is already caught by the klib dump's `Targets` header (PR B). | About 1 min extra in build legs that already run | F |
| 4b | R8-shrunk sample-APK size delta | REJECT | Compose and material3 dominate the sample APK. Anchor ships no keep rules and uses no reflection, so there is nothing for R8 to break. The noise would exceed the signal, and a dedicated probe app is a new module to maintain. | n/a | n/a |
| 5 | Kover coverage (report or minimum) | DEFER | It would only have surfaced plan 032's never-executed `given { effect {} }` (0.0.7–0.1.8) if someone read per-line reports. A percentage gate invites filler tests. Revisit if the maintainer wants a coverage badge, or if a 032-style dead path recurs. | n/a | n/a |
| 6 | detekt | REJECT | It overlaps `allWarningsAsErrors`, explicit API mode and the Kotlin 2.5 unused-return-value checker (stable and on by default in 2.5). detekt's K2 support lags Kotlin releases, so it would block dependabot Kotlin bumps. No defect class in the history would have been caught. | n/a | n/a |
| 7 | Formatter: Spotless + ktlint using the existing `.editorconfig` | **ADOPT**, optional, last (Q5) | The declared style is not the actual one: 282 violations in 56 library files, which leads to reformat noise in PR diffs and style comments in review. | One-time reformat of about 56 files, landed with an empty PR queue; about 15 s `spotlessCheck` | J |
| 8 | Line-comment guard (`//` in `*.kt`) | **ADOPT** | The maintainer's "KDoc only" rule is enforced by hand on every PR; master has 45 `//` comments | About 1 s `git grep` step in "build and test" | H |
| 9 | `-Werror`, explicit API mode | ALREADY ON | `dev.kioba.kmp-library` sets `allWarningsAsErrors` and `explicitApi()` | n/a | n/a |
| 10 | Dokka in PR CI | ALREADY ON | `pr_check.yml` runs `./gradlew :dokkaGenerate` | n/a | n/a |
| 11 | `@InternalAnchorApi` opt-in | OWNED BY PLAN 007 | PR B adds the ABI-dump exclusion for it now (a no-op until 007 lands) | n/a | B |
| 12 | Configuration-cache check | ALREADY ON | `gradle.properties` sets `org.gradle.configuration-cache=true`; CC problems fail every CI build | n/a | n/a |
| 13 | Wrapper validation / checksum | ALREADY ON + plan 011 | `gradle/actions/setup-gradle@v4` validates wrappers; 011 pins the checksum | n/a | n/a |
| 14 | Dependabot `github-actions` ecosystem | **ADOPT** | The setup-android v3 break (§1.2) and Node 20 deprecations surfaced only when CI broke | 10 lines; major bumps are not auto-merged | A |
| 15 | actionlint (with shellcheck) on workflow changes | **ADOPT** | A broken expression or shell bug in `cut-release.yml` / `package-publish.yml` surfaces only when cutting a release | About 20 s, only on PRs that touch `.github/` | A |
| 16 | Renovate | REJECT | Dependabot plus auto-merge is already wired and works; switching gains nothing here | n/a | n/a |
| 17 | CHANGELOG enforcement for consumer-visible changes | **ADOPT** (after plan 027) | 0.1.9's breaking rename, coordinate change and dropped target had no entries (§1.2) | About 10 s job; `no-changelog` label to opt out | I |
| 18 | License-header check | REJECT | Apache-2.0 does not need per-file headers; `LICENSE` is at the root | n/a | n/a |
| 19 | Minimum-Kotlin consumer compatibility test | DEFER | Testing against a floor needs a declared floor policy first. PR C already makes every floor raise (the stdlib line in the lock) a reviewed diff. Revisit at 1.0 prep, using `apiVersion` / `coreLibrariesVersion` pins plus a consumer smoke build. | n/a | n/a |
| 20 | PR job summary + one sticky PR comment with the perf / size / contract diff | **ADOPT** (part of E, F) | Reviewers do not open CI logs, and contract diffs get lost among the changed files | No third-party action: `gh api` upsert, about 15 lines | E, F |
| 21 | Compose recomposition-count benchmarks | REJECT | Recomposition counts are deterministic, so exact-count tests are the right tool. They already exist: `anchor-compose/src/desktopTest/.../CollectStateTest.kt` with `CompositionCounter` (plan 025), failing in "build and test". | n/a | n/a |
| 22 | androidx.benchmark (device) / Kotlin/Native benchmarks | REJECT | androidx.benchmark needs a physical device, and emulators are invalid for benchmarking. K/N needs a macOS runner and an extra host target, because kotlinx-benchmark runs native benchmarks as host executables. The regressions this plan targets are algorithmic and allocation regressions in `commonMain`, and the JVM sees them. | n/a | n/a |
| 23 | History-based trend tracking (github-action-benchmark on gh-pages, Bencher, CodSpeed) | REJECT | Comparing against a stored result from another run means another VM. Vendors cite 2.5% to over 30% variance between GitHub-hosted runs. `gh-pages` is force-overwritten by `mkdocs gh-deploy --force` (`publish_docs.yml`), so it would lose the data. CodSpeed's JVM support is early, walltime-only, and needs a fork of JMH. Hosted services need secrets, which fork and Dependabot PRs do not get. | n/a | n/a |

## 4. Design

### 4.1 Benchmarks: where, with what, which

**Tooling.** The benchmarks use kotlinx-benchmark (plugin `org.jetbrains.kotlinx.benchmark`):

- Latest release 0.6.0 (2026-12-19). 0.5.0 was the first release to support Kotlin 2.5.
- It runs JMH 1.37 for JVM targets.
- `<target>BenchmarkJar` builds a self-contained JMH jar that runs with `java -jar`. That is the documented way to use JMH profilers, because the Gradle DSL cannot set profilers (kotlinx-benchmark#50).

JMH alone (`me.champeau.jmh`) cannot add a source set to a Kotlin Multiplatform target, so it is not an option here.

**Location.** The benchmarks are a custom `benchmark` compilation of the existing `desktop` JVM target in `:anchor`. They live in `anchor/src/desktopBenchmark/kotlin/dev/kioba/anchor/benchmark/`, with `associateWith(main)` (the kotlinx-benchmark separate-source-set recipe).

- The association gives the benchmarks access to `internal` / `@PublishedApi internal` members such as `AnchorRuntime`, `subscribe()`, `consumeInitial()` and `signalsMatching()`. They can then drive the runtime **on one thread**, inside `runBlocking`, which removes thread hand-off noise. That is the single biggest variance reduction available.
- A separate `:benchmarks` module could only use the public API. Its only route to the runtime would be through `ContainerViewModel` on `Dispatchers.Default`, so every measurement would include cross-thread scheduling.
- The custom compilation is not published, not part of the ABI dump, and not documented. PR D verifies all three.

The benchmarks must be compiled in CI so they cannot rot. `check` depends on `:anchor:compileBenchmarkKotlinDesktop`, which compiles the benchmark sources without generating or packaging the JMH jar; the jar is built only by the metrics workflow. A PR that renames an internal must update the benchmark in the same PR.

**Harness rules.**

- Mode is `avgt` (ns/op).
- Each `@State` class is `public open class`. JMH subclasses it, and writing `open` explicitly avoids adding the `allopen` plugin.
- Suspend paths run in `runBlocking` over a batch of N operations, declared with `@OperationsPerInvocation(N)`. N is 256, or 512 for `emit`, so per-invocation set-up is amortised to a few percent.
- Every benchmark returns a value derived from its work, which defeats dead-code elimination and also satisfies the Kotlin 2.5 return-value checker. Use `val _ =` for intentionally ignored results, as `InitUnhandledFailureJvmTest.kt` does.
- The code is warning-free under `allWarningsAsErrors` and uses explicit visibility.

**The suite.** There are eleven JMH entries. Nine are gated and two are report-only:

| Benchmark (JMH name, params) | Path measured | Regression it catches | Gated |
|---|---|---|---|
| `ReduceBenchmark.reduce` | `AnchorRuntime.reduce` → `MutableStateFlow.update` | Locking, history or wrapping added to every state update; an extra allocation per reduce | yes |
| `SignalBenchmark.post[mode=live]` | `SignalBus.post` lock, live-or-hold decision, raw `emit`, accept-all collector | Lock contention or extra copies on the signal path | yes |
| `SignalBenchmark.post[mode=typed]` | `typedAcceptors` scan, typed stream, `signalsMatching` filter (`HandleSignal`'s path) | Per-acceptor or per-signal overhead | yes |
| `SignalBenchmark.post[mode=held]` | Hold-until-accepted path at capacity (drop oldest) | Unbounded or quadratic hold-queue work | yes |
| `EventBenchmark.emit[handlers=1]` | `emit` → events channel → forwarder → `Inbox` → handler flow → `.anchor {}` (`safeExecute`) → `reduce` | Added hops; per-event allocations in error routing (`recordHandledEscape`) | yes |
| `EventBenchmark.emit[handlers=4]` | Same, with fan-out to 4 inboxes | Cost growing faster than linearly in the number of handlers | yes |
| `CancellableBenchmark.cancellable[mode=sequential]` | Keyed job registration, launch, join and cleanup | Map, lock or launch overhead per call | yes |
| `CancellableBenchmark.cancellable[mode=replace]` | Cancel-and-replace of a running same-key job (the debounce pattern) | Joining under a global lock, or chain growth: the exact area PR #278 rewrites | yes |
| `StartupBenchmark.startup` | `AnchorRuntime` construction + `init` + `subscribe` + first `Created` delivered + teardown | Startup cost per screen, which is allocation-heavy | yes |
| `ContainerViewModelBenchmark.executeRoundTrip` | Public `execute` → `viewModelScope.launch(Dispatchers.Default)` → `safeExecute` → `reduce`, observed through `viewState` | `execute` dispatch overhead | report-only |
| `ContainerViewModelBenchmark.startupAndClear` | Public `anchorContainerViewModelFactory` → `ViewModelProvider.create` → `init` / subscriptions on `Default` → ready → `ViewModelStore.clear()` | Real ViewModel startup and teardown | report-only |

The two `ContainerViewModel` entries cross threads, so their timing is too noisy to gate at first. PR G can promote their allocation metric to gated if calibration shows its spread across rounds stays at or below 4 B/op.

### 4.2 Measurement: one workflow, base vs head, interleaved

**Base and head.**

- On `pull_request`, `actions/checkout` checks out the test merge commit, so **head** = `HEAD` (what would land) and **base** = `HEAD^1` (the current base-branch tip). Branch protection is `strict`, so the base is always the latest master.
- On `workflow_dispatch`, base and head are inputs. The base defaults to the latest release tag (`git describe --tags --abbrev=0`) and the head to `master`. This is the **release drift report**: it catches creep that stays under the per-PR thresholds, PR after PR. The maintainer runs it before `cut release`, and it is report-only.

**Each side benchmarks its own tree.** No source overlay: base and head each compile their own benchmark sources against their own library.

- When the PR changes files under `anchor/src/desktopBenchmark/`, the report says so ("benchmark sources changed; compared by name").
- A head benchmark with no base counterpart is reported as `NEW`. A base benchmark missing on head is reported as `REMOVED`.

**Jobs.**

```
scope ──► build (matrix: base, head) ──► bench ──► metrics gate
  │                                                 ▲
  └──────────────── (outputs: shas, flags) ─────────┘
```

| Job (check name) | Runner | Does | Time |
|---|---|---|---|
| `metrics: scope` | ubuntu | Resolves base and head SHAs. Decides `bench` (anchor runtime / build / metrics files changed) and, in PR F, `size` (any non-docs change). Detects changed benchmark sources. | About 10 s |
| `metrics: build base`, `metrics: build head` | ubuntu, parallel | Check out one SHA and build `:anchor:desktopBenchmarkBenchmarkJar` (if that tree has `anchor/src/desktopBenchmark`). In PR F, they also `publishToMavenLocal` the three published modules into a scratch repo and list artifact sizes. Upload `metrics-<side>`. The base leg has `continue-on-error`: a base that does not build means "no baseline", not a failed PR. | About 2 to 4 min |
| `metrics: benchmark` | ubuntu, **no Gradle, JDK only** | Downloads both jars. Runs `scripts/metrics/run_ab.sh`: 5 rounds, sides interleaved ABBA. Uploads the JMH JSON. | About 5.5 min |
| `metrics gate` | ubuntu | `if: always()`. Self-tests the comparator, compares, writes the job summary, upserts one PR comment, reads labels **live**, and decides pass or fail. | About 30 s |

Total wall-clock is about 9 to 11 minutes for PRs that touch the runtime, running in parallel with the about 4 minute "build and test". For other PRs, the workflow finishes in about 1 minute, and the gate passes with "nothing to measure". It uses no macOS minutes.

**JMH invocation.** This is identical for both sides and lives in one place, `run_ab.sh`:

```
java -jar <jar> -f 1 -wi 3 -w 300ms -i 5 -r 300ms -bm avgt -tu ns -prof gc -to 60s \
  -rf json -rff <out>/<side>-<round>.json \
  -jvmArgsAppend "-Xms1g -Xmx1g -XX:+AlwaysPreTouch -XX:+UseParallelGC -XX:-DoEscapeAnalysis" \
  -foe <true for head, false for base>
```

- **One fork per side per round, R = 5 rounds.** Round order alternates (base, head), (head, base), and so on. Linear drift in machine speed, from a noisy neighbour or thermal effects, then cancels instead of biasing one side.
- **`-prof gc`** adds `gc.alloc.rate.norm` (B/op) to every result. JMH 1.37 counts the bytes allocated by all threads (CODETOOLS-7903484).
- **`-XX:-DoEscapeAnalysis`** (Q2) makes allocation counts depend on the code, not on whether C2 scalar-replaced a lambda this time. That makes them deterministic across forks, and closer to Android/ART, which eliminates far fewer allocations than C2. Time is compared relatively, so turning escape analysis off does not bias the comparison.
- The fixed heap, `AlwaysPreTouch` and ParallelGC remove heap-resizing and page-fault noise.
- The Gradle daemons never run during measurement, because the benchmark job has no Gradle at all.
- Estimated time: 11 entries × about 2.9 s per fork × 10 forks ≈ 5.3 min.

### 4.3 The comparison rules (`scripts/metrics/bench.py`)

For each benchmark key (JMH name plus sorted params), the inputs are 5 base scores and 5 head scores, each the mean of one fork's 5 iterations. The same holds for B/op.

**Time** (ns/op), with `r = median(head) / median(base)`:

| Verdict | Rule |
|---|---|
| FAIL | `r ≥ 1.50` **and** `min(head) > max(base)` (complete separation) |
| WARN | `r ≥ 1.15` **and** `min(head) > max(base)` |
| IMPROVED | `r ≤ 1/1.15` **and** `max(head) < min(base)` |
| OK | everything else ("within noise") |

**Allocation** (B/op), with `t = max(16 B, 5% × median(base))`:

| Verdict | Rule |
|---|---|
| FAIL | `min(head) − max(base) ≥ t`: every head fork allocates at least `t` more than every base fork |
| WARN | `median(head) − median(base) ≥ max(8 B, 2% × median(base))` and not FAIL |
| IMPROVED | `min(base) − max(head) ≥ t` |
| OK | everything else |

The overall verdict per key is the worse of the two. Report-only keys (regex `BENCH_UNGATED`, initially `ContainerViewModelBenchmark`) get verdicts but never fail.

**Why these numbers (the false-positive trade-off).**

- **Allocation is the primary gate.** With escape analysis off, batched single-threaded operations, and amortised infrastructure, B/op is reproducible to well under 1 B/op across forks. 16 B is the smallest JVM object (12-byte header + padding with compressed oops), so "every head fork ≥ 16 B/op above every base fork" means at least one new object on every operation. Noise cannot produce that. Its false-positive rate is about 0 by construction, and it catches the regression that matters most for a UI-thread library: per-operation garbage.
- **Time is the secondary gate, kept deliberately coarse.**
  - Under the null hypothesis (no change), with interleaved rounds the ten fork scores are close to exchangeable. The chance that all 5 head forks are slower than all 5 base forks is 1/C(10,5) = 1/252 ≈ 0.4% per benchmark, or about 3.5% per run across 9 gated benchmarks. On its own, that is too high to fail on.
  - Adding `r ≥ 1.50` makes a false FAIL need a 50% systematic shift that affects only one side of an interleaved schedule on the same VM. Quansight's same-job study found this setup stable enough to detect regressions above about 50%.
  - The 15% WARN floor sits above the few-percent systematic differences that code layout and JIT luck cause between two different but equivalent jars.
- **What slips through.** A time regression below 50% only warns, and one below 15% is invisible per PR. Accumulated creep is caught by the release drift report (§4.2). Allocation regressions below one object per operation (for example, one object every 2 operations = 8 B/op) only warn.
- **Robustness to missing data.** A key missing on one side is `NEW` / `REMOVED`, never FAIL. If the base jar is missing (the base predates the benchmarks, or the base failed to build), the run is a pass with a notice. If a head benchmark throws or hangs (`-foe true`, `-to 60s`), the run fails: that is a real defect.

### 4.4 Artifact sizes (PR F)

Each build leg runs:

```
./gradlew :anchor:publishToMavenLocal :anchor-compose:publishToMavenLocal :anchor-test:publishToMavenLocal \
  -Dmaven.repo.local=$RUNNER_TEMP/m2
```

- This needs no build change, so it also works on the old base tree. Signing is skipped, because `signAllPublications()` runs only when a key is present. Ubuntu cross-compiles the iOS klibs: run `51086270148` on 2026-12-22 shows `:anchor:compileKotlinIosArm64` on ubuntu.
- The leg then lists `*.jar`, `*.aar` and `*.klib`, excluding `-sources` and `-javadoc`, as `artifactId/<file without version>` with its size in bytes.
- Approximate current sizes: `anchor-desktop.jar` about 105 KiB, iOS klibs about 67 KiB, `anchor-compose-desktop.jar` about 33 KiB.

Verdicts per artifact, with `Δ = head − base`:

| Verdict | Rule |
|---|---|
| FAIL | `Δ ≥ max(16 KiB, 25% × base)` |
| WARN | `Δ ≥ max(2 KiB, 5% × base)` |
| NEW / REMOVED | Artifact present on one side only (WARN) |
| OK | otherwise |

Sizes are deterministic, so there is no noise analysis. The thresholds only decide what is worth a reviewer's attention.

### 4.5 Rollout: shadow mode, calibration, enforcement

- **PR E/F (shadow).**
  - `METRICS_ENFORCE: 'false'`. The gate posts verdicts and prints `would FAIL` as a warning annotation, but always passes.
  - It uploads `report.md` and `bench.json` as the `metrics-report` artifact (30 days) for calibration.
  - **Null control**: E's own PR run, where the benchmark code is identical, must be all OK.
  - **Positive control**: a throwaway draft PR on top of E's branch allocates, fills and sums a 256-byte array on every `reduce`. It must show `ReduceBenchmark` alloc FAIL; time WARN or FAIL is acceptable, because the time FAIL threshold (×1.5) is deliberately coarse and a 256-byte array can stay under it (observed on GitHub runners: +272 B/op alloc FAIL, 19 → 25 ns time WARN, ×1.32); the gate itself still passes because of shadow mode. Then close it. F adds the matching size control: a 64 KiB incompressible resource.
- **Calibration window.** The window is at least 10 metrics runs with `bench=true` on real PRs, or 3 weeks, whichever is longer. Pass criteria:
  - no `would FAIL` except on deliberate controls;
  - at most 2 runs with any WARN on PRs the maintainer judges perf-neutral;
  - allocation spread (max − min across rounds) at most 4 B/op for every gated key.
- **Known calibration issue.** `SignalBenchmark.post[mode=held]` allocation is bimodal per JMH fork on x86 GitHub runners: 105.22 or 145.22 B/op, exactly +40 B. It was not seen on Apple M2. The 40 B/op spread breaks the 4 B/op limit. Estimated rates: head-median WARN in about 14% of runs, gated FAIL in about 0.04%. PR G must fix the benchmark or demote that key to report-only before enforcing.
- **PR G (enforce).** If calibration passes, flip `METRICS_ENFORCE: 'true'`. The maintainer then adds `metrics gate` to the required contexts. If calibration fails, PR G instead tunes one knob: rounds 5 → 7, demote a key to report-only, or raise a threshold. It re-runs the controls and stays in shadow mode.
- **Override.** The PR labels `perf-regression-accepted` and `size-increase-accepted` turn the matching FAIL into a pass with a note. Workflow:
  1. The maintainer adds the label.
  2. They click **Re-run failed jobs**. Only `metrics gate` re-runs (about 30 s), because the upstream jobs succeeded and their artifacts are reused.
  3. The gate reads labels live with `gh pr view --json labels`. A re-run reuses the original event payload, so `github.event.pull_request.labels` would be stale.

**Required-check pitfalls this design avoids.**

1. **A skipped required job counts as passing.** The gate therefore runs with `if: always()` and fails explicitly when `scope` failed, or when a measurement was wanted and the head build or benchmark failed. It never relies on job skipping.
2. **No `labeled` trigger.** A `labeled` event would re-run the whole workflow. Any job-level `if` that skipped it would post a "skipped" (= passing) check on the same SHA, which would mask an earlier failure.
3. **Path filters live inside `scope`, not in `on.paths`.** A path-filtered required workflow never reports on PRs outside its paths, so those PRs block forever.

### 4.6 Contract checks in "build and test" (committed baselines)

These checks are deterministic, so they use committed baselines and run inside the existing required job:

- **ABI (PR B)**: `kotlin { @OptIn(ExperimentalAbiValidation::class) abiValidation { filters { exclude { annotatedWith.add("dev.kioba.anchor.InternalAnchorApi") } } } }` in `dev.kioba.kmp-library`, which only the three published modules apply.
  - Dumps: `<module>/api/**`: a JVM `desktop` dump, an `android` dump and one klib dump per module, nine files in total.
  - `checkKotlinAbi` is wired into `check` by KGP.
  - Ubuntu compiles the iOS klibs, so the klib dump is produced on CI, not inferred.
  - The `InternalAnchorApi` filter matches nothing until plan 007 adds the annotation with `BINARY` retention, so it is pre-wired and harmless.
  - The Android target has its own dump under `<module>/api/android/`.
  - The DSL is still `@ExperimentalAbiValidation` in the docs. The filter block is `exclude {}` in Kotlin 2.5.0.
- **Dependency surface (PR C)**: convention plugin `dev.kioba.dependency-surface`, applied from `dev.kioba.publish`.
  - Activates Gradle dependency locking, `LockMode.STRICT`, on the configurations consumers receive: `desktopRuntimeClasspath`, the Android main runtime classpath, `iosArm64CompileKlibraries` and `iosSimulatorArm64CompileKlibraries`. The exact names are discovered in PR C.
  - The lock state lives in `<module>/dependency-surface.lockfile`, a **custom name on purpose**. Dependabot updates files named `gradle.lockfile` automatically (GA 2025-06-24), which would remove the human from consumer-facing bumps.
  - Task `checkDependencySurface` (in `check`) resolves those graphs. Resolution fails with "Resolved 'x' which is not part of the dependency lock state" or similar when they drift.
  - Accept a change with `./gradlew checkDependencySurface --write-locks`.
  - **Effect on Dependabot**: a consumer-facing bump fails "build and test", so auto-merge cannot complete. A human runs the command and pushes. That push dismisses the bot approval (`dismiss_stale_reviews`), and the auto-merge workflow does not re-approve, because the actor is no longer `dependabot[bot]`. The human approves after reviewing, and adds a CHANGELOG line, which PR I enforces. Bumps that do not reach consumers (AGP, Compose UI for the sample, material3, test-only deps) still auto-merge. No change to `dependabot-auto-merge.yml` is needed.

### 4.7 Reporting

- **Job summary**: always, including on fork and Dependabot PRs and dispatch runs.
- **One sticky PR comment**: identified by the marker `<!-- anchor-metrics -->` and upserted with `gh api` (no third-party action). It is posted only on same-repo, non-Dependabot PRs, because those get a read-only `GITHUB_TOKEN`. The step has `continue-on-error`. Layout:

  ```
  <!-- anchor-metrics -->
  ## Library metrics: PASS (shadow mode)        <- or FAIL / WARN
  base 1a2b3c4 (master) vs head 5d6e7f8 · 5 interleaved rounds · JDK 21.0.x · <CPU model>
  Notices: benchmark sources changed in this PR (compared by name)

  ### Benchmarks
  | Benchmark | time base | time head | Δ time | alloc base | alloc head | Δ alloc | verdict |
  | SignalBenchmark.post[mode=live] | 812 ns | 819 ns | +0.9% | 96 B | 96 B | +0 B | OK |
  ...
  ### Artifact sizes            (PR F)
  | Artifact | base | head | Δ | verdict |
  ### Contract changes          (PR F)
  ABI dumps changed: anchor/api/desktop/anchor.api (+3 −1)   <details> diff </details>
  Dependency lock changed: none
  Thresholds: ...  · Override: label `perf-regression-accepted` / `size-increase-accepted`, then "Re-run failed jobs".
  ```

The contract section duplicates nothing that is enforced; the enforcement is in "build and test". It gathers the consumer-visible diffs in one place and truncates them to stay under the comment size limit.

### 4.8 Hygiene checks

- **PR A**: Adds a `github-actions` entry to `.github/dependabot.yml` (same every-other-Monday cron, minor/patch grouped). Major bumps stay ungrouped and are not auto-merged. Also adds `.github/workflows/workflow-lint.yml`: `rhysd/actionlint:1.7.12` (Docker, includes shellcheck) on PRs that touch `.github/workflows/**` or `.github/dependabot.yml`. It is not required (path-filtered).
- **PR H**: `scripts/check-line-comments.sh` fails on `(^|whitespace)//` in tracked `*.kt` files, excluding KDoc lines that start with `*`. URLs are not matched, because their `//` follows `:`. It runs as the first step of "build and test". The same PR removes the remaining comments: it moves any information into KDoc, or into the test step descriptions, and deletes the rest. `.kts` build scripts are out of scope (Q6).
- **PR I**: `.github/workflows/changelog.yml`, job `changelog`, triggered on `pull_request` [opened, synchronize, reopened, labeled, unlabeled]. It is cheap, so it always runs fully on label events, and its result always reflects the current labels. It fails when the merge diff touches any of the following and `CHANGELOG.md` is untouched, unless the PR has the label `no-changelog`:
  - `(anchor|anchor-compose|anchor-test)/src/*Main/**`
  - `*/api/**`
  - `*/build.gradle.kts`
  - `*/dependency-surface.lockfile`
- **PR J**: Spotless (plugin 8.x) at the root, `ktlint(<catalog version>)` for `**/src/**/*.kt` and `**/*.gradle.kts`. It reads `.editorconfig`. `ktlint_standard_filename = disabled` is mandatory: ktlint's filename rule would push renames of files that plan 029 pins, because their names are JVM and Swift facade names. Landing:
  1. One commit applies the config and one reformats the whole tree.
  2. It lands with no other PR open.
  3. A follow-up PR adds the squash SHA to `.git-blame-ignore-revs`, which GitHub honours.
  4. The CI step is `./gradlew spotlessCheck`.

### 4.9 Required checks after rollout

| Check | Required | Gains |
|---|---|---|
| `build and test` (existing) | yes (already) | Line-comment guard (H), `checkKotlinAbi` (B), `checkDependencySurface` (C), benchmark source compile (D), `spotlessCheck` (J). About +1 min in total. |
| `metrics gate` | yes, after G (maintainer adds it) | Benchmarks + sizes vs base |
| `changelog` | yes, after I (maintainer adds it) | CHANGELOG discipline |
| `actionlint`, `metrics: *` legs | no | n/a |

## 5. Risks

| Risk | Mitigation |
|---|---|
| Systematic code-layout or JIT bias between two equivalent jars produces repeatable small time differences | Time WARN at 15% and FAIL at 50%. Allocation, not time, is the fine-grained gate. |
| Allocation turns out not to be deterministic for some key | The shadow window measures the spread. A key above 4 B/op spread is demoted to report-only (G). |
| kotlinx-benchmark 0.6.0 is 3 days old | PR D falls back to 0.5.0 (Kotlin 2.5 support) if 0.6.0 misbehaves |
| The `…BenchmarkJar` jar is not self-contained | PR D has a fallback: a `Sync` task that assembles `jar + desktopBenchmarkRuntimeClasspath`, run with `java -cp 'lib/*' org.openjdk.jmh.Main` |
| Internal-API benchmarks break on refactors | Compiled in `check`, so the refactoring PR must fix them. Comparison is by name, with a "sources changed" notice. |
| Dokka or the ABI dump pick up the benchmark source set | PR D verifies both. Fix: `suppress` the source set in `dev.kioba.dokka` (ABI validation dumps only `main` compilations). |
| A PR edits the comparator or workflow to dodge the gate | It is visible in the diff. The gate's self-test runs head's tests. A single-maintainer repo accepts this. |
| The metrics workflow lengthens PR wall-clock from about 4 to about 10 min for runtime PRs | Runs only when `scope.bench` is true. Knobs: `BENCH_ROUNDS`, iteration time. Q1. |
| Dependency lock friction (about one consumer-facing bump a month) | One command. It is the intended human checkpoint. Q3. |
| `publishToMavenLocal` fails under the configuration cache | Run that one command with `--no-configuration-cache`, as `package-publish.yml` already does for its publish task |
| The ktlint reformat conflicts with open PRs | Land J last, with an empty queue. Disabling noisy rules in `.editorconfig` is allowed instead of reformatting (Q5). |
| Kotlin 2.5.0 declares full Gradle compatibility only up to 9.8.1; the repo runs 9.9.4 | Pre-existing, not introduced here |

## 6. Open questions (each has a default, so execution can proceed)

- **Q1: Enforce the perf/size gate after calibration?** Default: **yes**. Enforce after the §4.5 window passes, with the §4.3/§4.4 thresholds, and accept about 10 min of wall-clock on runtime PRs. If the maintainer wants it shorter: `BENCH_ROUNDS=4`, which raises the null separation chance to 1/70 per key and is still guarded by `r ≥ 1.5`.
- **Q2: Disable escape analysis in benchmark forks?** Default: **yes**. This makes allocation counts deterministic and Android-like. JVM desktop absolute timings become less representative, which the gate does not care about.
- **Q3: Should the dependency lock be STRICT and blocking, taking consumer-facing bumps out of Dependabot auto-merge?** Default: **yes**. The alternative, `LockMode.LENIENT` plus the lockfile diff in the metrics comment only, is report-only and does not stop the #311 pattern.
- **Q4: Size gate thresholds.** Default: FAIL at `max(16 KiB, 25%)` per artifact, WARN at `max(2 KiB, 5%)`, overridable by label.
- **Q5: Adopt the formatter with a one-time reformat of about 56 files?** Default: **yes**, as the last PR, with no other PR open. The maintainer reviews the reformat and may disable individual ktlint rules in `.editorconfig` instead of accepting a reformat they dislike.
- **Q6: Line-comment guard scope.** Default: all tracked `*.kt` (library, tests, samples, benchmarks). `.kts` build scripts are excluded.
- **Q7: Plan 029's B0.** Default: PR B implements it standalone, and 029's executor then skips B0 and uses the committed dumps for its A3 negative control.

## 7. Sources

- kotlinx-benchmark releases (0.5.0 Kotlin 2.5 support; 0.6.0 2026-12-19): https://github.com/Kotlin/kotlinx-benchmark/releases
- kotlinx-benchmark separate benchmark source set (`associateWith`): https://github.com/Kotlin/kotlinx-benchmark/blob/master/docs/separate-benchmark-source-set.md
- kotlinx-benchmark configuration options (no profiler option): https://github.com/Kotlin/kotlinx-benchmark/blob/master/docs/configuration-options.md
- kotlinx-benchmark#50 (profilers only via the generated jar): https://github.com/Kotlin/kotlinx-benchmark/issues/50
- JMH `-prof gc` counts all threads (CODETOOLS-7903484): https://bugs.openjdk.org/browse/CODETOOLS-7903484
- KGP ABI validation (DSL, `checkKotlinAbi` in `check`, filters, `keepLocallyUnsupportedTargets`): https://kotlinlang.org/docs/gradle-binary-compatibility-validation.html
- binary-compatibility-validator maintenance mode: https://github.com/Kotlin/binary-compatibility-validator
- Kotlin 2.5.0 what's new (return-value checker stable and on by default; Gradle ≤ 9.8.1): https://kotlinlang.org/docs/whatsnew25.html
- Kotlin/Native host support (klibs for Apple targets on Linux): https://kotlinlang.org/docs/native-target-support.html
- Gradle dependency locking (modes, `--write-locks`, custom `lockFile`): https://docs.gradle.org/current/userguide/dependency_locking.html
- Dependabot Gradle lockfile support (GA 2025-06-24): https://github.blog/changelog/2025-06-24-dependabot-support-for-gradle-lockfiles-is-now-generally-available/
- dropbox/dependency-guard (last release 0.5.0, 2024-02-05 per Maven Central metadata): https://github.com/dropbox/dependency-guard
- Same-job relative benchmarking on GitHub Actions (Quansight Labs): https://labs.quansight.org/blog/github-actions-benchmarks
- Runner noise and machine variance (CodSpeed): https://codspeed.io/blog/benchmarks-in-ci-without-noise · CodSpeed Java (early, walltime only): https://codspeed.io/docs/benchmarks/java
- Bencher (hosted continuous benchmarking): https://github.com/bencherdev/bencher
- actionlint 1.7.12: https://github.com/rhysd/actionlint
