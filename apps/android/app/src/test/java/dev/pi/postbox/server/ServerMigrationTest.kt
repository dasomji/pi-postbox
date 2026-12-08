package dev.pi.postbox.server

import android.content.SharedPreferences
import dev.pi.postbox.protocol.*
import dev.pi.postbox.question.*
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class ServerMigrationTest {
    @Test fun legacyUrlMigratesOnceKeepsDraftReadableAndDoesNotResurrectRemovedServer() = runTest {
        val url = "https://mac.example/"
        val values = mutableMapOf<String, String>("verified_server_url" to url)
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putString" -> { values[args[0] as String] = args[1] as String; editor }
                "commit" -> true
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0]] ?: args[1]
                "edit" -> editor
                else -> error(method.name)
            }
        } as SharedPreferences
        val store = SharedPreferencesServerListStore(preferences)
        val migrated = store.load().single()
        assertEquals(url, migrated.id)
        assertTrue(values.containsKey("verified_servers"))
        val key = QuestionDraftKey(url, "same-id")
        var loaded: QuestionDraftKey? = null
        val drafts = object : QuestionDraftStore by NoopQuestionDraftStore {
            override suspend fun load(key: QuestionDraftKey): QuestionDraftStoreResult<QuestionAnswerDraft?> {
                loaded = key
                return QuestionDraftStoreResult.Success(QuestionAnswerDraft(listOf("tailnet"), "Existing encrypted answer draft"))
            }
        }
        val updates = MutableSharedFlow<PostboxStateStreamStatus>(replay = 1)
        val model = QuestionWorkflowViewModel(migrated.baseUrl, object : PostboxProtocolClient {
            override suspend fun fetchHealth(): HealthResponse = error("unused")
            override suspend fun fetchState() = questionWorkflowState()
            override suspend fun answerRequest(requestId: String, payload: AskAnswerPayload) {}
            override suspend fun cancelRequest(requestId: String, payload: AskCancelPayload) {}
        }, object : PostboxStateStream {
            override val states: SharedFlow<PostboxStateStreamStatus> = updates
            override fun start() {}
            override fun close() {}
        }, backgroundScope, draftStore = drafts)
        model.start()
        updates.emit(PostboxStateStreamStatus.Connected(questionWorkflowState(listOf(singlePendingQuestion("same-id")))))
        model.selectQuestion("same-id")
        testScheduler.runCurrent()
        assertEquals(key, loaded)
        assertEquals("Existing encrypted answer draft", model.state.visibleQuestion!!.note)
        store.save(listOf(migrated.copy(label = "Mac"), ConfiguredServer("https://host.example/")))
        assertEquals(2, store.load().size)
        assertEquals("Mac", store.load().first().displayName)
        store.save(emptyList())
        assertTrue(store.load().isEmpty())
        model.dispose()
    }
}
