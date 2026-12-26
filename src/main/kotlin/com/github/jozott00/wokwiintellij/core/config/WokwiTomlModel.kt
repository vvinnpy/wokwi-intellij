package com.github.jozott00.wokwiintellij.core.config

import kotlinx.serialization.Serializable

/**
 * Top-level `wokwi.toml` model.
 */
@Serializable
data class WokwiTomlConfig(
    val wokwi: WokwiTomlTable,
    val chip: List<CustomChipTomlTable> = emptyList(),
)

/**
 * Required simulator configuration from the `[wokwi]` TOML table.
 */
@Serializable
data class WokwiTomlTable(
    val version: Int,
    /** Optional debug symbols; the official Wokwi TOML spec does not require it. */
    val elf: String? = null,
    val firmware: String,
    val gdbServerPort: Int? = null,
    /** Optional local TCP serial port for mpremote; mirrors the VS Code Wokwi extension setting. */
    val rfc2217ServerPort: Int? = null,
    /** Optional logic-analyzer dump file written when the simulation stops (VS Code: `wokwi.toml` `vcdFile`). */
    val vcdFile: String? = null,
)

/**
 * Custom chip entry from a `[[chip]]` TOML table.
 */
@Serializable
data class CustomChipTomlTable(
    val name: String,
    val binary: String,
)
