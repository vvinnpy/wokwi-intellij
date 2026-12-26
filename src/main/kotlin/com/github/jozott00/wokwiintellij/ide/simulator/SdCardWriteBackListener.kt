package com.github.jozott00.wokwiintellij.ide.simulator

import com.github.jozott00.wokwiintellij.core.config.SdCardSource
import com.github.jozott00.wokwiintellij.core.model.SdCardSimulationConfig
import com.github.jozott00.wokwiintellij.core.protocol.InboundMessage
import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.ide.services.IntelliJUserNotifier
import com.github.jozott00.wokwiintellij.services.UserNotifier
import com.intellij.openapi.application.ApplicationManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * Persists SD card contents offered by Wokwi in `sdcard:export` when `[[sdcard]].writeback = true`.
 *
 * The frontend encodes the image and file contents as base64 strings (`u3` in wcode), so binary data survives
 * the JSON-based JCEF bridge without any wrapper changes.
 */
class SdCardWriteBackListener(
    private val cards: () -> List<SdCardSimulationConfig>,
    private val userNotifier: UserNotifier = IntelliJUserNotifier,
) : WokwiSession.Listener {

    override fun onSdCardExport(message: InboundMessage.SdCardExport) {
        val card = cards().let { list ->
            if (list.size == 1) list.first()
            else list.firstOrNull { it.part == message.part }
        } ?: return

        if (message.error != null) {
            userNotifier.warning("Wokwi: SD card export failed", message.error)
            return
        }
        if (!card.writeback) return
        if (card.source == SdCardSource.IMAGE && message.image == null) return
        if (card.source == SdCardSource.FOLDER && message.files == null) return

        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching {
                when (card.source) {
                    SdCardSource.IMAGE -> {
                        val bytes = Base64.getDecoder().decode(message.image)
                        card.path.parent?.let(Files::createDirectories)
                        Files.write(card.path, bytes)
                        "Wrote SD card image ${card.path.fileName}"
                    }
                    SdCardSource.FOLDER -> writeFolder(card.path, message.files.orEmpty())
                }
            }.onSuccess { summary ->
                userNotifier.info("Wokwi: SD card written back", summary)
            }.onFailure { error ->
                userNotifier.error("Wokwi: SD card writeback failed", error.message ?: "Unknown error")
            }
        }
    }

    private fun writeFolder(root: Path, files: List<InboundMessage.SdCardExportedFile>): String {
        Files.createDirectories(root)
        // Remove files that were deleted inside the simulation, keeping the directory structure itself.
        val incomingNames = files.map { it.name }.toSet()
        if (Files.isDirectory(root)) {
            Files.walk(root).use { stream ->
                stream.filter { Files.isRegularFile(it) }
                    .filter { !incomingNames.contains(root.relativize(it).toString().replace('\\', '/')) }
                    .forEach { Files.deleteIfExists(it) }
            }
        }
        files.forEach { entry ->
            val relative = entry.name.replace('\\', '/')
            require(relative.split('/').none { it.isBlank() || it == ".." }) {
                "Unsafe SD card file name: ${entry.name}"
            }
            val target = root.resolve(relative).normalize()
            require(target.startsWith(root.normalize())) { "Unsafe SD card path: ${entry.name}" }
            target.parent?.let(Files::createDirectories)
            Files.write(target, Base64.getDecoder().decode(entry.content))
        }
        return "Synced ${files.size} files to ${root.fileName ?: root}"
    }
}
