package dev.kioba.anchor.internal

import dev.kioba.anchor.Anchor
import dev.kioba.anchor.DomainDefectException
import dev.kioba.anchor.Effect
import dev.kioba.anchor.ErrorScope
import dev.kioba.anchor.RaisedException
import dev.kioba.anchor.ViewState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlin.coroutines.cancellation.CancellationException

public suspend inline fun <R, S, Err> catchDomainError(
  anchor: Anchor<R, S, Err>,
  noinline onDomainError: (suspend ErrorScope<R, S>.(Err) -> Unit)?,
  block: () -> Unit,
) where R : Effect, S : ViewState, Err : Any {
  try {
    block()
  } catch (e: RaisedException) {
    @Suppress("UNCHECKED_CAST")
    val error = e.error as Err
    onDomainError?.invoke(anchor, error) ?: throw e
  }
}

public suspend inline fun <R, S, Err> catchDefects(
  anchor: Anchor<R, S, Err>,
  noinline defect: (suspend ErrorScope<R, S>.(Throwable) -> Unit)?,
  block: () -> Unit,
) where R : Effect, S : ViewState, Err : Any {
  try {
    block()
  } catch (e: Throwable) {
    if (!e.isRoutableDefect()) throw e
    defect?.invoke(anchor, e) ?: throw e
  }
}

/**
 * Whether [catchDefects] may hand this to `defect`. A [CancellationException]
 * caught while the running coroutine is still active does not come from
 * cancelling it (a `withTimeout` expiry, awaiting a `Deferred` cancelled
 * elsewhere), so it is a failure like any other. The coroutine's own
 * cancellation and a [RaisedException] never are.
 */
@PublishedApi
internal suspend fun Throwable.isRoutableDefect(): Boolean =
  when (this) {
    is RaisedException -> false
    is CancellationException -> currentCoroutineContext().isActive
    else -> isNonFatal()
  }

/**
 * Runs [block] behind the anchor's error boundary.
 *
 * A domain error goes to [onDomainError]. With no [onDomainError] but a
 * [defect], it is escalated to [defect] as a [DomainDefectException], exactly
 * what `orDie(error)` delivers. Any other routable failure, including a
 * cancellation that does not come from cancelling this coroutine, goes to
 * [defect]. What no handler takes is rethrown: a domain error with neither
 * handler stops the caller silently, since it is a [CancellationException].
 * A handler that throws is not invoked again with its own exception.
 */
public suspend inline fun <R, S, Err> safeExecute(
  anchor: Anchor<R, S, Err>,
  noinline onDomainError: (suspend ErrorScope<R, S>.(Err) -> Unit)?,
  noinline defect: (suspend ErrorScope<R, S>.(Throwable) -> Unit)?,
  block: () -> Unit,
) where R : Effect, S : ViewState, Err : Any {
  catchDefects(anchor, defect) {
    catchDomainError(anchor, onDomainError ?: if (defect != null) escalateToDefect() else null) {
      block()
    }
  }
}

/** A domain error handler that escalates the error to `defect` the way `orDie(error)` does. */
@PublishedApi
internal fun <R, S, Err> escalateToDefect(): suspend ErrorScope<R, S>.(Err) -> Unit
  where R : Effect, S : ViewState, Err : Any =
  { error -> throw DomainDefectException(error) }
