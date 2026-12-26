package com.github.jozott00.wokwiintellij.ide.execution.processHandler

import com.github.jozott00.wokwiintellij.core.session.WokwiSession
import com.github.jozott00.wokwiintellij.ide.simulator.WokwiSessionController
import com.github.jozott00.wokwiintellij.ide.simulator.SimExitCode
import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.io.OutputStream

class WokwiRunProcessHandler(project: Project): WokwiProcessHandler(), WokwiSession.Listener {

    private val projectService: WokwiSessionController = project.service()
    private val ansiEscapeDecoder = AnsiEscapeDecoder()
    private val consoleInput = WokwiConsoleInputStream { bytes -> projectService.sendConsoleInput(this, bytes) }

    override fun destroyProcessImpl() {
        consoleInput.close()
        projectService.stopSimulator()
        notifyProcessTerminated(0)
    }

    override fun detachProcessImpl() {
        consoleInput.close()
        notifyProcessDetached()
    }

    override fun detachIsDefault(): Boolean = false

    override fun getProcessInput(): OutputStream = consoleInput

    private val utf8Decoder = Utf8StreamDecoder()

    override fun onUartData(bytes: ByteArray, part: String?) {
        if (bytes.isEmpty()) return
        notifyConsoleText(utf8Decoder.decode(bytes))
    }

    override fun onChipOutput(chipName: String, message: String) {
        notifyConsoleText("[$chipName] $message\n")
    }

    override fun onShutdown(exitCode: SimExitCode) {
        consoleInput.close()
        if (!isProcessTerminated) {
            notifyProcessTerminated(exitCode.int)
        }
    }

    private fun notifyConsoleText(text: String) {
        ansiEscapeDecoder.escapeText(text, ProcessOutputTypes.STDOUT) { decodedText, contentType ->
            notifyTextAvailable(decodedText, contentType)
        }
    }
}
