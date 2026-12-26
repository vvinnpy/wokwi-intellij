package com.github.jozott00.wokwiintellij.ide.actions

import com.github.jozott00.wokwiintellij.ide.simulator.WokwiSessionController
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service

/** Mirrors `wokwi-vscode.pauseSimulation`, which sends a `gdbBreak` command. */
class WokwiPauseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.service<WokwiSessionController>()?.isSimulatorRunning() ?: false
    }

    override fun actionPerformed(event: AnActionEvent) {
        event.project?.service<WokwiSessionController>()?.pauseSimulation()
    }
}
