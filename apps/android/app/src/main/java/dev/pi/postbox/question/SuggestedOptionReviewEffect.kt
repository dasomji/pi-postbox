package dev.pi.postbox.question

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A user-interrupted scroll consumes the intent without fighting their gesture. */
internal suspend fun handleSuggestedOptionReview(
    scrollIntoView: suspend () -> Unit,
    consume: () -> Boolean,
    focus: () -> Unit
) {
    try {
        scrollIntoView()
    } catch (cancelled: CancellationException) {
        // Effect disposal/key replacement cancels the coroutine; scroll arbitration
        // can cancel just bringIntoView while leaving the effect active.
        currentCoroutineContext().ensureActive()
        consume()
        return
    }
    currentCoroutineContext().ensureActive()
    // Revalidate with the live owner after the suspension, including READY expiry.
    if (consume()) focus()
}
