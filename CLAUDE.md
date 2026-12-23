# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Anchor is a **state management architecture** for Kotlin Multiplatform applications built on Unidirectional Data Flow (UDF) design with Jetpack Compose integration. It targets Android, iOS (via iosX64, iosArm64, iosSimulatorArm64), and Desktop (JVM).

**Core philosophy**: Minimal, type-safe state management using receiver-based DSLs, immutable state updates, and Flow-based reactivity.

## Git Conventions

This project uses **gitmoji** for all commit messages and PR titles. Every message must start with the appropriate emoji:

| Emoji | Code                      | Usage                  |
|-------|---------------------------|------------------------|
| ✨     | `:sparkles:`              | New feature            |
| ♻️    | `:recycle:`               | Refactor code          |
| 🐛    | `:bug:`                   | Bug fix                |
| ⬆️    | `:arrow_up:`              | Upgrade dependency     |
| 🔖    | `:bookmark:`              | Version bump / release |
| 🧪    | `:test_tube:`             | Add/update tests       |
| 📝    | `:memo:`                  | Documentation          |
| 🏗️   | `:building_construction:` | Architectural changes  |
| 🔥    | `:fire:`                  | Remove code/files      |
| 💚    | `:green_heart:`           | Fix CI build           |

See https://gitmoji.dev for the full list.

**Examples:**

- `✨ Add AnchorEffect composable`
- `♻️ Rename Effect type parameter E to R`
- `⬆️ Bump ui from 1.9.0 to 1.10.1`

## Build Commands

### Testing

```bash
# Run all tests across all platforms and generate aggregated report
./gradlew allTests

# Run tests for specific platforms
./gradlew desktopTest              # Desktop/JVM tests
./gradlew testAndroid               # Android unit tests (all variants)
./gradlew testDebugUnitTest         # Android debug unit tests only
./gradlew iosSimulatorArm64Test     # iOS simulator tests
./gradlew iosX64Test                # iOS x64 tests

# Run connected device tests (requires connected Android device/emulator)
./gradlew connectedAndroidTest      # All flavors
./gradlew connectedDebugAndroidTest # Debug build only
./gradlew connectedAndroidDeviceTest # Tests for androidMain on connected devices

# Run single test class (example for JVM)
./gradlew :anchor-test:desktopTest --tests "dev.kioba.anchor.test.CounterTest"
```

### Building

```bash
# Build all modules
./gradlew build

# Build specific modules
./gradlew :anchor:build           # Core library
./gradlew :anchor-test:build      # Test utilities
./gradlew :androidApp:build       # Sample Android app

# Assemble Android app
./gradlew :androidApp:assembleDebug
./gradlew :androidApp:assembleRelease
```

### Code Quality

```bash
# Run lint on default variant
./gradlew lint

# Run lint with auto-fix for safe suggestions
./gradlew lintFix

# Update lint baseline
./gradlew updateLintBaseline

# Public API (ABI) dumps: committed under <module>/api/, checked by `check`
./gradlew checkKotlinAbi            # fails on any public/binary API change
./gradlew updateKotlinAbi           # after an intended API change; commit the dump diff

# Run all checks (tests + lint)
./gradlew check

# Dependencies consumers receive: locked in <module>/dependency-surface.lockfile, checked by `check`
./gradlew checkDependencySurface --write-locks   # accept a change; commit the lockfiles and note it in the release notes (CHANGELOG.md once plan 027 adds it)
```

### Benchmarks

```bash
./gradlew :anchor:desktopBenchmarkSmokeBenchmark   # every benchmark once, quickly (~20 s)
./gradlew :anchor:desktopBenchmarkBenchmark        # full local run
# Sources: anchor/src/desktopBenchmark (internal access via associateWith). CI compares base vs head (plan 033).
# `check` compiles the benchmark sources (compileBenchmarkKotlinDesktop) so they cannot rot; the JMH jar is built only by the metrics workflow.
```

### Benchmarks

