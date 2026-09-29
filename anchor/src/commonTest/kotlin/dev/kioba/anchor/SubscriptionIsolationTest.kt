package dev.kioba.anchor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private sealed interface LoadEvent : Event {
  data class Load(val fail: Boolean) : LoadEvent

  data object Probe : LoadEvent
}

private class LoadFailure(message: String) : RuntimeException(message)

/**
 * Pins which errors end a `connect()` listener and which are routed per event
 * while the listener keeps running.
 *
 * An error inside an `.anchor {}` action is routed to `onDomainError` or
 * `defect` for that event only. An error anywhere else in the chain (an
 * operator before or after `.anchor {}`, or a `flatMapLatest` inner flow) is
 * routed once and ends the listener for good. So are unhandled errors,
 * cancellation exceptions that do not come from the scope, and an error
 * handler that throws. Sibling listeners keep running in every case.
 *
 * `anchorErrors()` at the end of an inner flow keeps the listener alive; see
 * `AnchorErrorsTest`.
 */
class SubscriptionIsolationTest {

  @Test
  fun `a defect thrown inside an anchor action is routed and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e.message } }) {
          connect<LoadEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) throw LoadFailure("action failed")
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        anchor.emit { LoadEvent.Load(fail = false) }

        assertEquals(listOf(false), loads.awaitSize(1))
        assertEquals(listOf<String?>("action failed"), defects.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  @Test
  fun `a domain error raised inside an anchor action is routed and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val errors = MutableStateFlow<List<TestError>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(onDomainError = { error -> errors.update { it + error } }) {
          connect<LoadEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) raise(TestError.NotFound)
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        anchor.emit { LoadEvent.Load(fail = false) }

