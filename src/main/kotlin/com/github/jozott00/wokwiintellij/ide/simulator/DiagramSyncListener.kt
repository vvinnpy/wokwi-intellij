package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.ide.services.IntelliJUserNotifier
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import java.nio.file.Files
import java.nio.file.Path

/** Persists `diagram.json` edits from the embedded visual editor and opens Wokwi docs links. */
class DiagramSyncListener(
    private val diagramPath: () -> Path?,
    private val userNotifier: UserNotifier = IntelliJUserNotifier,
) : WokwiSession.Listener {

    override fun onDiagramChange(diagram: String) {
        val path = diagramPath() ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                path.parent?.let(Files::createDirectories)
                Files.writeString(path, diagram)
            }.onFailure { error ->
                userNotifier.error("Wokwi: failed to save diagram.json", error.message ?: "Unknown error")
            }
        }
    }

    override fun onDiagramEditAsTextRequested() {
        userNotifier.info("Wokwi: diagram editor", "Open diagram.json in the editor to switch to text mode.")
    }

    override fun onOpenWokwiUrl(path: String?, subdomain: String?) {
        if (path == null) return
        val host = subdomain?.let { "$it.wokwi.com" } ?: "wokwi.com"
        BrowserUtil.browse("https://$host$path")
    }
}
