package dev.pi.postbox.question

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import dev.pi.postbox.MainActivity
import dev.pi.postbox.server.ConnectedInboxViewModel
import org.junit.Assert.*
import org.junit.Test

class InboxConfigurationChangeTest {
    @Test fun activityRecreationRetainsInboxOwnersAndNavigation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var owner: ConnectedInboxViewModel
            var workflows: List<QuestionWorkflowViewModel> = emptyList()
            scenario.onActivity { activity ->
                owner = ViewModelProvider(activity)[ConnectedInboxViewModel::class.java]
                workflows = owner.inbox.workflows.map { it.second }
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
    }
}
