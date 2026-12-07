package dev.mariusz.sphinx.desktop

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class SphinxDesktopConfigLocationTest {
    @Test
    fun `linux config is stored under the user config directory`() {
        assertEquals(
            Path.of("/home/test/.config/sphinx/sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("LOCALAPPDATA" to "/windows/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = false,
            ),
        )
    }

    @Test
    fun `windows config remains under local app data`() {
        assertEquals(
            Path.of("/appdata/Sphinx/sphinx.json"),
            SphinxDesktopRuntime.defaultConfigFile(
                environment = mapOf("LOCALAPPDATA" to "/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = true,
            ),
        )
    }
}
