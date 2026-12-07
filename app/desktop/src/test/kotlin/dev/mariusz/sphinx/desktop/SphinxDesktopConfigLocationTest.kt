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
    fun `linux app data remains under local share when local app data is inherited`() {
        assertEquals(
            Path.of("/home/test/.local/share/sphinx"),
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("LOCALAPPDATA" to "/windows/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = false,
            ),
        )
    }

    @Test
    fun `windows app data remains under local app data`() {
        assertEquals(
            Path.of("/appdata/Sphinx"),
            SphinxDesktopRuntime.defaultAppDataDirectory(
                environment = mapOf("LOCALAPPDATA" to "/appdata"),
                userHome = Path.of("/home/test"),
                isWindows = true,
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
