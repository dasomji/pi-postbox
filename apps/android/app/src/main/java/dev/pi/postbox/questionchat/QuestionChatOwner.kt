package dev.pi.postbox.questionchat

import android.os.SystemClock
import dev.pi.postbox.protocol.PostboxProtocolMismatchException
import dev.pi.postbox.protocol.ProtocolMismatch
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

private val questionChatStarterPrompts = mapOf(
    QuestionChatStarter.ELABORATE to "Explain the asking agent's language and intent in this question.",
    QuestionChatStarter.PRO_CONS to "Compare the relevant trade-offs of this decision at my current level.",
    QuestionChatStarter.TEACH_ME to "Teach me the minimum foundational concepts I need to understand this question."
)

private val defaultQuestionChatMarkdownParserDispatcher: CoroutineDispatcher =
    Dispatchers.Default.limitedParallelism(1)

data class QuestionChatBindingKey(
    val normalizedServerUrl: String,
    val requestId: String
)

enum class QuestionChatStarter {
    ELABORATE,
    PRO_CONS,
    TEACH_ME
}

sealed interface QuestionChatIntent {
    data class SetForeground(val foreground: Boolean) : QuestionChatIntent
    data object ActivateExact : QuestionChatIntent
    data object Retry : QuestionChatIntent
    data object DiscardRetry : QuestionChatIntent
    data class DraftChanged(val text: String) : QuestionChatIntent
    data object SendDraft : QuestionChatIntent
    data class SendStarter(val starter: QuestionChatStarter) : QuestionChatIntent
    data object Stop : QuestionChatIntent
    data object QuestionBecameTerminal : QuestionChatIntent
}

enum class QuestionChatConnectionState {
    SYNCHRONIZING,
    ONLINE,
    OFFLINE,
    TERMINAL
}

sealed interface QuestionChatActivationUiState {
    data object Idle : QuestionChatActivationUiState
    data object Probing : QuestionChatActivationUiState
    data object ActivatingExact : QuestionChatActivationUiState
    data class Unavailable(val error: QuestionChatAvailabilityError) : QuestionChatActivationUiState
}

data class QuestionChatSessionUiState(
    val snapshot: QuestionChatSnapshot,
    val connection: QuestionChatConnectionState
)

enum class QuestionChatCommandKind { SEND, STEER, STOP }

internal const val QUESTION_CHAT_RETRY_LIFETIME_MS = 4 * 60_000L

enum class QuestionChatCommandPhase { IN_FLIGHT, RESYNCHRONIZING, RETRYABLE }

/** A single bounded RAM-only operation. Never include its payload in diagnostics. */
class QuestionChatPendingCommand(
    val clientCommandId: String,
    val message: String?, // null means Stop
    val phase: QuestionChatCommandPhase = QuestionChatCommandPhase.IN_FLIGHT,
    val firstDispatchMs: Long,
    val kind: QuestionChatCommandKind = if (message == null) QuestionChatCommandKind.STOP else QuestionChatCommandKind.SEND,
    val targetUserMessageCount: Int? = null
) {
    fun withPhase(phase: QuestionChatCommandPhase) = QuestionChatPendingCommand(clientCommandId, message, phase, firstDispatchMs, kind, targetUserMessageCount)
    override fun toString(): String = "QuestionChatPendingCommand(redacted)"
}

data class QuestionChatRenderedAssistantMessage(
    val sourceText: String,
    val rendered: SafeMarkdownRenderResult
)

data class QuestionChatOwnerState(
    val key: QuestionChatBindingKey? = null,
    val isForeground: Boolean = false,
    val knownStarted: Boolean = false,
    val activation: QuestionChatActivationUiState = QuestionChatActivationUiState.Idle,
    val session: QuestionChatSessionUiState? = null,
    val draftText: String = "",
    val pendingCommand: QuestionChatPendingCommand? = null,
    val lastAcceptedMode: QuestionChatSendMode? = null,
    val terminal: Boolean = false,
    val requiresExplicitStart: Boolean = false,
    val draftNeedsReview: Boolean = false,
    val actionUnavailable: QuestionChatAvailabilityError? = null,
    val actionMessage: String? = null,
    val composerFocusToken: Long = 0L,
    val renderedAssistantMessages: Map<String, QuestionChatRenderedAssistantMessage> = emptyMap()
) {
    override fun toString(): String = "QuestionChatOwnerState(redacted)"
}

