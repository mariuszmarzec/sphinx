package dev.mariusz.sphinx.desktop

/** Child-JVM probe used to verify durable crash artifacts without touching the live desktop. */
object SphinxDesktopCrashProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        DesktopCrashDiagnostics.install()
        DesktopCrashDiagnostics.recordLifecycleEvent("CONTROLLED_CRASH_PROBE")
        when (args.firstOrNull()) {
            "halt" -> Runtime.getRuntime().halt(23)
            "clean-export" -> {
                DesktopCrashDiagnostics.recordLifecycleEvent("EXPORT_DIAGNOSTICS_COMPLETED")
                DesktopCrashDiagnostics.recordMainReturnedCleanly()
            }
            else -> throw IllegalStateException("synthetic controlled crash for diagnostics test")
        }
    }
}