```bash
./gradlew :anchor:desktopBenchmarkSmokeBenchmark   # every benchmark once, quickly (~20 s)
./gradlew :anchor:desktopBenchmarkBenchmark        # full local run
# Sources: anchor/src/desktopBenchmark (internal access via associateWith). CI compares base vs head (plan 033).
# `check` compiles the benchmark sources (compileBenchmarkKotlinDesktop) so they cannot rot; the JMH jar is built only by the metrics workflow.
```

### Performance and size gate

- The `metrics` workflow builds the benchmark jar for the PR's base and head, runs them in 5 interleaved rounds on one runner (`scripts/metrics/run_ab.sh`), and compares allocation (B/op, the fine-grained gate) and time (ns/op, coarse) per benchmark (`scripts/metrics/bench.py`). It posts one PR comment and a job summary; `ContainerViewModelBenchmark` rows are report-only. `EventBenchmark.emit` per-op numbers include about 1/512 of runtime start plus `subscribe()`, and `CancellableBenchmark.cancellable[mode=replace]` will step-change when PR #278 rewrites `cancellable`.
- The `metrics gate` check runs in shadow mode until plan 033 G: threshold FAILs show as "would FAIL" and only infrastructure failures (head build, head benchmark crash or hang) fail it.
- Local A/B, with the base built in a scratch worktree: `./gradlew :anchor:desktopBenchmarkBenchmarkJar` in each tree, then `bash scripts/metrics/run_ab.sh <base-jar> <head-jar> build/ab 3` and `python3 scripts/metrics/bench.py --in build/ab --ungated x --sources-changed false --json build/ab/b.json --md /dev/stdout`. Comparator tests: `python3 -m unittest discover -s scripts/metrics -p 'test_*.py'`.
- Override an accepted regression with the PR label `perf-regression-accepted` (sizes: `size-increase-accepted`, plan 033 F), then **Re-run failed jobs**; the gate reads labels live.
- Release drift report: Actions → metrics → Run workflow (defaults to `master` vs the latest release tag). Run it before `cut release` to catch creep that stays under the per-PR thresholds.

### Publishing

```bash
# Publish to Maven Central (requires credentials)
./gradlew publishToMavenCentral
```

**Note**: Publishing requires Maven Central credentials and signing keys for the vaniktechMavenPublish plugin. The `publish package` workflow passes them as `ORG_GRADLE_PROJECT_mavenCentralUsername`, `ORG_GRADLE_PROJECT_mavenCentralPassword`, `ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword`, and runs `./gradlew publishAndReleaseToMavenCentral`.

Avoid the generic `./gradlew publish` for releases: it publishes to every repository in `publishing.repositories`, which is Maven Central plus the `githubPackages` repository still declared in `convention-plugins/src/main/kotlin/dev.kioba.publish.gradle.kts`. CI stopped publishing to GitHub Packages in #232.

Building needs no repository credentials: external dependencies resolve from `google()` and `mavenCentral()` (see `settings.gradle.kts`).

## Architecture

### Core Abstractions

The architecture is built on a hierarchy of capabilities provided through interfaces:

```
BaseAnchorScope<R, S>           - State, effects, signals, events (no error raising)
├── MutableStateAnchor<S>       - State mutations via `reduce { copy(...) }`
│   └── StateAnchor<S>          - Read-only state access via `state: StateFlow<S>`
├── EffectAnchor<R>             - Side effect execution with effect scope
├── SignalAnchor                - One-time signals via `post { ... }`
└── SubscriptionAnchor          - Event emission via `emit { ... }`

Anchor<R, S, Err>  (abstract base — R: Effect, S: ViewState, Err: domain error type)
├── BaseAnchorScope<R, S>       - Core capabilities (above)
├── CancellableAnchor<R,S,Err>  - Cancellable task management (keyed jobs)
├── Raise<Err>                  - Domain error raising via `raise(error)`
└── DefectAnchor<Err>           - Defect escalation via `orDie(error)`
    └── AnchorSink<R, S, Err>   - Combines all above capabilities
        └── AnchorRuntime<R, S, Err>  - Concrete implementation

ErrorScope<R, S> = BaseAnchorScope<R, S>  (typealias for error handler receivers)
PureAnchor<R, S> = Anchor<R, S, Nothing>  (typealias for anchors without domain errors)
```

