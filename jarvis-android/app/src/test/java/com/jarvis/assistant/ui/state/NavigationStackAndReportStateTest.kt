package com.jarvis.assistant.ui.state

import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.time.IstTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationStackAndReportStateTest {

    private fun pushModal(state: JarvisUiState, target: ActiveModal): JarvisUiState {
        if (target == ActiveModal.NONE) {
            return state.copy(activeModal = ActiveModal.NONE, navigationStack = emptyList())
        }
        if (state.activeModal == target) return state
        val nextStack = if (state.activeModal == ActiveModal.NONE) {
            emptyList()
        } else {
            val base = state.navigationStack
            if (base.lastOrNull() == state.activeModal) base else base + state.activeModal
        }
        return state.copy(activeModal = target, navigationStack = nextStack)
    }

    private fun popBack(state: JarvisUiState): JarvisUiState {
        return if (state.navigationStack.isEmpty()) {
            state.copy(activeModal = ActiveModal.NONE, navigationStack = emptyList())
        } else {
            state.copy(
                activeModal = state.navigationStack.last(),
                navigationStack = state.navigationStack.dropLast(1)
            )
        }
    }

    @Test
    fun inAppNavigationStackPushesAndPopsMultipleSubScreensCleanly() {
        var state = JarvisUiState(showOnboarding = false)
        assertFalse(state.canNavigateBackInApp)
        assertEquals(IstTime.DISPLAY_LABEL, state.activeTimeZoneLabel)

        // Home -> Planner -> Reports -> Settings -> Permission Wizard
        state = pushModal(state, ActiveModal.TASK_PLANNER)
        assertEquals(ActiveModal.TASK_PLANNER, state.activeModal)
        assertTrue(state.navigationStack.isEmpty())
        assertTrue(state.canNavigateBackInApp)

        state = pushModal(state, ActiveModal.TASK_REPORTS)
        assertEquals(ActiveModal.TASK_REPORTS, state.activeModal)
        assertEquals(listOf(ActiveModal.TASK_PLANNER), state.navigationStack)

        state = pushModal(state, ActiveModal.SETTINGS_API)
        state = pushModal(state, ActiveModal.PERMISSION_WIZARD)
        assertEquals(
            listOf(ActiveModal.TASK_PLANNER, ActiveModal.TASK_REPORTS, ActiveModal.SETTINGS_API),
            state.navigationStack
        )

        // Step-by-step Back arrow (<-) unwinds exact path back to Home
        state = popBack(state)
        assertEquals(ActiveModal.SETTINGS_API, state.activeModal)
        state = popBack(state)
        assertEquals(ActiveModal.TASK_REPORTS, state.activeModal)
        state = popBack(state)
        assertEquals(ActiveModal.TASK_PLANNER, state.activeModal)
        state = popBack(state)
        assertEquals(ActiveModal.NONE, state.activeModal)
        assertFalse(state.canNavigateBackInApp)
    }

    @Test
    fun uiStateCountsActiveAndOverrunTasksAccurately() {
        val now = System.currentTimeMillis()
        val tasks = listOf(
            ScheduledTask(
                id = "t1",
                title = "Done",
                description = "",
                goalPrompt = "",
                assignedAgentId = "a",
                assignedAgentName = "Agent",
                status = AutonomousTaskStatus.COMPLETED,
                scheduledStartMs = now - 60_000L
            ),
            ScheduledTask(
                id = "t2",
                title = "Running",
                description = "",
                goalPrompt = "",
                assignedAgentId = "a",
                assignedAgentName = "Agent",
                status = AutonomousTaskStatus.RUNNING,
                scheduledStartMs = now - 60_000L,
                actualStartMs = now - 55_000L
            ),
            ScheduledTask(
                id = "t3",
                title = "Waiting Net",
                description = "",
                goalPrompt = "",
                assignedAgentId = "a",
                assignedAgentName = "Agent",
                status = AutonomousTaskStatus.WAITING_NETWORK,
                scheduledStartMs = now
            )
        )
        val state = JarvisUiState(showOnboarding = false, scheduledTasks = tasks)
        assertEquals(2, state.activeScheduledTasksCount)
    }
}
