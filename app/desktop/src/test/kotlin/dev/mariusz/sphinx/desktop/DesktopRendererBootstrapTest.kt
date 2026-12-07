package dev.mariusz.sphinx.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopRendererBootstrapTest {
    @Test
    fun `defaults to software rendering on WSL`() {
        assertEquals(
            "SOFTWARE",
            DesktopRendererBootstrap.rendererOverride(
                osName = "Linux",
                environment = mapOf("WSL_DISTRO_NAME" to "Ubuntu"),
                configuredRenderer = null,
            ),
        )
        assertEquals(
            "SOFTWARE",
            DesktopRendererBootstrap.rendererOverride(
                osName = "Linux",
                environment = mapOf("WSL_INTEROP" to "/run/WSL/interop"),
                configuredRenderer = null,
            ),
        )
    }

    @Test
    fun `does not force software rendering outside WSL`() {
        assertNull(DesktopRendererBootstrap.rendererOverride("Linux", emptyMap(), null))
        assertNull(
            DesktopRendererBootstrap.rendererOverride(
                "Windows 11", mapOf("WSL_DISTRO_NAME" to "Ubuntu"), null,
            ),
        )
    }

    @Test
    fun `respects explicit renderer configuration`() {
        assertNull(
            DesktopRendererBootstrap.rendererOverride(
                "Linux",
                mapOf("WSL_DISTRO_NAME" to "Ubuntu", "SKIKO_RENDER_API" to "OPENGL"),
                null,
            ),
        )
        assertNull(
            DesktopRendererBootstrap.rendererOverride(
                "Linux", mapOf("WSL_DISTRO_NAME" to "Ubuntu"), "OPENGL",
            ),
        )
    }
}
