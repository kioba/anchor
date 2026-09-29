package dev.kioba.anchor.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.Lifecycle
import dev.kioba.anchor.EmptyEffect
import dev.kioba.anchor.RememberAnchorScope
import dev.kioba.anchor.SignalProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

private suspend fun TestAnchor.postThenComplete(
  signal: TestSignal,
  done: CompletableDeferred<Unit>,
) {
  post { signal }
  done.complete(Unit)
}

/** Posts [count] toasts numbered from 1, adding one to [posted] after each `post` returns. */
private suspend fun TestAnchor.postCounted(
  count: Int,
  posted: AtomicInteger,
) {
  repeat(count) { index ->
    post { TestSignal.Toast(index + 1) }
    posted.incrementAndGet()
  }
}

/** The runtime's signal buffer: `MutableSharedFlow(extraBufferCapacity = 64)` in `AnchorRuntime`. */
private const val SIGNAL_BUFFER = 64

/** An anchor whose `init` posts [signals], then completes [posted]. */
private fun RememberAnchorScope.initSignalAnchor(
  signals: List<TestSignal>,
  posted: CompletableDeferred<Unit>,
): TestAnchor =
  create(
    initialState = ::TestState,
    effectScope = { EmptyEffect },
    init = {
      signals.forEach { signal -> post { signal } }
      posted.complete(Unit)
    },
  )

/**
 * Counts the collectors attached to the anchor's signal stream, so a test can wait for a
 * HandleSignal to attach (or detach) before posting. Install it with [CountSubscribers].
 */
private class SignalSubscribers {
  private val attached = AtomicInteger(0)
  private val attachments = AtomicInteger(0)

  /** Collectors attached right now. */
  val count: Int
    get() = attached.get()

  /** Collectors ever attached, so a restarted collection shows up even if it re-attached at once. */
  val total: Int
    get() = attachments.get()

  /**
   * Counts the collectors of [signals].
   *
   * `onSubscription` runs once the upstream subscription is registered, so a signal posted after
   * [count] goes up reaches the collector. The decrement runs after the upstream slot is freed.
   */
  fun wrap(signals: Flow<SignalProvider>): Flow<SignalProvider> =
    flow {
      var subscribed = false
      try {
        emitAll(
          (signals as SharedFlow<SignalProvider>).onSubscription {
            subscribed = true
            attached.incrementAndGet()
            attachments.incrementAndGet()
          },
        )
      } finally {
        if (subscribed) attached.decrementAndGet()
      }
    }
}

/** Provides [content] with the enclosing RememberAnchor's signal stream, counted by [subscribers]. */
@Composable
private fun CountSubscribers(
  subscribers: SignalSubscribers,
  content: @Composable () -> Unit,
) {
  val signals = LocalSignals.current
  val counted = remember(signals) { subscribers.wrap(signals) }
  CompositionLocalProvider(LocalSignals provides counted, content = content)
}

/** Posts [signal] through [post] and waits until the action has emitted it. */
@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.postAndAwait(
  post: (TestSignal, CompletableDeferred<Unit>) -> Unit,
  signal: TestSignal,
) {
  val done = CompletableDeferred<Unit>()
  post(signal, done)
  waitUntil(conditionDescription = "$signal posted", timeoutMillis = 5_000) { done.isCompleted }
}

