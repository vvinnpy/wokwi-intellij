package com.github.jozott00.wokwiintellij.ui.toolwindow

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.ui.DialogPanel
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** Hosts either the configuration form or the simulator plus a Simulation Control toolbar. */
class WokwiToolWindowPanel(private val configPanel: DialogPanel) : JPanel() {

    private val content = JPanel(BorderLayout())
    private val controlBar: JComponent = run {
        val actionManager = ActionManager.getInstance()
        val group = actionManager.getAction("com.github.jozott00.wokwiintellij.actions.WokwiToolbar") as? ActionGroup
        if (group == null) {
            JPanel()
        } else {
            actionManager.createActionToolbar("WokwiSimulationControl", group, true).apply {
                targetComponent = this@WokwiToolWindowPanel
                setShowSeparatorTitles(false)
            }.component
        }
    }

    init {
        layout = BorderLayout()
        add(content, BorderLayout.CENTER)
        content.add(configPanel, BorderLayout.CENTER)
    }

    fun showSimulation(simulator: JComponent) {
        content.removeAll()
        content.add(controlBar, BorderLayout.NORTH)
        content.add(simulator, BorderLayout.CENTER)
        content.revalidate()
        content.repaint()
    }

    fun showConfig() {
        content.removeAll()
        content.add(configPanel, BorderLayout.CENTER)
        content.revalidate()
        content.repaint()
    }
}