**Note**: `AnchorScope<out R, out S>` intentionally stays at 2 type parameters — `Err` is carried on the `Anchor` receiver inside `execute`'s block only, since `raise()` would require contravariant position conflicting with `out` variance. Similarly, `ErrorScope<R, S>` is 2-param by design — error handlers should not be able to call `raise()` or `orDie()`.

**Implementation**: `AnchorRuntime` (`anchor/src/commonMain/kotlin/dev/kioba/anchor/internal/AnchorRuntime.kt`) manages:

- State via `MutableStateFlow<S>`
- Signals via `MutableSharedFlow<SignalProvider>` (one-time UI events)
- Events via `MutableSharedFlow<Event>` (internal reactive stream)
- Coroutine jobs via `MutableMap<Any, Job>` (cancellable operations)

### Marker Interfaces

Four empty marker interfaces provide type safety (`anchor/src/commonMain/kotlin/dev/kioba/anchor/Anchor.kt`):

- `ViewState` - UI state data classes
- `Effect` - External dependencies/side effect scope
- `Signal` - One-time notifications (toasts, navigation, etc.)
- `Event` - Internal event stream for subscriptions

### Data Flow Pattern

```
User Action (Button Click)
    ↓
anchor(CounterAnchor::increment)  // Type-safe callback via CompositionLocal
    ↓
AnchorScope.execute { anchor.increment() }  // Coroutine launch (Dispatchers.Default)
    ↓
reduce { copy(count = count.inc()) }  // Immutable state update
    ↓
MutableStateFlow.update()  // Flow emission
    ↓
collectAsState() in RememberAnchor  // Recomposition trigger
    ↓
UI Recomposition
```

**Parallel flows**:

- `post { Signal }` → `MutableSharedFlow<SignalProvider>` → `HandleSignal` → LaunchedEffect
- `emit { Event }` → `MutableSharedFlow<Event>` → Subscription chains
- `effect { }` → Coroutine execution with R (Effect) receiver

### Compose Integration

**Primary composable**: `RememberAnchor` (`anchor-compose/src/commonMain/kotlin/dev/kioba/anchor/compose/RememberAnchor.kt`)

Responsibilities:

1. Creates/retrieves ViewModel-scoped `AnchorRuntime` via `ContainerViewModel`
2. Collects `state: StateFlow<S>` as `State<S>` (Main.immediate dispatcher)
3. Collects `signals: StateFlow<SignalProvider>` as `State<SignalProvider>`
4. Provides `AnchorScope` via `LocalAnchor` CompositionLocal
5. Provides `SignalProvider` via `LocalSignals` CompositionLocal

**Action creation**: Four overloaded `anchor()` composables (`AnchorAction.kt`) create type-safe callbacks:

```kotlin
anchor(CounterAnchor::increment)              // () -> Unit
anchor(CounterAnchor::updateById)             // (Int) -> Unit
anchor(CounterAnchor::updateByIdAndName)      // (Int, String) -> Unit
anchor(CounterAnchor::updateByIdNameAndAge)   // (Int, String, Int) -> Unit
```

Implementation retrieves `LocalAnchor.current` and returns a callback that calls `scope.execute(block)`.

**Signal handling**: `HandleSignal<T>` composable (`LocalSignal.kt`) triggers LaunchedEffect when signal of type T is emitted.

### Function Receivers (Not Context Receivers)

Despite the README mentioning context receivers, the codebase uses **function receivers** (extension functions):

```kotlin
// Actions are extension functions on the Anchor type
suspend fun CounterAnchor.increment() {
  reduce { copy(count = count.inc()) }
  post { CounterSignal.Increment }
}

// Used via anchor() which provides the receiver implicitly
onClick = anchor(CounterAnchor::increment)
```

