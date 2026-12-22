package dev.kioba.anchor.benchmark

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.OperationsPerInvocation
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

/**
 * Measures `cancellable(key) {}` through its public signature only, in two [mode]s.
 *
 * - `sequential`: each call completes before the next, so every call registers, launches, joins
 *   and cleans up a keyed job.
 * - `replace`: [BATCH] callers on one key, all started before any of their jobs runs, so they form
 *   a deep same-key replace queue. The second caller takes the runtime's job lock and waits inside
 *   it for the first job to be cancelled; the callers after it queue on that lock and get it one
 *   at a time. Each then cancels and joins the job of the caller before it. A job or two is
 *   cancelled before it starts; every later one is running in `awaitCancellation` when it is
 *   replaced, so this is the debounce pattern under a burst of calls.
 *
 * The `replace` figure includes the time the callers spend queued on that lock. PR #278 narrows
 * the lock's scope, so it is expected to change this number by design, not as a regression.
 *
 * Guards against map, lock or launch overhead per call, and against joining under a global lock or
 * a growing chain of replaced jobs.
 */
@State(Scope.Thread)
public open class CancellableBenchmark {
  /** Whether calls run one after another or replace each other's running job. */
  @Param("sequential", "replace")
  public var mode: String = "sequential"

  private val runtime: BenchRuntime = plainRuntime()

  /** Runs [BATCH] keyed operations; returns how many of their blocks started. */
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
