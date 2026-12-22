package dev.kioba.anchor.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisallowComposableCalls
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.kioba.anchor.Signal
import dev.kioba.anchor.SignalProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.coroutines.cancellation.CancellationException

/**
 * The signals of the current Anchor, filtered per collector so each [HandleSignal] claims only the held signals of
 * its own type.
 */
@PublishedApi
internal fun interface SignalSource {
  fun signalsMatching(
    accepts: (Signal) -> Boolean,
  ): Flow<SignalProvider>
}

/**
 * CompositionLocal providing the [SignalSource] of the current Anchor.
 */
@PublishedApi
internal val LocalSignals: ProvidableCompositionLocal<SignalSource> =
  staticCompositionLocalOf { SignalSource { emptyFlow() } }

/**
 * Handles one-time [Signal]s emitted by an Anchor.
 *
 * Collects the signal stream of the enclosing [RememberAnchor] and calls [block] for every signal of
 * type [T]. Signals of other types are skipped.
 *
 * Delivery:
 * - Every signal of type [T] is handled, in the order it was posted. A burst of signals is not conflated to the
 *   latest one.
 * - Signals are handled one at a time. While [block] suspends (for example on `showSnackbar`), later signals
 *   wait in the Anchor's signal buffer instead of cancelling it. The buffer holds 64 signals; once it is full,
 *   `post` suspends until the handler catches up.
 * - A signal posted while a [HandleSignal] for its type is collecting reaches every collecting handler that
 *   accepts it, so two handlers for the same type both run. The buffer is shared: the slowest handler of the
 *   Anchor decides when `post` suspends.
 * - A signal posted while no collector accepts it is held, up to 64 signals with the oldest dropped first, and
 *   is delivered once to the first [HandleSignal] for its type that starts collecting. This covers signals
 *   posted from `init` before the first composition collects, while the lifecycle is below STARTED, and during
 *   a configuration change. A handler for another type leaves it held. Delivered signals are never replayed.
 * - Collection runs while the [LocalLifecycleOwner]'s lifecycle is at least [Lifecycle.State.STARTED]. When it
 *   falls below STARTED, collection stops, and a [block] that is still running is cancelled and not run again.
 *   Signals already on their way to the stopped collection are lost: the one being handled, live signals waiting
 *   in its buffer, and one posted just as it stops. Held signals it had not reached yet stay held. Collection
 *   starts again when the lifecycle is back at STARTED. It also stops when [HandleSignal] leaves the composition.
 * - The latest [block] is used for every signal. Passing a new lambda does not restart collection.
 * - A [CancellationException] that [block] throws on its own, for example a timeout from `withTimeout`, ends the
 *   handling of that signal only. Later signals are still handled.
 * - Held signals live in the Anchor's memory, so they survive a configuration change but not process death.
 *   Model outcomes that must survive process death in state.
 *
 * @param T The type of [Signal] to handle.
 * @param block The suspend function to execute when a signal of type [T] is received.
 *
 * Example:
 * ```kotlin
 * HandleSignal<CounterSignal.ShowError> { signal ->
 *   snackbarHostState.showSnackbar(signal.message)
 * }
 * ```
 */
@Suppress("ModifierRequired")
@Composable
public inline fun <reified T : Signal> HandleSignal(
  noinline block: @DisallowComposableCalls suspend (T) -> Unit,
) {
  val source = LocalSignals.current
  val update = rememberUpdatedState(block)
  val lifecycleOwner = LocalLifecycleOwner.current
  LaunchedEffect(source, lifecycleOwner) {
    lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
      source.signalsMatching { it is T }.collect { provider ->
        val signal = provider.provide()
        if (signal is T) {
          try {
            update.value(signal)
          } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
          }
        }
      }
    }
  }
}
