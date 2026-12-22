package dev.kioba.anchor

import dev.kioba.anchor.internal.AnchorRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Drives `cancellable` from many threads on [Dispatchers.Default]. The
 * virtual-time tests in commonTest run every caller on one test thread, so they
 * cannot catch a `jobsMutex` mistake that only shows under real parallelism.
 *
 * The assertions hold for every interleaving, so the test needs no timing: a
 * correct runtime always passes, and a broken one fails whenever two same-key
 * blocks happen to overlap or an entry is left behind.
 */
class CancellableRealThreadTest {

  @Test
  fun `same-key blocks never overlap across threads and no entry is left behind`(): Unit =
    runBlocking {
      val anchor =
        AnchorRuntime<EmptyEffect, TestState, Nothing>(
          initialState = { TestState(value = 0) },
          effectScope = { EmptyEffect },
          init = null,
          subscriptions = null,
        )
      val keys = 8
      val running = List(keys) { AtomicInteger() }
      val maxRunning = List(keys) { AtomicInteger() }
      val completedKeys = ConcurrentHashMap.newKeySet<Int>()

      withContext(Dispatchers.Default) {
        List(800) { i ->
          val key = i % keys
          async {
            anchor.cancellable(key) {
              val now = running[key].incrementAndGet()
              maxRunning[key].accumulateAndGet(now, ::maxOf)
              try {
                repeat(10) { yield() }
                completedKeys.add(key)
              } finally {
                running[key].decrementAndGet()
              }
            }
          }
        }.awaitAll()
      }

      assertEquals(List(keys) { 1 }, maxRunning.map { it.get() }, "At most one block per key may run at a time")
      assertEquals((0 until keys).toSet(), completedKeys, "The last call on every key must complete")
      assertTrue(anchor.jobs.isEmpty(), "Every entry must be removed, but ${anchor.jobs.size} remain")
    }
}
