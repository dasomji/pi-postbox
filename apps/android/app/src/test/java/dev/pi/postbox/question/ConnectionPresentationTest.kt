package dev.pi.postbox.question

import dev.pi.postbox.server.ServerConnectionStatus
import org.junit.Assert.*
import org.junit.Test

class ConnectionPresentationTest {
    @Test fun `connected peers are quiet and selected online Question has no offline reason`() {
        val online = ServerConnectionStatus("Mac", QuestionConnectionState.CONNECTED)
        val offline = ServerConnectionStatus("Host", QuestionConnectionState.DISCONNECTED)
        val base = QuestionWorkflowState("https://mac.example/", connectionState = QuestionConnectionState.CONNECTED)
        assertFalse(base.copy(serverStatuses = listOf(online)).hasConnectionNotice)
        assertTrue(base.copy(serverStatuses = listOf(online, offline)).hasConnectionNotice)
        val question = QuestionDetailUiState("id", "session", mode = QuestionMode.SINGLE, prompt = "Question", ambiguity = null,
            options = emptyList(), forkReference = null, connectionAvailable = true)
        assertNull(question.decisionUnavailableMessage)
        assertTrue(question.copy(connectionAvailable = false).decisionUnavailableMessage!!.contains("Submit and Cancel"))
        assertNull(question.copy(connectionAvailable = false, terminalState = QuestionTerminalState.ANSWERED).decisionUnavailableMessage)
        assertTrue(base.copy(serverStatuses = listOf(online, offline)).queueDismissAvailable)
        assertFalse(base.copy(dismissingRequestId = "id").queueDismissAvailable)
        assertFalse(base.copy(connectionState = QuestionConnectionState.DISCONNECTED).queueDismissAvailable)
    }
}
