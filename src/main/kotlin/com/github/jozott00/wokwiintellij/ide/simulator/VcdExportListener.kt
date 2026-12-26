package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.ide.services.IntelliJUserNotifier
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path

/**
 * Writes the logic-analyzer VCD dump requested by [WokwiSession] when the simulation stops.
 *
 * Wokwi 5.x disabled its built-in VCD auto-download for hosts >= 3.2.0 and now answers an explicit `vcd:request`
 * with `vcd:ready`. The payload is VCD text, so unlike SD card images it survives the JSON-based JCEF bridge.
 *
 * @param vcdFileName returns the `vcdFile` name of the currently active simulation, or null when export is disabled.
 */
class VcdExportListener(
    private val project: Project,
    private val vcdFileName: () -> String?,
    private val userNotifier: UserNotifier = IntelliJUserNotifier,
) : WokwiSession.Listener {

    override fun onVcdReady(vcd: String, sampleCount: Int) {
        val name = vcdFileName() ?: return
        if (sampleCount <= 0 || vcd.isEmpty()) return

        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                val path = Path.of(project.basePath ?: ".", name).normalize()
                path.parent?.let(Files::createDirectories)
                Files.writeString(path, vcd)
                path
            }.onSuccess {
                userNotifier.info("Wokwi: VCD exported", "Wrote $sampleCount samples to $name")
            }.onFailure { error ->
                userNotifier.error("Wokwi: VCD export failed", error.message ?: "Unknown error")
            }
        }
    }

    override fun onVcdError(error: String) {
        if (vcdFileName() != null) userNotifier.warning("Wokwi: VCD export failed", error)
    }
}
