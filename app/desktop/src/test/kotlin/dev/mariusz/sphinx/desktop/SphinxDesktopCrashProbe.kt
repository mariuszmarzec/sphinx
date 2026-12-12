package dev.mariusz.sphinx.desktop

import java.util.concurrent.TimeUnit

/** Child-JVM probe used to verify durable crash artifacts without touching the live desktop. */
object SphinxDesktopCrashProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        DesktopCrashDiagnostics.install()
        DesktopCrashDiagnostics.recordLifecycleEvent("CONTROLLED_CRASH_PROBE")
        when (args.firstOrNull()) {
            "halt" -> Runtime.getRuntime().halt(23)
            "wait-for-parent-termination" -> {
                val runtime = SphinxDesktopRuntime.create()
                DesktopShutdownHook.register(runtime)
                runtime.start()
                DesktopCrashDiagnostics.recordLifecycleEvent("WAITING_FOR_PARENT_TERMINATION")
                println("SPHINX_READY_PID=${ProcessHandle.current().pid()}")
                System.out.flush()
                Thread.sleep(TimeUnit.MINUTES.toMillis(5))
            }
            "clean-export" -> {
                DesktopCrashDiagnostics.recordLifecycleEvent("EXPORT_DIAGNOSTICS_COMPLETED")
                DesktopCrashDiagnostics.recordMainReturnedCleanly()
            }
            else -> throw IllegalStateException("synthetic controlled crash for diagnostics test")
        }
    }
}
