package dev.kioba.anchor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private sealed interface FetchEvent : Event {
  data class Fetch(val fail: Boolean) : FetchEvent

  data object Hang : FetchEvent

  data object Probe : FetchEvent
}

private class FetchFailure(message: String) : RuntimeException(message)

@OptIn(ExperimentalCoroutinesApi::class)
class AnchorErrorsTest {

  @Test
  fun `a defect from an inner flow is routed and later events still work`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e.message } }) {
          connect<FetchEvent.Fetch> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event.fail) throw FetchFailure("fetch failed")
                  emit(1)
                }.anchorErrors()
              }.anchor { value -> loads.update { it + value } }
              .recordEnd(ended, "fetch")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { FetchEvent.Fetch(fail = true) }
        assertEquals(listOf<String?>("fetch failed"), defects.awaitSize(1))

        anchor.emit { FetchEvent.Fetch(fail = false) }
        assertEquals(listOf(1), loads.awaitSize(1))

        anchor.emit { FetchEvent.Fetch(fail = true) }
        anchor.emit { FetchEvent.Fetch(fail = false) }
        assertEquals(listOf(1, 1), loads.awaitSize(2))
        assertEquals(listOf<String?>("fetch failed", "fetch failed"), defects.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  @Test
  fun `a domain error from an inner flow is routed to onDomainError`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val errors = MutableStateFlow<List<TestError>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(
          onDomainError = { error -> errors.update { it + error } },
          defect = { e -> defects.update { it + e } },
        ) {
          connect<FetchEvent.Fetch> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event.fail) throw RaisedException(TestError.NotFound)
                  emit(1)
                }.anchorErrors()
              }.anchor { value -> loads.update { it + value } }
              .recordEnd(ended, "fetch")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { FetchEvent.Fetch(fail = true) }
        assertEquals(listOf<TestError>(TestError.NotFound), errors.awaitSize(1))

        anchor.emit { FetchEvent.Fetch(fail = false) }
        assertEquals(listOf(1), loads.awaitSize(1))
        assertEquals(emptyList(), defects.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  /** Fails on every event, the way a fetch does while offline, and runs again only on the next event. */
  @Test
  fun `each failing inner run is routed exactly once`(): Unit =
    runBlocking {
      val runs = MutableStateFlow(0)
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e.message } }) {
          connect<FetchEvent.Fetch> { events ->
            events
              .flatMapLatest {
                flow<Int> {
                  runs.update { it + 1 }
                  throw FetchFailure("offline")
                }.anchorErrors()
              }.recordEnd(ended, "fetch")
          }
          connect<FetchEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        repeat(5) {
          anchor.emit { FetchEvent.Fetch(fail = true) }
          defects.awaitSize(it + 1)
        }

        anchor.emit { FetchEvent.Probe }
        probes.awaitSize(1)
        assertEquals(5, runs.value)
        assertEquals(List<String?>(5) { "offline" }, defects.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  /** A `Hang` inner flow never ends on its own; the next event makes `flatMapLatest` cancel it. */
  @Test
  fun `an inner flow that flatMapLatest cancels is not routed`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val started = CompletableDeferred<Unit>()
      val routed = MutableStateFlow<List<Any>>(emptyList())
      val anchor =
        subscribedAnchor(
          onDomainError = { error -> routed.update { it + error } },
          defect = { e -> routed.update { it + e } },
        ) {
          connect<FetchEvent> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event is FetchEvent.Hang) {
                    started.complete(Unit)
                    awaitCancellation()
                  }
                  emit(1)
                }.anchorErrors()
              }.anchor { value -> loads.update { it + value } }
          }
        }

      anchor.whileSubscribed {
        anchor.emit { FetchEvent.Hang }
        withTimeout(2_000) { started.await() }

        anchor.emit { FetchEvent.Fetch(fail = false) }

        assertEquals(listOf(1), loads.awaitSize(1))
        assertEquals(emptyList(), routed.value)
      }
    }

  @Test
  fun `cancelling the subscribing scope is not routed`(): Unit =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val routed = MutableStateFlow<List<Any>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(
          onDomainError = { error -> routed.update { it + error } },
          defect = { e -> routed.update { it + e } },
        ) {
          connect<FetchEvent.Hang> { events ->
            events
              .flatMapLatest {
                flow<Int> {
                  started.complete(Unit)
                  awaitCancellation()
                }.anchorErrors()
              }.recordEnd(ended, "hang")
          }
        }

      coroutineScope {
        val subscriber = launch { anchor.subscribe() }
        anchor.emit { FetchEvent.Hang }
        withTimeout(2_000) { started.await() }

        subscriber.cancelAndJoin()

        assertEquals(listOf("hang"), ended.value)
        assertEquals(emptyList(), routed.value)
      }
    }

  /**
   * Pins current behavior that plans/030 is expected to change, by routing these
   * to `defect`; update this test there.
   *
   * A timeout and a domain error with no `onDomainError` are both
   * `CancellationException`s, which `safeExecute` rethrows without routing. Rethrown
   * from a `flatMapLatest` inner flow, each ends only that inner flow, silently.
   */
  @Test
  fun `a cancellation from an inner flow is not routed and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val innerEnds = MutableStateFlow<List<Throwable?>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<FetchEvent> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  when (event) {
                    FetchEvent.Hang -> withTimeout(1) { awaitCancellation() }
                    FetchEvent.Probe -> throw RaisedException(TestError.NotFound)
                    is FetchEvent.Fetch -> emit(1)
                  }
                }.anchorErrors()
                  .onCompletion { cause -> if (event !is FetchEvent.Fetch) innerEnds.update { it + cause } }
              }.anchor { value -> loads.update { it + value } }
              .recordEnd(ended, "fetch")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { FetchEvent.Hang }
        assertTrue(innerEnds.awaitSize(1).single() is TimeoutCancellationException)
        anchor.emit { FetchEvent.Fetch(fail = false) }
        assertEquals(listOf(1), loads.awaitSize(1))

        anchor.emit { FetchEvent.Probe }
        assertTrue(innerEnds.awaitSize(2).last() is RaisedException)
        anchor.emit { FetchEvent.Fetch(fail = false) }
        assertEquals(listOf(1, 1), loads.awaitSize(2))

        assertEquals(emptyList(), defects.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  @Test
  fun `without a matching handler the error ends only its listener`(): Unit =
    runBlocking {
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor {
          connect<FetchEvent.Fetch> { events ->
            events
              .flatMapLatest {
                flow<Int> { throw FetchFailure("offline") }.anchorErrors()
              }.recordEnd(ended, "fetch")
          }
          connect<FetchEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        anchor.emit { FetchEvent.Fetch(fail = true) }
        assertEquals(listOf("fetch"), ended.awaitSize(1))

        anchor.emit { FetchEvent.Probe }
        assertEquals(listOf<Event>(FetchEvent.Probe), probes.awaitSize(1))
      }
    }
}
