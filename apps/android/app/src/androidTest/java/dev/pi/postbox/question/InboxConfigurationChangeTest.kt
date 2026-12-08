package dev.pi.postbox.question

import android.content.Context
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.pi.postbox.MainActivity
import dev.pi.postbox.server.ConfiguredServer
import dev.pi.postbox.server.ConnectedInboxViewModel
import dev.pi.postbox.server.SharedPreferencesServerListStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class InboxConfigurationChangeTest {
    @Test fun activityRecreationRetainsInboxOwnersAndNavigation() {
        val store = SharedPreferencesServerListStore(ApplicationProvider.getApplicationContext<Context>())
        val previousServers = store.load()
        val servers = listOf(MockWebServer(), MockWebServer())
        try {
            servers.forEach { server ->
                // Only these local test endpoints may be contacted. Health deliberately
                // stays unavailable: owner retention must not depend on network timing.
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
                }
                server.start()
            }
            val configured = servers.mapIndexed { index, server -> ConfiguredServer(server.url("/").toString(), "Test $index") }
            store.save(configured)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var owner: ConnectedInboxViewModel
                var workflows: List<QuestionWorkflowViewModel> = emptyList()
                scenario.onActivity { activity ->
                    owner = ViewModelProvider(activity)[ConnectedInboxViewModel::class.java]
                    assertEquals(configured.map { it.id }, owner.inbox.workflows.map { it.first.id })
                    workflows = owner.inbox.workflows.map { it.second }
                    assertTrue("Recreation must exercise per-server owners", workflows.isNotEmpty())
                    owner.inbox.selectProject("synthetic-project")
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    val recreated = ViewModelProvider(activity)[ConnectedInboxViewModel::class.java]
                    assertSame(owner, recreated)
                    assertEquals(QuestionNavigationSelection.Project("synthetic-project"), recreated.inbox.state.navigationSelection)
                    assertEquals(workflows.size, recreated.inbox.workflows.size)
                    workflows.zip(recreated.inbox.workflows).forEach { (old, current) -> assertSame(old, current.second) }
                }
            }
        } finally {
            // Close the Activity/owners before removing their fake endpoints. Never
            // restore a real configuration while this test's Activity is alive.
            try { servers.forEach { it.shutdown() } }
            finally { store.save(previousServers) }
        }
    }
}