open class QuestionChatOwner(
    private val httpClient: QuestionChatHttpClient,
    private val eventTransport: QuestionChatEventTransport,
    private val scope: CoroutineScope,
    private val onProtocolMismatch: (ProtocolMismatch) -> Unit = {},
    private val markdownParser: SafeMarkdownParser = SafeMarkdownParser(),
    private val markdownParserDispatcher: CoroutineDispatcher = defaultQuestionChatMarkdownParserDispatcher,
    private val newCommandId: () -> String = { UUID.randomUUID().toString() },
    private val reconnectDelaysMs: List<Long> = listOf(500, 1_000, 2_000, 4_000, 8_000),
    private val monotonicMillis: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {
    private val mutableState = MutableStateFlow(QuestionChatOwnerState())
    private val mutableIdle = MutableStateFlow(true)
    private val activeJobs = linkedSetOf<Job>()
    private val reducerLock = ReentrantLock()
    private var generation = 0L
    private var synchronizeAttempt = 0L
    private var synchronizeJob: Job? = null
    private var bootstrapJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectCount = 0
    private var bootstrapAttempt = 0L
    private var commandJob: Job? = null
    private var retryExpiryJob: Job? = null
    // Text only, bounded ordinary RAM; never retain an old command ID or runtime.
    private class ReleasedDraft(val text: String, val needsReview: Boolean) {
        override fun toString() = "ReleasedDraft(redacted)"
    }
    private class RestoredCommandDraft(val commandId: String, val text: String) {
        override fun toString() = "RestoredCommandDraft(redacted)"
    }
    private val releasedDrafts = linkedMapOf<QuestionChatBindingKey, ReleasedDraft>()
    private var restoredCommandDraft: RestoredCommandDraft? = null
    private var healthyStreamJob: Job? = null
    private var eventConnection: QuestionChatEventConnection? = null

    val state: StateFlow<QuestionChatOwnerState> = mutableState.asStateFlow()
    val idle: StateFlow<Boolean> = mutableIdle.asStateFlow()

    open fun bind(key: QuestionChatBindingKey?) = reduce {
        if (mutableState.value.key == key) return@reduce
        restorePendingDraft()
        mutableState.value.key?.let { oldKey ->
            if (!mutableState.value.terminal && mutableState.value.draftText.isNotEmpty()) {
                releasedDrafts[oldKey] = ReleasedDraft(mutableState.value.draftText, mutableState.value.draftNeedsReview)
                while (releasedDrafts.size > 8) releasedDrafts.remove(releasedDrafts.keys.first())
            }
        }
        val restoredDraft = releasedDrafts.remove(key)
        restoredCommandDraft = null
        val isForeground = mutableState.value.isForeground
        generation += 1
        cancelActiveWork()
        reconnectCount = 0
        mutableState.value = QuestionChatOwnerState(
            key = key,
            isForeground = isForeground,
            draftText = restoredDraft?.text.orEmpty(),
            draftNeedsReview = restoredDraft?.needsReview ?: false
        )
        if (key != null && isForeground) {
            startProbe(key, generation)
        }
    }

    open fun dispatch(intent: QuestionChatIntent) = reduce {
        when (intent) {
            is QuestionChatIntent.SetForeground -> {
                if (intent.foreground) expireRetryIfNeeded()
                val current = mutableState.value
                if (current.isForeground == intent.foreground) return@reduce
                mutableState.value = current.copy(isForeground = intent.foreground)
                val key = current.key ?: return@reduce
                if (current.terminal) return@reduce
                if (intent.foreground) {
                    reconnectCount = 0
                    if (current.knownStarted) startSynchronize(key, generation) else startProbe(key, generation)
                } else {
                    // A bounded dispatched command can finish through rotation/app switching.
                    // Fence and cancel only stream/bootstrap/parse/reconnect work.
                    synchronizeAttempt += 1
                    bootstrapAttempt += 1
                    cancelActiveWork(keepCommand = true)
                    mutableState.value = mutableState.value.copy(
                        activation = QuestionChatActivationUiState.Idle,
                        session = current.session?.copy(connection = QuestionChatConnectionState.OFFLINE)
                    )
                }
            }
            QuestionChatIntent.ActivateExact -> mutableState.value.key?.let { key ->
                if (!canWork() || (mutableState.value.knownStarted && !mutableState.value.requiresExplicitStart) ||
                    mutableState.value.activation == QuestionChatActivationUiState.ActivatingExact) return@let
                generation += 1
                restorePendingDraft()
                cancelActiveWork()
                mutableState.value = mutableState.value.copy(pendingCommand = null)
                startExactActivation(key, generation)
            }
            QuestionChatIntent.Retry -> mutableState.value.key?.let { key ->
                if (!canWork()) return@let
                if (expireRetryIfNeeded()) return@let
                val command = mutableState.value.pendingCommand
                if (command?.phase == QuestionChatCommandPhase.IN_FLIGHT) return@let
                if (command?.phase == QuestionChatCommandPhase.RETRYABLE &&
                    mutableState.value.session?.connection == QuestionChatConnectionState.ONLINE) {
                    dispatchCommand(key, generation, command.withPhase(QuestionChatCommandPhase.IN_FLIGHT))
                } else {
                    reconnectCount = 0
                    if (mutableState.value.requiresExplicitStart) return@let
                    if (mutableState.value.knownStarted) startSynchronize(key, generation)
                    else if (bootstrapJob?.isActive != true) startProbe(key, generation)
                }
            }
            QuestionChatIntent.DiscardRetry -> {
                if (mutableState.value.pendingCommand?.phase != QuestionChatCommandPhase.IN_FLIGHT) discardPendingCommand()
            }
            is QuestionChatIntent.DraftChanged -> if (!mutableState.value.terminal) {
                mutableState.value = mutableState.value.copy(draftText = intent.text.take(maxOf(8_000, mutableState.value.draftText.length)))
            }
            QuestionChatIntent.SendDraft -> mutableState.value.key?.let { startSend(it, generation, mutableState.value.draftText.trim()) }
            is QuestionChatIntent.SendStarter -> mutableState.value.key?.let { startSend(it, generation, questionChatStarterPrompts.getValue(intent.starter)) }
            QuestionChatIntent.Stop -> mutableState.value.key?.let { startStop(it, generation) }
            QuestionChatIntent.QuestionBecameTerminal -> becomeTerminal()
        }
    }

    override open fun close() = reduce {
        generation += 1
        cancelActiveWork()
        releasedDrafts.clear()
        restoredCommandDraft = null
        mutableState.value = QuestionChatOwnerState()
    }

    private fun startProbe(key: QuestionChatBindingKey, expectedGeneration: Long) {
        if (!canWork()) return
        val attempt = ++bootstrapAttempt
        mutableState.value = mutableState.value.copy(
            activation = QuestionChatActivationUiState.Probing,
            actionUnavailable = null,
            actionMessage = null
        )
        bootstrapJob = launchTracked {
            try {
                when (val result = httpClient.probeSnapshot(key.requestId)) {
                    is QuestionChatProbeResult.NotStarted -> reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                        mutableState.value = mutableState.value.copy(
                            knownStarted = false,
                            activation = QuestionChatActivationUiState.Idle,
                            session = null
                        )
                    }
                    is QuestionChatProbeResult.Unavailable -> reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                        if (isTerminalError(result.error)) { becomeTerminal(result.error); return@reduceIfCurrentBootstrap }
                        mutableState.value = mutableState.value.copy(
                            knownStarted = false,
                            activation = QuestionChatActivationUiState.Unavailable(result.error),
                            session = null
                        )
                    }
                    is QuestionChatProbeResult.Ready -> reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                        require(result.snapshot.requestId == key.requestId) { "Wrong Question Chat snapshot" }
                        mutableState.value = mutableState.value.copy(
                            knownStarted = true,
                            activation = QuestionChatActivationUiState.Idle,
                            session = QuestionChatSessionUiState(result.snapshot, QuestionChatConnectionState.SYNCHRONIZING)
                        )
                        scheduleRenderedAssistantMessageParses(key, expectedGeneration, result.snapshot)
                        scheduleSynchronize(key, expectedGeneration)
                    }
                }
            } catch (_: CancellationException) {
                return@launchTracked
            } catch (error: Exception) {
                reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                    if (error is PostboxProtocolMismatchException) { blockProtocol(error.mismatch); return@reduceIfCurrentBootstrap }
                    mutableState.value = mutableState.value.copy(
                        activation = QuestionChatActivationUiState.Unavailable(runtimeFailure())
                    )
                }
            }
        }
    }

    private fun startExactActivation(key: QuestionChatBindingKey, expectedGeneration: Long) {
        val attempt = ++bootstrapAttempt
        mutableState.value = mutableState.value.copy(
            activation = QuestionChatActivationUiState.ActivatingExact,
            actionUnavailable = null,
            actionMessage = null
        )
        bootstrapJob = launchTracked {
            try {
                when (val result = httpClient.activateExact(key.requestId)) {
                    is QuestionChatActivationResult.Ready -> reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                        require(result.snapshot.requestId == key.requestId) { "Wrong Question Chat snapshot" }
                        mutableState.value = mutableState.value.copy(
                            knownStarted = true,
                            requiresExplicitStart = false,
                            activation = QuestionChatActivationUiState.Idle,
                            session = QuestionChatSessionUiState(result.snapshot, QuestionChatConnectionState.SYNCHRONIZING)
                        )
                        scheduleRenderedAssistantMessageParses(key, expectedGeneration, result.snapshot)
                        scheduleSynchronize(key, expectedGeneration)
                    }
                    is QuestionChatActivationResult.Unavailable -> reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                        if (isTerminalError(result.error)) { becomeTerminal(result.error); return@reduceIfCurrentBootstrap }
                        mutableState.value = mutableState.value.copy(
                            activation = QuestionChatActivationUiState.Unavailable(result.error)
                        )
                    }
                }
            } catch (_: CancellationException) {
                return@launchTracked
            } catch (error: Exception) {
                reduceIfCurrentBootstrap(key, expectedGeneration, attempt) {
                    if (error is PostboxProtocolMismatchException) { blockProtocol(error.mismatch); return@reduceIfCurrentBootstrap }
                    mutableState.value = mutableState.value.copy(
                        activation = QuestionChatActivationUiState.Unavailable(runtimeFailure())
                    )
                }
            }
        }
    }

    private fun scheduleSynchronize(key: QuestionChatBindingKey, expectedGeneration: Long) = reduce {
        if (isCurrent(key, expectedGeneration)) {
            startSynchronize(key, expectedGeneration)
        }
    }

    private fun startSynchronize(key: QuestionChatBindingKey, expectedGeneration: Long) {
        if (!canWork()) return
        if (mutableState.value.requiresExplicitStart) return
        reconnectJob?.cancel()
        reconnectJob = null
        healthyStreamJob?.cancel()
        healthyStreamJob = null
        synchronizeAttempt += 1 // Invalidate callbacks before cancellation/close.
        synchronizeJob?.cancel()
        synchronizeJob = null
        eventConnection?.close()
        eventConnection = null
        val attemptId = synchronizeAttempt
        mutableState.value = mutableState.value.copy(
            knownStarted = true,
            activation = QuestionChatActivationUiState.Idle,
            actionUnavailable = null,
            pendingCommand = mutableState.value.pendingCommand?.let {
                if (it.phase == QuestionChatCommandPhase.IN_FLIGHT) it else it.withPhase(QuestionChatCommandPhase.RESYNCHRONIZING)
            },
            session = mutableState.value.session?.copy(connection = QuestionChatConnectionState.SYNCHRONIZING)
        )
        val buffered = BufferedSynchronization()
        val connection = eventTransport.open(key.requestId) { fact ->
            reduce {
                handleTransportFact(key, expectedGeneration, attemptId, buffered, fact)
            }
        }
        eventConnection = connection
        synchronizeJob = launchTracked {
            try {
                withTimeout(10_000) { connection.ready.await() }
                if (!isCurrentSynchronizeAttempt(key, expectedGeneration, attemptId)) return@launchTracked
                when (val result = withTimeout(15_000) { httpClient.fetchSnapshot(key.requestId) }) {
                    is QuestionChatSnapshotResult.Unavailable -> reduceIfCurrentSynchronizeAttempt(key, expectedGeneration, attemptId) {
                        handleSnapshotUnavailable(key, expectedGeneration, result.error)
                    }
                    is QuestionChatSnapshotResult.Ready -> reduceIfCurrentSynchronizeAttempt(key, expectedGeneration, attemptId) {
                        if (result.snapshot.requestId != key.requestId) {
                            scheduleReconnect(key, expectedGeneration)
                            return@reduceIfCurrentSynchronizeAttempt
                        }
                        val applied = applyBufferedSnapshot(result.snapshot, buffered.events)
                        buffered.synchronized = true
                        buffered.events.clear()
                        val synchronizedSession = QuestionChatSessionUiState(
                            snapshot = applied.snapshot,
                            connection = when {
                                applied.requiresResync -> QuestionChatConnectionState.SYNCHRONIZING
                                applied.connection == QuestionChatConnectionState.OFFLINE -> QuestionChatConnectionState.OFFLINE
                                else -> QuestionChatConnectionState.ONLINE
                            }
                        )
                        // delay() is based on uptime; recheck the sleep-aware clock
                        // before exposing a retry after a long device suspension.
                        expireRetryIfNeeded()
                        mutableState.value = mutableState.value.copy(
                            session = synchronizedSession,
                            pendingCommand = mutableState.value.pendingCommand?.let {
                                if (it.phase != QuestionChatCommandPhase.IN_FLIGHT && synchronizedSession.connection == QuestionChatConnectionState.ONLINE)
                                    it.withPhase(QuestionChatCommandPhase.RETRYABLE) else it
                            }
                        )
                        if (synchronizedSession.connection == QuestionChatConnectionState.ONLINE) {
                            if (mutableState.value.pendingCommand?.phase == QuestionChatCommandPhase.RETRYABLE)
                                mutableState.value = mutableState.value.copy(actionMessage = "Command outcome unknown. Retry or Discard.")
                            healthyStreamJob?.cancel()
                            healthyStreamJob = launchTracked {
                                delay(HEALTHY_STREAM_RESET_MS)
                                reduceIfCurrentSynchronizeAttempt(key, expectedGeneration, attemptId) {
                                    if (mutableState.value.session?.connection == QuestionChatConnectionState.ONLINE) reconnectCount = 0
                                }
                            }
                            clearFinishedStop()
                            clearConfirmedRestoredDraft(applied.snapshot)
                        }
                        scheduleRenderedAssistantMessageParses(key, expectedGeneration, applied.snapshot)
                        if (applied.requiresResync) {
                            scheduleReconnect(key, expectedGeneration)
                        } else if (synchronizedSession.connection == QuestionChatConnectionState.OFFLINE) {
                            scheduleReconnect(key, expectedGeneration)
                        }
                    }
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                reduceIfCurrentSynchronizeAttempt(key, expectedGeneration, attemptId) { scheduleReconnect(key, expectedGeneration) }
            } catch (_: CancellationException) {
                return@launchTracked
            } catch (error: Exception) {
                reduceIfCurrentSynchronizeAttempt(key, expectedGeneration, attemptId) {
                    if (error is PostboxProtocolMismatchException) { blockProtocol(error.mismatch); return@reduceIfCurrentSynchronizeAttempt }
                    if (error is QuestionChatUnavailableException) {
                        handleSnapshotUnavailable(key, expectedGeneration, error.error)
                        return@reduceIfCurrentSynchronizeAttempt
                    }
                    scheduleReconnect(key, expectedGeneration)
                }
            }
        }
    }

    private fun handleTransportFact(
        key: QuestionChatBindingKey,
        expectedGeneration: Long,
        attemptId: Long,
        buffered: BufferedSynchronization,
        fact: QuestionChatEventTransportFact
    ) {
        if (!isCurrentSynchronizeAttempt(key, expectedGeneration, attemptId)) return
        val buffering = !buffered.synchronized
        when (fact) {
            QuestionChatEventTransportFact.Open -> Unit
            QuestionChatEventTransportFact.EndOfStream -> scheduleReconnect(key, expectedGeneration)
            is QuestionChatEventTransportFact.Failure -> {
                if (fact.throwable is PostboxProtocolMismatchException) {
                    blockProtocol(fact.throwable.mismatch)
                } else if (fact.throwable is QuestionChatUnavailableException) {
                    handleSnapshotUnavailable(key, expectedGeneration, fact.throwable.error)
                } else scheduleReconnect(key, expectedGeneration)
            }
            is QuestionChatEventTransportFact.Stale -> scheduleReconnect(key, expectedGeneration)
            is QuestionChatEventTransportFact.IncompatibleProtocol -> {
                blockProtocol(fact.mismatch)
            }
            is QuestionChatEventTransportFact.Event -> {
                if (fact.event.requestId != key.requestId || (fact.event is QuestionChatStreamEvent.Event && fact.event.payload.requestId != key.requestId)) {
                    scheduleReconnect(key, expectedGeneration)
                } else if (buffering) {
                    if (buffered.events.size >= 64) {
                        buffered.events.clear()
                        scheduleReconnect(key, expectedGeneration)
                    } else buffered.events += fact.event
                } else {
                    applyLiveEvent(key, expectedGeneration, fact.event)
                }
            }
        }
    }

    private fun canWork() = mutableState.value.isForeground && !mutableState.value.terminal

    private fun isTerminalError(error: QuestionChatAvailabilityError) = error.code in setOf(
        QuestionChatAvailabilityCode.REQUEST_NOT_PENDING, QuestionChatAvailabilityCode.REQUEST_MISSING,
        QuestionChatAvailabilityCode.WRONG_OWNER
    )

    private fun becomeTerminal(error: QuestionChatAvailabilityError? = null) {
        generation += 1
        cancelActiveWork()
        mutableState.value = mutableState.value.copy(
            terminal = true,
            activation = QuestionChatActivationUiState.Idle,
            pendingCommand = null,
            draftText = "",
            actionUnavailable = error,
            actionMessage = error?.message,
            session = mutableState.value.session?.copy(connection = QuestionChatConnectionState.TERMINAL)
        )
    }

    private fun blockProtocol(mismatch: ProtocolMismatch) {
        generation += 1
        cancelActiveWork()
        mutableState.value = QuestionChatOwnerState(key = mutableState.value.key, terminal = true,
            isForeground = mutableState.value.isForeground)
        onProtocolMismatch(mismatch)
    }

    private fun handleSnapshotUnavailable(key: QuestionChatBindingKey, expectedGeneration: Long, error: QuestionChatAvailabilityError) {
        if (isTerminalError(error)) becomeTerminal(error) else {
            if (error.code == QuestionChatAvailabilityCode.CHAT_NOT_STARTED) {
                synchronizeAttempt += 1
                synchronizeJob?.cancel()
                eventConnection?.close()
                eventConnection = null
                discardPendingCommand()
                mutableState.value = mutableState.value.copy(
                    requiresExplicitStart = true,
                    activation = QuestionChatActivationUiState.Unavailable(error),
                    session = mutableState.value.session?.copy(connection = QuestionChatConnectionState.OFFLINE)
                )
                return
            }
            mutableState.value = mutableState.value.copy(activation = QuestionChatActivationUiState.Unavailable(error))
            scheduleReconnect(key, expectedGeneration)
        }
    }

    private fun scheduleReconnect(key: QuestionChatBindingKey, expectedGeneration: Long) {
        if (!isCurrent(key, expectedGeneration) || !canWork() || reconnectJob?.isActive == true) return
        healthyStreamJob?.cancel()
        healthyStreamJob = null
        synchronizeAttempt += 1 // Fence callbacks before closing the old stream or call.
        synchronizeJob?.cancel()
        eventConnection?.close()
        eventConnection = null
        mutableState.value = mutableState.value.copy(
            session = mutableState.value.session?.copy(connection = QuestionChatConnectionState.OFFLINE),
            pendingCommand = mutableState.value.pendingCommand?.let {
                if (it.phase == QuestionChatCommandPhase.RETRYABLE) it.withPhase(QuestionChatCommandPhase.RESYNCHRONIZING) else it
            }
        )
        if (reconnectCount >= reconnectDelaysMs.size) return
        val waitMs = reconnectDelaysMs[reconnectCount++].coerceIn(1, 30_000)
        reconnectJob = launchTracked {
            delay(waitMs)
            reduceIfCurrent(key, expectedGeneration) {
                reconnectJob = null
                startSynchronize(key, expectedGeneration)
            }
        }
    }

    private fun startSend(key: QuestionChatBindingKey, expectedGeneration: Long, message: String) {
        val current = mutableState.value
        val session = current.session ?: return
        if (message.length > 8_000) {
            mutableState.value = current.copy(actionMessage = "Split this draft into messages of at most 8,000 characters before sending.")
            return
        }
        if (!canWork() || message.isBlank() ||
            session.connection != QuestionChatConnectionState.ONLINE || current.pendingCommand != null ||
            session.snapshot.state == QuestionChatState.STOPPING) return
        dispatchCommand(key, expectedGeneration, QuestionChatPendingCommand(newCommandId(), message,
            firstDispatchMs = monotonicMillis(),
            kind = if (session.snapshot.state == QuestionChatState.GENERATING) QuestionChatCommandKind.STEER else QuestionChatCommandKind.SEND))
    }

    private fun startStop(key: QuestionChatBindingKey, expectedGeneration: Long) {
        val current = mutableState.value
        val session = current.session ?: return
        if (!canWork() || session.connection != QuestionChatConnectionState.ONLINE ||
            (current.pendingCommand != null && current.pendingCommand.message == null) ||
            session.snapshot.state != QuestionChatState.GENERATING) return
        // Stop of the authoritative turn takes priority over an uncertain Send/Steer.
        discardPendingCommand()
        dispatchCommand(key, expectedGeneration, QuestionChatPendingCommand(newCommandId(), null,
            firstDispatchMs = monotonicMillis(), targetUserMessageCount = userMessageCount(session.snapshot)))
    }

    private fun dispatchCommand(key: QuestionChatBindingKey, expectedGeneration: Long, command: QuestionChatPendingCommand) {
        mutableState.value = mutableState.value.copy(pendingCommand = command, actionUnavailable = null, actionMessage = null)
        scheduleRetryExpiry(key, expectedGeneration, command)
        commandJob = launchTracked {
            try {
                val response = withTimeout(70_000) {
                    if (command.message == null) httpClient.stop(key.requestId, command.clientCommandId)
                    else httpClient.sendMessage(key.requestId, command.clientCommandId, command.message)
                }
                reduceIfCurrent(key, expectedGeneration) {
                    if (mutableState.value.pendingCommand !== command) return@reduceIfCurrent
                    when (response) {
                        is QuestionChatCommandResult.Accepted -> {
                            val id = when (val ack = response.response) {
                                is QuestionChatSendResponse -> ack.clientCommandId
                                is QuestionChatStopResponse -> ack.clientCommandId
                                else -> null
                            }
                            if (id != command.clientCommandId) {
                                discardPendingCommand()
                                mutableState.value = mutableState.value.copy(actionMessage = "Unmatched acknowledgement. Check the synchronized transcript before sending again.")
                                if (canWork()) startSynchronize(key, expectedGeneration)
                                return@reduceIfCurrent
                            }
                            val mode = (response.response as? QuestionChatSendResponse)?.mode
                            retryExpiryJob?.cancel()
                            mutableState.value = mutableState.value.copy(
                                pendingCommand = null,
                                lastAcceptedMode = mode,
                                draftNeedsReview = if (command.message != null && mutableState.value.draftText.trim() == command.message) false else mutableState.value.draftNeedsReview,
                                draftText = if (mutableState.value.draftText.trim() == command.message) "" else mutableState.value.draftText,
                                actionMessage = when (mode) {
                                    QuestionChatSendMode.TURN -> "Turn accepted."
                                    QuestionChatSendMode.STEER -> "Steer accepted."
                                    null -> if (command.message == null) "Stop accepted." else "Message accepted."
                                },
                                composerFocusToken = mutableState.value.composerFocusToken + 1
                            )
                        }
                        is QuestionChatCommandResult.Unavailable -> {
                            if (isTerminalError(response.error)) becomeTerminal(response.error)
                            else if (response.error.code in setOf(QuestionChatAvailabilityCode.COMMAND_TIMEOUT,
                                    QuestionChatAvailabilityCode.EXTENSION_OFFLINE)) {
                                ambiguousCommand(key, expectedGeneration, command)
                            } else {
                                discardPendingCommand()
                                mutableState.value = mutableState.value.copy(
                                    actionUnavailable = response.error, actionMessage = response.error.message)
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                reduceIfCurrent(key, expectedGeneration) {
                    if (error is PostboxProtocolMismatchException) blockProtocol(error.mismatch)
                    else if (mutableState.value.pendingCommand === command) ambiguousCommand(key, expectedGeneration, command)
                }
            }
        }
    }

    private fun ambiguousCommand(key: QuestionChatBindingKey, expectedGeneration: Long, command: QuestionChatPendingCommand) {
        mutableState.value = mutableState.value.copy(
            pendingCommand = command.withPhase(QuestionChatCommandPhase.RESYNCHRONIZING),
            // Do not keep a second retry copy in the composer.
            draftText = if (mutableState.value.draftText.trim() == command.message) "" else mutableState.value.draftText,
            actionUnavailable = null, actionMessage = AMBIGUOUS_MESSAGE
        )
        if (canWork()) startSynchronize(key, expectedGeneration)
        clearFinishedStop()
    }

    private fun restorePendingDraft() {
        val command = mutableState.value.pendingCommand ?: return
        val text = command.message ?: return
        val draft = mutableState.value.draftText
        val restored = when {
            draft.isBlank() || draft == text -> text
            draft.endsWith("\n\n$text") -> draft
            else -> "$draft\n\n$text".take(16_002)
        }
        restoredCommandDraft = RestoredCommandDraft(command.clientCommandId, text)
        mutableState.value = mutableState.value.copy(draftText = restored, draftNeedsReview = true)
    }

    private fun discardPendingCommand() {
        restorePendingDraft()
        // Clear identity before cancellation so the old ACK/failure cannot act on a successor.
        mutableState.value = mutableState.value.copy(pendingCommand = null, actionMessage = null, actionUnavailable = null)
        commandJob?.cancel()
        commandJob = null
        retryExpiryJob?.cancel()
        retryExpiryJob = null
    }

    private fun expireRetryIfNeeded(): Boolean {
        val command = mutableState.value.pendingCommand ?: return false
        if (monotonicMillis() - command.firstDispatchMs < QUESTION_CHAT_RETRY_LIFETIME_MS) return false
        discardPendingCommand()
        mutableState.value = mutableState.value.copy(actionMessage = "Retry expired. The command may have been sent — check the transcript before sending again.")
        return true
    }

    private fun scheduleRetryExpiry(key: QuestionChatBindingKey, expectedGeneration: Long, command: QuestionChatPendingCommand) {
        retryExpiryJob?.cancel()
        retryExpiryJob = launchTracked {
            delay((QUESTION_CHAT_RETRY_LIFETIME_MS - (monotonicMillis() - command.firstDispatchMs)).coerceAtLeast(0))
            reduceIfCurrent(key, expectedGeneration) {
                if (mutableState.value.pendingCommand?.clientCommandId == command.clientCommandId) expireRetryIfNeeded()
            }
        }
    }

    private fun userMessageCount(snapshot: QuestionChatSnapshot): Int =
        snapshot.messages.count { it is QuestionChatMessage.User }

    private fun clearConfirmedRestoredDraft(snapshot: QuestionChatSnapshot) {
        val restored = restoredCommandDraft ?: return
        if (snapshot.messages.none { it is QuestionChatMessage.User && it.id == restored.commandId }) return
        val current = mutableState.value
        when {
            current.draftText == restored.text -> mutableState.value = current.copy(draftText = "", draftNeedsReview = false)
            current.draftText.endsWith("\n\n${restored.text}") -> mutableState.value = current.copy(
                draftText = current.draftText.removeSuffix("\n\n${restored.text}"), draftNeedsReview = false)
            // An edited draft still requires the user's review; only remove
            // text/warning when the exact restored portion is confirmed.
            else -> Unit
        }
        restoredCommandDraft = null
    }

    private fun clearFinishedStop() {
        val current = mutableState.value
        if (current.session?.connection == QuestionChatConnectionState.ONLINE &&
            current.pendingCommand != null && current.pendingCommand.message == null &&
            current.pendingCommand.phase != QuestionChatCommandPhase.IN_FLIGHT &&
            (current.session.snapshot.state !in setOf(QuestionChatState.GENERATING, QuestionChatState.STOPPING) ||
                current.pendingCommand.targetUserMessageCount?.let { userMessageCount(current.session.snapshot) > it } == true)) {
            discardPendingCommand()
        }
    }

    private fun applyLiveEvent(
        key: QuestionChatBindingKey,
        expectedGeneration: Long,
        event: QuestionChatStreamEvent
    ) {
        val session = mutableState.value.session ?: return
        if (event.requestId != key.requestId || (event is QuestionChatStreamEvent.Event && event.payload.requestId != key.requestId)) { scheduleReconnect(key, expectedGeneration); return }
        when (event) {
            is QuestionChatStreamEvent.Transport -> {
                if (!event.online) {
                    mutableState.value = mutableState.value.copy(
                        session = session.copy(connection = QuestionChatConnectionState.OFFLINE)
                    )
                } else if (session.connection != QuestionChatConnectionState.ONLINE) {
                    mutableState.value = mutableState.value.copy(
                        session = session.copy(connection = QuestionChatConnectionState.SYNCHRONIZING)
                    )
                    startSynchronize(key, expectedGeneration)
                }
            }
            is QuestionChatStreamEvent.Event -> {
                if (session.connection != QuestionChatConnectionState.ONLINE) return
                if (event.payload.sequence > session.snapshot.sequence + 1) {
                    mutableState.value = mutableState.value.copy(
                        session = session.copy(connection = QuestionChatConnectionState.SYNCHRONIZING)
                    )
                    scheduleReconnect(key, expectedGeneration)
                    return
                }
                reconnectCount = 0
                val updatedSnapshot = applyQuestionChatEvent(session.snapshot, event.payload)
                mutableState.value = mutableState.value.copy(
                    session = session.copy(snapshot = updatedSnapshot)
                )
                clearFinishedStop()
                clearConfirmedRestoredDraft(updatedSnapshot)
                scheduleRenderedAssistantMessageParses(key, expectedGeneration, updatedSnapshot)
            }
        }
    }

    private fun applyBufferedSnapshot(
        snapshot: QuestionChatSnapshot,
        buffered: List<QuestionChatStreamEvent>
    ): BufferedSnapshotApplication {
        var current = snapshot
        var connection = QuestionChatConnectionState.ONLINE
        buffered.filterIsInstance<QuestionChatStreamEvent.Transport>().forEach { event ->
            connection = if (event.online) QuestionChatConnectionState.ONLINE else QuestionChatConnectionState.OFFLINE
        }
        buffered.filterIsInstance<QuestionChatStreamEvent.Event>()
            .sortedBy { it.payload.sequence }
            .forEach { event ->
                if (event.payload.sequence <= current.sequence) return@forEach
                if (event.payload.sequence > current.sequence + 1) {
                    return BufferedSnapshotApplication(current, connection, true)
                }
                current = applyQuestionChatEvent(current, event.payload)
            }
        return BufferedSnapshotApplication(current, connection, false)
    }

    private fun scheduleRenderedAssistantMessageParses(
        key: QuestionChatBindingKey,
        expectedGeneration: Long,
        snapshot: QuestionChatSnapshot
    ) {
        val terminalAssistantMessages = snapshot.messages
            .filterIsInstance<QuestionChatMessage.Assistant>()
            .filter { it.status != QuestionChatMessage.Assistant.Status.STREAMING }
        val retainIds = terminalAssistantMessages.mapTo(linkedSetOf()) { it.id }
        mutableState.value = mutableState.value.copy(
            renderedAssistantMessages = mutableState.value.renderedAssistantMessages.filterKeys { it in retainIds }
        )
        terminalAssistantMessages.forEach { message ->
            val existing = mutableState.value.renderedAssistantMessages[message.id]
            if (existing?.sourceText == message.text) return@forEach
            launchTracked {
                val rendered = withContext(markdownParserDispatcher) {
                    markdownParser.parse(message.text)
                }
                reduceIfCurrent(key, expectedGeneration) {
                    val currentMessage = mutableState.value.session?.snapshot?.messages
                        ?.filterIsInstance<QuestionChatMessage.Assistant>()
                        ?.firstOrNull { it.id == message.id }
                    if (currentMessage != null && currentMessage.status != QuestionChatMessage.Assistant.Status.STREAMING && currentMessage.text == message.text) {
                        mutableState.value = mutableState.value.copy(
                            renderedAssistantMessages = mutableState.value.renderedAssistantMessages + (
                                message.id to QuestionChatRenderedAssistantMessage(
                                    sourceText = message.text,
                                    rendered = rendered
                                )
                            )
                        )
                    }
                }
            }
        }
    }

    private fun runtimeFailure() = QuestionChatAvailabilityError(
        QuestionChatAvailabilityCode.RUNTIME_FAILURE,
        "Question Chat unavailable. Retry to reconnect."
    )

    private fun isCurrent(key: QuestionChatBindingKey, expectedGeneration: Long): Boolean =
        mutableState.value.key == key && generation == expectedGeneration && !mutableState.value.terminal

    private fun isCurrentSynchronizeAttempt(
        key: QuestionChatBindingKey,
        expectedGeneration: Long,
        expectedAttemptId: Long
    ): Boolean = isCurrent(key, expectedGeneration) && synchronizeAttempt == expectedAttemptId

    private suspend fun reduceIfCurrentBootstrap(key: QuestionChatBindingKey, expectedGeneration: Long, attempt: Long, mutation: () -> Unit) {
        reducerLock.withLock {
            if (isCurrent(key, expectedGeneration) && canWork() && bootstrapAttempt == attempt) mutation()
        }
    }

    private suspend fun reduceIfCurrent(key: QuestionChatBindingKey, expectedGeneration: Long, mutation: () -> Unit) {
        reducerLock.withLock {
            if (isCurrent(key, expectedGeneration)) {
                mutation()
            }
        }
    }

    private suspend fun reduceIfCurrentSynchronizeAttempt(
        key: QuestionChatBindingKey,
        expectedGeneration: Long,
        expectedAttemptId: Long,
        mutation: () -> Unit
    ) {
        reducerLock.withLock {
            if (canWork() && isCurrentSynchronizeAttempt(key, expectedGeneration, expectedAttemptId)) {
                mutation()
            }
        }
    }

    private fun reduce(mutation: () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            reducerLock.withLock {
                mutation()
            }
        }
    }

    private fun launchTracked(block: suspend () -> Unit): Job {
        mutableIdle.value = false
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val thisJob = coroutineContext[Job]
            try {
                block()
            } finally {
                reduce {
                    activeJobs.remove(thisJob)
                    mutableIdle.value = activeJobs.isEmpty()
                }
            }
        }
        if (job.isActive) activeJobs += job
        return job
    }

    private fun cancelActiveWork(keepCommand: Boolean = false) {
        activeJobs.toList().filter { !keepCommand || (it !== commandJob && it !== retryExpiryJob) }.forEach { it.cancel() }
        if (keepCommand) activeJobs.retainAll(listOfNotNull(commandJob, retryExpiryJob)) else {
            activeJobs.clear()
            commandJob = null
            retryExpiryJob = null
        }
        synchronizeJob = null
        bootstrapJob = null
        reconnectJob = null
        healthyStreamJob = null
        eventConnection?.close()
        eventConnection = null
        mutableIdle.value = activeJobs.isEmpty()
    }
}

private data class BufferedSynchronization(
    val events: MutableList<QuestionChatStreamEvent> = mutableListOf(),
    var synchronized: Boolean = false
)

private data class BufferedSnapshotApplication(
    val snapshot: QuestionChatSnapshot,
    val connection: QuestionChatConnectionState,
    val requiresResync: Boolean
)

private const val AMBIGUOUS_MESSAGE = "Command outcome unknown. After synchronization, Retry explicitly or Discard and check the transcript."

private const val QUESTION_CHAT_MESSAGE_MAX = 100
private const val QUESTION_CHAT_ASSISTANT_TEXT_MAX = 32_000
private const val QUESTION_CHAT_TOOL_ACTIVITY_MAX = 50

internal fun applyQuestionChatEvent(snapshot: QuestionChatSnapshot, event: QuestionChatEvent): QuestionChatSnapshot {
    if (snapshot.requestId != event.requestId || event.sequence <= snapshot.sequence) return snapshot
    if (event.sequence > snapshot.sequence + 1) return snapshot
    val messages = snapshot.messages.toMutableList()
    val tools = snapshot.tools.toMutableList()
    when (event) {
        is QuestionChatEvent.Lifecycle -> {
            return snapshot.copy(state = event.state, sequence = event.sequence)
        }
        is QuestionChatEvent.MessageStarted -> {
            val existing = messages.indexOfFirst { it.id == event.message.id }
            if (existing >= 0) messages[existing] = event.message else messages += event.message
        }
        is QuestionChatEvent.AssistantTextDelta -> {
            val existing = messages.indexOfFirst { it.id == event.messageId && it is QuestionChatMessage.Assistant }
            if (existing >= 0) {
                val assistant = messages[existing] as QuestionChatMessage.Assistant
                messages[existing] = assistant.copy(
                    text = (assistant.text + event.text).take(QUESTION_CHAT_ASSISTANT_TEXT_MAX),
                    status = QuestionChatMessage.Assistant.Status.STREAMING
                )
            }
        }
        is QuestionChatEvent.MessageFinished -> {
            val existing = messages.indexOfFirst { it.id == event.messageId && it is QuestionChatMessage.Assistant }
            if (existing >= 0) {
                val assistant = messages[existing] as QuestionChatMessage.Assistant
                messages[existing] = assistant.copy(
                    text = event.text.take(QUESTION_CHAT_ASSISTANT_TEXT_MAX),
                    status = event.status
                )
            }
        }
        is QuestionChatEvent.ToolStarted -> {
            val existing = tools.indexOfFirst { it.id == event.activity.id }
            if (existing >= 0) tools[existing] = event.activity else tools += event.activity
        }
        is QuestionChatEvent.ToolFinished -> {
            val existing = tools.indexOfFirst { it.id == event.activity.id }
            if (existing >= 0) tools[existing] = event.activity else tools += event.activity
        }
    }
    return snapshot.copy(
        messages = messages.takeLast(QUESTION_CHAT_MESSAGE_MAX),
        tools = tools.takeLast(QUESTION_CHAT_TOOL_ACTIVITY_MAX),
        sequence = event.sequence
    )
}

/**
 * Sustained ONLINE time that resets the reconnect budget. It must exceed the
 * stream silence bound ([dev.pi.postbox.protocol.StateStreamWatchdog.SILENCE_TIMEOUT_MS],
 * 45 s), so a stream that connects and then goes silent is always cut by the
 * watchdog before it can refill the budget and reconnect forever.
 */
internal const val HEALTHY_STREAM_RESET_MS = 60_000L