The `AnchorScope<R, S>` is a `fun interface` with SAM conversion (stays 2-param — no `Err`):

```kotlin
fun interface AnchorScope<out R : Effect, out S : ViewState> {
  fun execute(block: suspend Anchor<@UnsafeVariance R, @UnsafeVariance S, *>.() -> Unit)
}
```

### Subscriptions & Reactive Chains

**File**: `anchor/src/commonMain/kotlin/dev/kioba/anchor/SubscriptionDsl.kt`

Subscriptions set up reactive event handling chains:

```kotlin
suspend fun MainSubScope.subscriptions() {
  connect(::refresh)  // Connect event flow to handler
}

internal fun MainSubScope.refresh(flow: Flow<MainEvent>): Flow<Int> =
  flow
    .filter { it is MainEvent.Refresh || it is MainEvent.Cancel }
    .flatMapLatest { mainEvent ->
      when (mainEvent) {
        MainEvent.Refresh -> effect.fetchData()
        MainEvent.Cancel -> emptyFlow()
      }
    }
    .anchor(MainAnchor::updateCounter)  // Apply result to anchor
```

**Lifecycle**:

- `init` block: Runs on scope initialization
- `subscriptions` block: Sets up reactive chains (via `anchor.subscribe()` in ContainerViewModel)

### Testing Infrastructure

**Module**: `anchor-test` provides BDD-style testing DSL

**Core function**: `runAnchorTest` (`anchor-test/src/commonMain/kotlin/dev/kioba/anchor/test/AnchorTest.kt`)

```kotlin
runAnchorTest(RememberAnchorScope::counterAnchor) {
  given("the screen started") {
    initialState { CounterState(count = -1) }
  }

  on("incrementing the counter", CounterAnchor::increment)

  verify("the state updated correctly") {
    assertState { copy(count = 0) }
    assertSignal { CounterSignal.Increment }
  }
}
```

**Test scopes**:

- `GivenScope<R, S>` - Setup initial state, effect scope, preconditions
- `VerifyScope<R, S>` - Assert state changes, signals, events, effects
- `AnchorTestScope<R, S>` - Orchestrator connecting given/on/verify

**Test runtime** (`AnchorTestRuntime.kt`) records all actions (reduce, signal, emit, effect) for deterministic verification.

## Module Structure

```
anchor/                      # Core library (publishable)
├── commonMain/             # Multiplatform code
│   ├── Anchor.kt           # Interface hierarchy (Anchor<R,S,Err>)
│   ├── PureAnchor.kt       # Typealias PureAnchor<R,S> = Anchor<R,S,Nothing>
│   ├── AnchorScope.kt      # UI-to-Anchor bridge (stays 2-param)
│   ├── SubscriptionDsl.kt  # Reactive event handling
│   ├── internal/
│   │   ├── AnchorRuntime.kt  # Concrete implementation
│   │   └── ContainedScope.kt # Internal scope bridge
│   └── viewmodel/          # ViewModel integration
├── iosMain/                # iOS-specific
│   ├── RememberAnchor.kt   # iOS anchor creation
│   └── NativeFlows.kt      # Flow wrappers for Swift

anchor-compose/              # Compose bindings (publishable)
└── commonMain/
    └── compose/
        ├── RememberAnchor.kt    # Main composable
        ├── AnchorAction.kt      # Action creation
        ├── LocalScope.kt        # AnchorScope CompositionLocal
        └── LocalSignal.kt       # Signal handling

anchor-test/                 # Test utilities (publishable)
└── commonMain/
    ├── AnchorTest.kt        # BDD test DSL
    └── scopes/              # Test scope implementations

features/                    # Example feature modules
├── counter/                 # Simple counter example
├── config/                  # Configuration example
└── main/                    # Complex example with subscriptions

androidApp/                  # Sample Android application
```

## Development Patterns

### Creating a New Feature

1. **Define state and markers**:

```kotlin
data class MyState(val value: Int = 0) : ViewState
class MyEffect : Effect
sealed interface MySignal : Signal {
  data object Success : MySignal
}
sealed interface MyEvent : Event {
  data object Refresh : MyEvent
}
```

