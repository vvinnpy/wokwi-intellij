package com.github.jozott00.wokwiintellij

object WokwiConstants {
    const val WOWKI_PLUGIN_SERVICE_NAME = "WokwiIntellij"
    const val TOOL_WINDOW_SIM_ID = "Wokwi Simulator"
    const val WOKWI_CONFIG_FILE = "wokwi.toml"
    const val WOKWI_DIAGRAM_FILE = "diagram.json"
    const val WOKWI_DEFAULT_CONFIG_VERSION = "1"
    const val WOKWI_LICENCE_STORE_KEY = "WokwiLicense"
    /**
     * Version reported to `https://wokwi.com/vscode/wcode?v=...` and to the license request page.
     *
     * Wokwi serves the same simulator frontend for every `v` value; this is the extension-compatibility version the
     * frontend reads (for example to disable its built-in VCD auto-download for hosts >= 3.2.0). Keeping it aligned
     * with the official VS Code extension avoids being treated as an old host if Wokwi adds new version gates.
     */
    const val WOKWI_WCODE_VERSION = "5.0.1"

}