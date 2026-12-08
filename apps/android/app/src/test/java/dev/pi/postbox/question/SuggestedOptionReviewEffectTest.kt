package dev.pi.postbox.question

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestedOptionReviewEffectTest {
    @Test
    fun userInterruptedScrollConsumesIntentWithoutStealingFocus() = runTest {
        var claims = 0
        var focus = 0
        handleSuggestedOptionReview(
            scrollIntoView = { throw CancellationException("User scroll superseded bringIntoView") },
            consume = { claims++; true }, focus = { focus++ }
        )
        assertEquals(1, claims)
        assertEquals(0, focus)
    }

    @Test
    fun disposedEffectDoesNotClaimOrFocusAfterScrollCancellation() = runTest {
        var claims = 0
        var focus = 0
        val scrolling = CompletableDeferred<Unit>()
        val effect = launch(start = CoroutineStart.UNDISPATCHED) {
            handleSuggestedOptionReview(
                scrollIntoView = { scrolling.await() },
                consume = { claims++; true }, focus = { focus++ }
            )
        }
        effect.cancel()
        effect.join()
        assertTrue(effect.isCancelled)
        assertEquals(0, claims)
        assertEquals(0, focus)
    }

    @Test
    fun scrollingCompletionStillRequiresLiveClaimBeforeFocus() = runTest {
        val actions = mutableListOf<String>()
        handleSuggestedOptionReview(
            scrollIntoView = { actions += "scroll" },
            consume = { actions += "claim"; false }, focus = { actions += "focus" }
        )
        assertEquals(listOf("scroll", "claim"), actions)
        actions.clear()
        handleSuggestedOptionReview(
            scrollIntoView = { actions += "scroll" },
            consume = { actions += "claim"; true }, focus = { actions += "focus" }
        )
        assertEquals(listOf("scroll", "claim", "focus"), actions)
    }
}
