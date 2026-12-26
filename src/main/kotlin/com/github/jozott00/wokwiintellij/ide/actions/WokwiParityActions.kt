package com.github.jozott00.wokwiintellij.ide.actions

import com.github.jozott00.wokwiintellij.WokwiConstants
import com.github.jozott00.wokwiintellij.ide.services.WokwiLicensingService
import com.github.jozott00.wokwiintellij.ide.simulator.WokwiSessionController
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.github.jozott00.wokwiintellij.states.WokwiSettingsState
import com.github.jozott00.wokwiintellij.ui.config.LicensingDialog
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.ui.Messages
import java.text.SimpleDateFormat
import java.util.Date

/** Opens the Wokwi license request page for the current wcode version. */
class WokwiNewLicenseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        BrowserUtil.browse("https://wokwi.com/license?v=${WokwiConstants.WOKWI_WCODE_VERSION}")
    }
}

/** Opens the manual license key dialog, matching `wokwi-vscode.enterLicense`. */
class WokwiEnterLicenseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        LicensingDialog().show()
    }
}

/** Shows the parsed license plan, holder and expiration date. */
class WokwiViewLicenseAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        val service = ApplicationManager.getApplication().service<WokwiLicensingService>()
        val raw = kotlinx.coroutines.runBlocking { service.getLicense() }
        val parsed = raw?.let { service.parseLicense(it) }
        val message = if (parsed == null) {
            "No valid Wokwi license is activated."
        } else {
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(parsed.expiration.time))
            buildString {
                appendLine("Plan: ${parsed.plan ?: "Community"}")
                appendLine("User ID: ${parsed.userId}")
                appendLine("Expires: $date")
                appendLine("Email: ${parsed.email}")
            }
        }
        Messages.showInfoMessage(e.project, message, "Wokwi License Information")
    }
}

/** Lets the user pick the `wokwi.toml` file used by this project. */
class WokwiSelectConfigFileAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
            .withFileFilter { it.name == WokwiConstants.WOKWI_CONFIG_FILE }
            .withTitle("Select wokwi.toml")
        val initialDir = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath(it) }
        val file = FileChooser.chooseFile(descriptor, project, initialDir) ?: return
        val relative = project.basePath?.let { base ->
            runCatching { java.nio.file.Path.of(base).relativize(java.nio.file.Path.of(file.path)).toString() }
                .getOrNull()
        } ?: file.path
        project.service<WokwiSettingsState>().wokwiConfigPath = relative
        project.service<UserNotifier>().info("Wokwi configuration", "Selected $relative")
    }
}

/** Toggles `hidePersonalInfo` and restarts the active simulation to apply it. */
class WokwiTogglePrivacyModeAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val settings = project.service<WokwiSettingsState>()
        settings.hidePersonalInfo = !settings.hidePersonalInfo
        project.service<UserNotifier>().info(
            "Wokwi privacy mode",
            if (settings.hidePersonalInfo) "Enabled — name and email hidden in the simulator UI."
            else "Disabled",
        )
        val controller = project.service<WokwiSessionController>()
        if (controller.isSimulatorRunning()) controller.firmwareUpdated()
    }
}

/** Opens the official Wokwi for VS Code documentation. */
class WokwiOpenDocumentationAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        BrowserUtil.browse("https://docs.wokwi.com/vscode/getting-started")
    }
}

/** Reloads `wokwi.toml` / firmware and restarts the active simulation. */
class WokwiRefreshAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun actionPerformed(e: AnActionEvent) {
        e.project?.service<WokwiSessionController>()?.firmwareUpdated()
    }
}

/** Opens the embedded visual diagram editor (requires Hobby+ / Pro license). */
class WokwiOpenDiagramEditorAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.service<WokwiSessionController>()?.isSimulatorRunning() ?: false
    }

    override fun actionPerformed(e: AnActionEvent) {
        if (e.project?.service<WokwiSessionController>()?.openDiagramEditor() != true) {
            e.project?.service<UserNotifier>()?.warning(
                "Wokwi diagram editor",
                "Start the simulator before opening the diagram editor.",
            )
        }
    }
}