2. **Create anchor factory**:

```kotlin
fun RememberAnchorScope.myAnchor(): Anchor<MyEffect, MyState, Nothing> =
  create(
    initialState = ::MyState,
    effectScope = { MyEffect() },
    init = { /* Optional: initialize */ },
    subscriptions = { /* Optional: reactive chains */ }
  )
```

3. **Define actions as extension functions**:

```kotlin
suspend fun MyAnchor.increment() {
  reduce { copy(value = value + 1) }
  post { MySignal.Success }
}

suspend fun MyAnchor.loadData() {
  cancellable(key = "load") {
    val result = effect { fetchFromApi() }
    reduce { copy(value = result) }
  }
}
```

4. **Use in Compose UI**:

```kotlin
@Composable
fun MyFeature() {
  RememberAnchor(scope = { myAnchor() }) { state ->
    HandleSignal<MySignal> { signal ->
      // Handle one-time events
    }

    Button(onClick = anchor(MyAnchor::increment)) {
      Text("Count: ${state.value}")
    }
  }
}
```

### Testing Pattern

```kotlin
class MyFeatureTest {
  @Test
  fun testIncrement() = runAnchorTest(RememberAnchorScope::myAnchor) {
    given("initial state") {
      initialState { MyState(value = 0) }
    }

    on("incrementing", MyAnchor::increment)

    verify("state incremented") {
      assertState { copy(value = 1) }
      assertSignal { MySignal.Success }
    }
  }
}
```

### Effect Scope Pattern

Effects are external dependencies passed to actions:

```kotlin
class MyEffect(
  val apiClient: ApiClient,
  val database: Database,
  val analytics: Analytics
) : Effect

suspend fun MyAnchor.loadUser(id: Int) {
  val user = effect { apiClient.getUser(id) }  // `this` is MyEffect
  reduce { copy(user = user) }
}
```

### Cancellable Operations

Use `cancellable` with a key to auto-cancel previous operations:

```kotlin
suspend fun SearchAnchor.search(query: String) {
  cancellable(key = "search") {
    delay(300) // debounce
    val results = effect { api.search(query) }
    reduce { copy(results = results) }
  }
}
```

Each new `search()` call cancels the previous job with key `"search"`.

## Important Notes

### Comments

- Kotlin code is documented with KDoc only; `//` comments fail CI (`scripts/check-line-comments.sh`). Information-bearing comments belong in KDoc on the declaration.

### Type Safety

- Actions are **type-safe extension functions** on specific Anchor types
- `anchor()` composable performs safe casting (guaranteed by RememberAnchor providing correct anchor)
- Use function references (`::increment`) over lambdas for better IDE support

### Immutability

- **Always** use `reduce { copy(...) }` for state updates
- Never mutate state directly
- Reducers must be pure (same input → same output)

### Multiplatform Considerations

- Core logic in `commonMain` is platform-agnostic
- Compose integration in `androidMain` is Android-specific
- iOS integration uses native Kotlin/Native ObjC export with `NativeStateFlow`/`NativeSharedFlow` bridge wrappers for Flow collection from Swift
- Desktop uses JVM target with standard Compose Desktop

### Coroutine Dispatchers

- Actions execute on `Dispatchers.Default` (via `AnchorScope.execute`)
- State collection on `Main.immediate` (via `RememberAnchor`)
- Effects default to `Dispatchers.IO` (configurable per effect call)
- ViewModelScope manages lifecycle

### Current Version

Published version: `0.1.8` (see `gradle.properties:16`)

## Common Issues

### "Unused Kotlin Source Sets" Warning

The warning about `androidInstrumentedTest` and `androidUnitTest` is expected due to the multiplatform library setup using `androidLibrary` DSL. Source sets are properly configured via `withDeviceTestBuilder` and `withHostTestBuilder`.

### Explicit API Mode

The library uses `kotlin { explicitApi() }`, requiring all public APIs to have explicit visibility modifiers and return types.