        assertEquals(listOf(false), loads.awaitSize(1))
        assertEquals(listOf<TestError>(TestError.NotFound), errors.value)
        assertEquals(emptyList(), ended.value)
      }
    }

  /**
   * The error is routed once and the listener is gone: the next `Load` is never
   * seen, and the listener is not restarted, so it never receives a second `Created`.
   */
  @Test
  fun `a handled error thrown upstream of anchor ends the listener`(): Unit =
    runBlocking {
      val received = MutableStateFlow<List<Event>>(emptyList())
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e.message } }) {
          connect<Event> { events ->
            events
              .onEach { event -> received.update { it + event } }
              .map { event ->
                if (event is LoadEvent.Load && event.fail) throw LoadFailure("upstream failed")
                event
              }.anchor { event -> if (event is LoadEvent.Load) loads.update { it + event.fail } }
              .recordEnd(ended, "load")
          }
          connect<LoadEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        assertEquals(listOf<String?>("upstream failed"), defects.awaitSize(1))
        assertEquals(listOf("load"), ended.awaitSize(1))

        anchor.emit { LoadEvent.Load(fail = false) }
        anchor.emit { LoadEvent.Probe }
        probes.awaitSize(1)

        assertEquals(listOf(Created, LoadEvent.Load(fail = true)), received.value)
        assertEquals(emptyList(), loads.value)
        assertEquals(listOf("load"), ended.value)
      }
    }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `a handled error from a flatMapLatest inner flow ends the listener`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e.message } }) {
          connect<LoadEvent.Load> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event.fail) throw LoadFailure("fetch failed")
                  emit(1)
                }
              }.anchor { value -> loads.update { it + value } }
              .recordEnd(ended, "load")
          }
          connect<LoadEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        assertEquals(listOf<String?>("fetch failed"), defects.awaitSize(1))
        assertEquals(listOf("load"), ended.awaitSize(1))

        anchor.emit { LoadEvent.Load(fail = false) }
        anchor.emit { LoadEvent.Probe }
        probes.awaitSize(1)

        assertEquals(emptyList(), loads.value)
        assertEquals(listOf<String?>("fetch failed"), defects.value)
      }
    }

  @OptIn(ExperimentalCoroutinesApi::class)
  @Test
  fun `catching inside the flatMapLatest inner flow keeps the listener alive`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Int>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { throw AssertionError("defect must not be reached") }) {
          connect<LoadEvent.Load> { events ->
            events
              .flatMapLatest { event ->
                flow {
                  if (event.fail) throw LoadFailure("fetch failed")
                  emit(1)
                }.catch { emit(-1) }
              }.anchor { value -> loads.update { it + value } }
              .recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        anchor.emit { LoadEvent.Load(fail = false) }

        assertEquals(listOf(-1, 1), loads.awaitSize(2))
        assertEquals(emptyList(), ended.value)
      }
    }

  @Test
  fun `a handled failure in one listener does not affect its sibling`(): Unit =
    runBlocking {
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = {}) {
          connect<LoadEvent.Load> { events ->
            events
              .map<LoadEvent.Load, Unit> { throw LoadFailure("upstream failed") }
              .recordEnd(ended, "load")
          }
          connect<LoadEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        ended.awaitSize(1)

        anchor.emit { LoadEvent.Probe }
        anchor.emit { LoadEvent.Probe }

        assertEquals(listOf<Event>(LoadEvent.Probe, LoadEvent.Probe), probes.awaitSize(2))
        assertEquals(listOf("load"), ended.value)
      }
    }

  @Test
  fun `an unhandled defect inside an anchor action ends only its listener`(): Unit =
    runBlocking {
      val probes = MutableStateFlow<List<Event>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor {
          connect<LoadEvent.Load> { events ->
            events.anchor { throw LoadFailure("action failed") }.recordEnd(ended, "load")
          }
          connect<LoadEvent.Probe> { events -> events.onEach { event -> probes.update { it + event } } }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        ended.awaitSize(1)

        anchor.emit { LoadEvent.Probe }
        assertEquals(listOf<Event>(LoadEvent.Probe), probes.awaitSize(1))
        assertEquals(listOf("load"), ended.value)
      }
    }

  @Test
  fun `a domain error with only defect configured is routed and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<LoadEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) raise(TestError.NotFound)
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        anchor.emit { LoadEvent.Load(fail = false) }

        assertEquals(listOf(false), loads.awaitSize(1))
        assertEquals(TestError.NotFound, assertIs<DomainDefectException>(defects.value.single()).error)
        assertEquals(emptyList(), ended.value)
      }
    }

  @Test
  fun `a timeout inside an anchor action is routed to defect and the listener survives`(): Unit =
    runBlocking {
      val loads = MutableStateFlow<List<Boolean>>(emptyList())
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<LoadEvent.Load> { events ->
            events
              .anchor { event ->
                if (event.fail) withTimeout(1) { awaitCancellation() }
                loads.update { it + event.fail }
              }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        anchor.emit { LoadEvent.Load(fail = false) }

        assertEquals(listOf(false), loads.awaitSize(1))
        assertIs<TimeoutCancellationException>(defects.value.single())
        assertEquals(emptyList(), ended.value)
      }
    }

  /**
   * Pins current behavior that plans/030 is expected to change (the handler
   * runs twice); update this test there, nothing else depends on it.
   *
   * The chain-level catch hands the handler's own failure back to it.
   */
  @Test
  fun `a defect handler that throws ends the listener`(): Unit =
    runBlocking {
      val defects = MutableStateFlow<List<String?>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(
          defect = { e ->
            defects.update { it + e.message }
            throw IllegalStateException("defect handler failed")
          },
        ) {
          connect<LoadEvent.Load> { events ->
            events.anchor { throw LoadFailure("action failed") }.recordEnd(ended, "load")
          }
        }

      anchor.whileSubscribed {
        anchor.emit { LoadEvent.Load(fail = true) }
        ended.awaitSize(1)

        assertEquals(listOf<String?>("action failed", "defect handler failed"), defects.awaitSize(2))
      }
    }

  @Test
  fun `cancelling the subscribing scope stops every listener without reaching defect`(): Unit =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val defects = MutableStateFlow<List<Throwable>>(emptyList())
      val ended = MutableStateFlow<List<String>>(emptyList())
      val anchor =
        subscribedAnchor(defect = { e -> defects.update { it + e } }) {
          connect<LoadEvent.Load> { events ->
            events
              .anchor {
                started.complete(Unit)
                awaitCancellation()
              }.recordEnd(ended, "load")
          }
          connect<LoadEvent.Probe> { events -> events.onEach {}.recordEnd(ended, "probe") }
        }

      coroutineScope {
        val subscriber = launch { anchor.subscribe() }
        anchor.emit { LoadEvent.Load(fail = false) }
        withTimeout(2_000) { started.await() }

        subscriber.cancelAndJoin()

        assertEquals(setOf("load", "probe"), ended.value.toSet())
        assertEquals(emptyList(), defects.value)
      }
    }
}