@OptIn(ExperimentalTestApi::class)
class HandleSignalTest {
  @Test
  fun `burst of signals are all handled`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val received = CopyOnWriteArrayList<Int>()
      lateinit var postSignals: (List<TestSignal>) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "burst") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> { received += it.n }
            postSignals = anchor(TestAnchor::postSignals)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }

      postSignals(listOf(TestSignal.Toast(1), TestSignal.Toast(2), TestSignal.Toast(3)))
      waitUntil(conditionDescription = "last signal handled", timeoutMillis = 5_000) { 3 in received }
      drainUiThread()
      assertEquals(listOf(1, 2, 3), received.toList())
    }

  @Test
  fun `slow handler is not cancelled by next signal`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val started = CopyOnWriteArrayList<Int>()
      val completed = CopyOnWriteArrayList<Int>()
      val release = CompletableDeferred<Unit>()
      lateinit var post: (TestSignal, CompletableDeferred<Unit>) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "slow-handler") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> {
              started += it.n
              if (it.n == 1) release.await()
              completed += it.n
            }
            post = anchor(TestAnchor::postThenComplete)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }

      postAndAwait(post, TestSignal.Toast(1))
      waitUntil(conditionDescription = "first handler started", timeoutMillis = 5_000) { 1 in started }
      postAndAwait(post, TestSignal.Toast(2))
      drainUiThread()
      release.complete(Unit)

      waitUntil(conditionDescription = "second handler completed", timeoutMillis = 5_000) { 2 in completed }
      drainUiThread()
      assertEquals(listOf(1, 2), started.toList())
      assertEquals(listOf(1, 2), completed.toList())
    }

  @Test
  fun `signals of other types are ignored`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val toasts = CopyOnWriteArrayList<Int>()
      val others = CopyOnWriteArrayList<TestSignal.Other>()
      lateinit var post: (TestSignal, CompletableDeferred<Unit>) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "other-types") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> { toasts += it.n }
            HandleSignal<TestSignal.Other> { others += it }
            post = anchor(TestAnchor::postThenComplete)
          }
        }
      }
      waitUntil(conditionDescription = "collectors attached", timeoutMillis = 5_000) { subscribers.count == 2 }

      postAndAwait(post, TestSignal.Other)
      waitUntil(conditionDescription = "Other handled", timeoutMillis = 5_000) { others.isNotEmpty() }
      postAndAwait(post, TestSignal.Toast(1))
      waitUntil(conditionDescription = "Toast handled", timeoutMillis = 5_000) { toasts.isNotEmpty() }
      drainUiThread()
      assertEquals(listOf(1), toasts.toList())
      assertEquals(listOf(TestSignal.Other), others.toList())
    }

  /**
   * Toast(2) is posted while no collector is attached. The signal stream has no replay, so it is
   * dropped, not delivered on restart. Plan 024 (#266) changes the expected result to `[1, 2, 3]`.
   */
  @Test
  fun `collection stops below STARTED and resumes on restart`() =
    runComposeUiTest {
      val lifecycle = TestLifecycleOwner()
      val subscribers = SignalSubscribers()
      val received = CopyOnWriteArrayList<Int>()
      lateinit var post: (TestSignal, CompletableDeferred<Unit>) -> Unit
      setContentWithLifecycle(lifecycle) {
        RememberAnchor(scope = { testAnchor() }, customKey = "lifecycle") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> { received += it.n }
            post = anchor(TestAnchor::postThenComplete)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }
      postAndAwait(post, TestSignal.Toast(1))
      waitUntil(conditionDescription = "Toast(1) handled", timeoutMillis = 5_000) { 1 in received }

      moveLifecycleTo(lifecycle, Lifecycle.State.CREATED)
      waitUntil(conditionDescription = "collector detached", timeoutMillis = 5_000) { subscribers.count == 0 }
      postAndAwait(post, TestSignal.Toast(2))

      moveLifecycleTo(lifecycle, Lifecycle.State.RESUMED)
      waitUntil(conditionDescription = "collector re-attached", timeoutMillis = 5_000) { subscribers.count == 1 }
      postAndAwait(post, TestSignal.Toast(3))
      waitUntil(conditionDescription = "Toast(3) handled", timeoutMillis = 5_000) { 3 in received }
      drainUiThread()
      // Toast(2) was posted while no collector was attached. It is held and delivered once the
      // collector re-attaches, ahead of Toast(3).
      assertEquals(listOf(1, 2, 3), received.toList())
    }

  @Test
  fun `signals posted from init reach two typed handlers`() =
    runComposeUiTest {
      val posted = CompletableDeferred<Unit>()
      val toasts = CopyOnWriteArrayList<Int>()
      val others = CopyOnWriteArrayList<TestSignal.Other>()
      setContent {
        RememberAnchor(
          scope = { initSignalAnchor(listOf(TestSignal.Other, TestSignal.Toast(1)), posted) },
          customKey = "init-two-handlers",
        ) {
          HandleSignal<TestSignal.Toast> { toasts += it.n }
          HandleSignal<TestSignal.Other> { others += it }
        }
      }

      waitUntil(conditionDescription = "both init signals handled", timeoutMillis = 5_000) {
        toasts.isNotEmpty() && others.isNotEmpty()
      }
      drainUiThread()
      assertEquals(listOf(1), toasts.toList())
      assertEquals(listOf(TestSignal.Other), others.toList())
    }

  @Test
  fun `each typed handler attaching after init receives only its own held signal`() =
    runComposeUiTest {
      val posted = CompletableDeferred<Unit>()
      val toasts = CopyOnWriteArrayList<Int>()
      val others = CopyOnWriteArrayList<TestSignal.Other>()
      var showHandlers by mutableStateOf(false)
      setContent {
        RememberAnchor(
          scope = { initSignalAnchor(listOf(TestSignal.Other, TestSignal.Toast(1)), posted) },
          customKey = "init-late-handlers",
        ) {
          if (showHandlers) {
            // The Toast handler attaches first. It must leave the held Other for the Other handler.
            HandleSignal<TestSignal.Toast> { toasts += it.n }
            HandleSignal<TestSignal.Other> { others += it }
          }
        }
      }
      waitUntil(conditionDescription = "init posted", timeoutMillis = 5_000) { posted.isCompleted }

      runOnUiThread { showHandlers = true }
      waitUntil(conditionDescription = "both held signals handled", timeoutMillis = 5_000) {
        toasts.isNotEmpty() && others.isNotEmpty()
      }
      drainUiThread()
      assertEquals(listOf(1), toasts.toList())
      assertEquals(listOf(TestSignal.Other), others.toList())
    }

  /**
   * The handler holds the first signal, so the buffer fills: the first signal is taken, 64 more
   * wait, and the next `post` suspends. Nothing is dropped, and every signal arrives in order
   * once the handler moves on.
   */
  @Test
  fun `a full buffer suspends post and loses no signal`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val received = CopyOnWriteArrayList<Int>()
      val release = CompletableDeferred<Unit>()
      val posted = AtomicInteger(0)
      val total = SIGNAL_BUFFER * 2
      lateinit var post: (Int, AtomicInteger) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "overflow") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> {
              if (it.n == 1) release.await()
              received += it.n
            }
            post = anchor(TestAnchor::postCounted)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }

      post(total, posted)
      waitUntil(conditionDescription = "buffer filled", timeoutMillis = 5_000) { posted.get() >= SIGNAL_BUFFER + 1 }
      Thread.sleep(200)
      drainUiThread()
      assertEquals(SIGNAL_BUFFER + 1, posted.get())
      assertEquals(emptyList<Int>(), received.toList())

      release.complete(Unit)
      waitUntil(conditionDescription = "every signal handled", timeoutMillis = 5_000) { received.size == total }
      drainUiThread()
      assertEquals((1..total).toList(), received.toList())
      assertEquals(total, posted.get())
    }

  @Test
  fun `a handler that times out does not stop later signals`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val completed = CopyOnWriteArrayList<Int>()
      val timedOut = CopyOnWriteArrayList<Int>()
      lateinit var post: (TestSignal, CompletableDeferred<Unit>) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "handler-timeout") {
          CountSubscribers(subscribers) {
            HandleSignal<TestSignal.Toast> {
              if (it.n == 1) {
                timedOut += it.n
                withTimeout(10) { awaitCancellation() }
              }
              completed += it.n
            }
            post = anchor(TestAnchor::postThenComplete)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }

      postAndAwait(post, TestSignal.Toast(1))
      waitUntil(conditionDescription = "first handler started", timeoutMillis = 5_000) { 1 in timedOut }
      postAndAwait(post, TestSignal.Toast(2))
      waitUntil(conditionDescription = "Toast(2) handled", timeoutMillis = 5_000) { 2 in completed }
      drainUiThread()
      assertEquals(listOf(2), completed.toList())
      assertEquals(1, subscribers.count)
      assertEquals(1, subscribers.total)
    }

  @Test
  fun `a new handler lambda is used without restarting collection`() =
    runComposeUiTest {
      val subscribers = SignalSubscribers()
      val received = CopyOnWriteArrayList<String>()
      var prefix by mutableStateOf("a")
      lateinit var post: (TestSignal, CompletableDeferred<Unit>) -> Unit
      setContent {
        RememberAnchor(scope = { testAnchor() }, customKey = "new-lambda") {
          CountSubscribers(subscribers) {
            val current = prefix
            HandleSignal<TestSignal.Toast> { received += "$current${it.n}" }
            post = anchor(TestAnchor::postThenComplete)
          }
        }
      }
      waitUntil(conditionDescription = "collector attached", timeoutMillis = 5_000) { subscribers.count == 1 }
      postAndAwait(post, TestSignal.Toast(1))
      waitUntil(conditionDescription = "Toast(1) handled", timeoutMillis = 5_000) { received.size == 1 }

      runOnUiThread { prefix = "b" }
      waitForIdle()
      postAndAwait(post, TestSignal.Toast(2))
      waitUntil(conditionDescription = "Toast(2) handled", timeoutMillis = 5_000) { received.size == 2 }
      drainUiThread()
      assertEquals(listOf("a1", "b2"), received.toList())
      assertEquals(1, subscribers.total)
    }
}
