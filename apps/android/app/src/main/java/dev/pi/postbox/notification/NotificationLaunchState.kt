package dev.pi.postbox.notification

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Pending navigation is saved explicitly, including null after consumption.
 * The Activity's original Intent can outlive many recreations; only a new Intent
 * may introduce another navigation request after the first one was consumed.
 */
class NotificationLaunchState(intent: Intent, savedInstanceState: Bundle?) {
    var questionRequestId by mutableStateOf(
        if (savedInstanceState != null) savedInstanceState.getString(QUESTION_KEY) else intent.postboxNotificationRequestId()
    )
        private set
    var mismatchKey by mutableStateOf(
        if (savedInstanceState != null) savedInstanceState.getString(MISMATCH_KEY)
        else intent.getStringExtra(AndroidPendingQuestionNotifier.EXTRA_MISMATCH_KEY)
    )
        private set

    fun onNewIntent(intent: Intent) {
        questionRequestId = intent.postboxNotificationRequestId()
        mismatchKey = intent.getStringExtra(AndroidPendingQuestionNotifier.EXTRA_MISMATCH_KEY)
    }
    fun consumeQuestion() { questionRequestId = null }
    fun dismissMismatch() { mismatchKey = null }
    fun save(outState: Bundle) {
        outState.putString(QUESTION_KEY, questionRequestId)
        outState.putString(MISMATCH_KEY, mismatchKey)
    }

    private companion object {
        const val QUESTION_KEY = "postbox.pendingQuestionNavigation"
        const val MISMATCH_KEY = "postbox.pendingMismatchNavigation"
    }
}
