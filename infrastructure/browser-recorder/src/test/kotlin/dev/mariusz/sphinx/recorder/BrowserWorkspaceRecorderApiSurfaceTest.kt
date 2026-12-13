package dev.mariusz.sphinx.recorder

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserWorkspaceRecorderApiSurfaceTest {
    @Test
    fun recorderDoesNotExposeRawPageOrProgrammaticActionCallback() {
        val recorderClass = BrowserWorkspaceRecorder::class.java
        val publicMethods = recorderClass.methods

        assertFalse(publicMethods.any { it.name == "getPage" || it.name == "page" })
        assertFalse(publicMethods.any { it.name == "recordAction" })

        val pageField = recorderClass.getDeclaredField("page")
        assertTrue(Modifier.isPrivate(pageField.modifiers))
    }

    @Test
    fun publicRecorderActionsAreLimitedToNavigationCaptureAndManualScenarioLifecycle() {
        val publicNames = BrowserWorkspaceRecorder::class.java.methods.map { it.name }.toSet()

        assertFalse("navigate" in publicNames)
        assertTrue("captureCurrentState" in publicNames)
        assertTrue("beginManualAction" in publicNames)
        assertTrue("finishManualAction" in publicNames)
        assertFalse("click" in publicNames)
        assertFalse("submit" in publicNames)
    }
}
