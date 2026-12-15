package dev.mariusz.sphinx.recorder

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WorkspaceRecorderActionGuardTest {
    @Test
    fun allowsOnlyReadOnlyActionsInsideTheConfiguredWorkspace() {
        val adapter = StubAdapter(WorkspaceActionClassification.READ_ONLY)

        WorkspaceRecorderActionGuard.requireReadOnly(
            adapter = adapter,
            actionId = "open-menu",
            currentUrl = "https://app.example.test/workspace/123",
        )
    }

    @Test
    fun rejectsMutatingReadStateSensitiveAndUnknownActions() {
        listOf(
            WorkspaceActionClassification.MAY_CHANGE_READ_STATE,
            WorkspaceActionClassification.MAY_CHANGE_WORKSPACE_STATE,
            WorkspaceActionClassification.FORBIDDEN,
            WorkspaceActionClassification.UNKNOWN,
        ).forEach { classification ->
            val exception = assertFailsWith<IllegalArgumentException> {
                WorkspaceRecorderActionGuard.requireReadOnly(
                    adapter = StubAdapter(classification),
                    actionId = "untrusted-action",
                    currentUrl = "https://app.example.test/workspace/123",
                )
            }
            assertTrue(exception.message.orEmpty().contains(classification.name))
        }
    }

    @Test
    fun rejectsActionsOutsideTheAdapterWorkspaceEvenWhenClassifiedReadOnly() {
        assertFailsWith<IllegalArgumentException> {
            WorkspaceRecorderActionGuard.requireReadOnly(
                adapter = StubAdapter(WorkspaceActionClassification.READ_ONLY),
                actionId = "open-menu",
                currentUrl = "https://app.example.test/workspace/other",
            )
        }
    }

    private class StubAdapter(
        private val classification: WorkspaceActionClassification,
    ) : WorkspaceRecorderAdapter {
        override val providerId: String = "stub"

        override fun discoverScenarios(): List<WorkspaceRecorderScenario> = emptyList()

        override fun isWorkspaceUrlAllowed(url: String): Boolean =
            url.startsWith("https://app.example.test/workspace/123")

        override fun classifyAction(actionId: String): WorkspaceActionClassification = classification
    }
}
