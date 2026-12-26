package com.github.jozott00.wokwiintellij.ide.actions

import com.github.jozott00.wokwiintellij.ide.simulator.WokwiSessionController
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service

/**
 * Stops the simulation in place so Wokwi emits `sim:stop` and the session can request a VCD dump.
 *
 * Requires `vcdFile` in `wokwi.toml`; without it the simulator simply stops without exporting anything.
 */
class WokwiExportVcdAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.service<WokwiSessionController>()?.isSimulatorRunning() ?: false
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.service<WokwiSessionController>()?.stopSimulationInPlace()
    }
}
