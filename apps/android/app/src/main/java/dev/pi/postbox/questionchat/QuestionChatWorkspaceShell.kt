package dev.pi.postbox.questionchat

enum class QuestionChatWorkspaceTab {
    QUESTION,
    CHAT
}

const val SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS = 10_000L
const val SUGGESTED_OPTION_READY_TIMEOUT_MILLIS = 3_000L

enum class SuggestedOptionReviewPhase { WAITING, READY, TIMED_OUT }

data class QuestionChatSuggestedOptionReview(
    val key: QuestionChatBindingKey,
    val optionValue: String,
    val token: Long,
    val expiresAtElapsedMillis: Long,
    val phase: SuggestedOptionReviewPhase = SuggestedOptionReviewPhase.WAITING
)

data class QuestionChatWorkspaceShellState(
    val key: QuestionChatBindingKey? = null,
    val tabsVisible: Boolean = false,
    val selectedTab: QuestionChatWorkspaceTab = QuestionChatWorkspaceTab.QUESTION,
    val runtimeReady: Boolean = false,
    val questionFocusToken: Long = 0L,
    val suggestedOptionReview: QuestionChatSuggestedOptionReview? = null
)

class QuestionChatWorkspaceShell {
    // Never reuse a token, including when a key is released and later rebound.
    private var nextReviewToken = 0L
    var state: QuestionChatWorkspaceShellState = QuestionChatWorkspaceShellState()
        private set

    fun bind(key: QuestionChatBindingKey?) {
        if (state.key == key) return
        state = QuestionChatWorkspaceShellState(
            key = key,
            tabsVisible = key != null
        )
    }

    fun onRecoveredRuntimeDiscovered() {
        if (state.key == null) return
        state = state.copy(
            tabsVisible = true,
            selectedTab = QuestionChatWorkspaceTab.QUESTION,
            runtimeReady = true
        )
    }

    fun onActivatedRuntimeReady() {
        if (state.key == null) return
        state = state.copy(
            tabsVisible = true,
            selectedTab = QuestionChatWorkspaceTab.CHAT,
            runtimeReady = true,
            suggestedOptionReview = null
        )
    }

    fun selectTab(tab: QuestionChatWorkspaceTab) {
        if (!state.tabsVisible) return
        state = state.copy(
            selectedTab = tab,
            suggestedOptionReview = state.suggestedOptionReview.takeUnless { tab == QuestionChatWorkspaceTab.CHAT }
        )
    }

    fun reviewSuggestedOption(optionValue: String, nowMillis: Long, retry: Boolean = false) {
        val key = state.key ?: return
        val current = state.suggestedOptionReview
        // Repeated taps do not extend the deadline or queue multiple focus effects.
        if (!retry && current?.optionValue == optionValue && current.phase != SuggestedOptionReviewPhase.TIMED_OUT) {
            state = state.copy(selectedTab = QuestionChatWorkspaceTab.QUESTION)
            return
        }
        state = state.copy(
            selectedTab = QuestionChatWorkspaceTab.QUESTION,
            suggestedOptionReview = QuestionChatSuggestedOptionReview(
                key = key,
                optionValue = optionValue,
                token = ++nextReviewToken,
                expiresAtElapsedMillis = nowMillis + SUGGESTED_OPTION_REVIEW_TIMEOUT_MILLIS
            )
        )
    }

    fun reconcileSuggestedOption(optionValues: List<String>, nowMillis: Long) {
        val review = state.suggestedOptionReview ?: return
        if (review.phase != SuggestedOptionReviewPhase.WAITING) {
            if (review.phase == SuggestedOptionReviewPhase.READY) {
                state = state.copy(suggestedOptionReview = when {
                    // Removal cancels outright; unclaimed focus intent otherwise has its own short bound.
                    review.optionValue !in optionValues -> null
                    nowMillis >= review.expiresAtElapsedMillis -> review.copy(phase = SuggestedOptionReviewPhase.TIMED_OUT)
                    else -> review
                })
            }
            return
        }
        val phase = when {
            nowMillis >= review.expiresAtElapsedMillis -> SuggestedOptionReviewPhase.TIMED_OUT
            review.optionValue in optionValues -> SuggestedOptionReviewPhase.READY
            else -> return
        }
        state = state.copy(suggestedOptionReview = review.copy(
            phase = phase,
            expiresAtElapsedMillis = if (phase == SuggestedOptionReviewPhase.READY)
                nowMillis + SUGGESTED_OPTION_READY_TIMEOUT_MILLIS else review.expiresAtElapsedMillis
        ))
    }

    fun cancelSuggestedOptionReview() {
        state = state.copy(suggestedOptionReview = null)
    }

    fun consumeSuggestedOption(review: QuestionChatSuggestedOptionReview, nowMillis: Long): Boolean {
        if (review.phase != SuggestedOptionReviewPhase.READY || state.key != review.key ||
            state.suggestedOptionReview != review) return false
        if (nowMillis >= review.expiresAtElapsedMillis) {
            state = state.copy(suggestedOptionReview = review.copy(phase = SuggestedOptionReviewPhase.TIMED_OUT))
            return false
        }
        state = state.copy(suggestedOptionReview = null)
        return true
    }

    fun handleBack(): Boolean {
        if (!state.tabsVisible || state.selectedTab != QuestionChatWorkspaceTab.CHAT) return false
        state = state.copy(
            selectedTab = QuestionChatWorkspaceTab.QUESTION,
            questionFocusToken = state.questionFocusToken + 1
        )
        return true
    }
}
