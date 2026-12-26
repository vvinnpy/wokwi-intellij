package com.github.jozott00.wokwiintellij.core.config

import kotlinx.serialization.Serializable

/**
 * Top-level `wokwi.toml` model.
 */
@Serializable
data class WokwiTomlConfig(
    val wokwi: WokwiTomlTable,
    val chip: List<CustomChipTomlTable> = emptyList(),
    /** Multi-board configuration; when present, `[wokwi]` must not contain board-specific fields. */
    val mcu: List<McuTomlTable> = emptyList(),
    /** SD card mounts from `[[sdcard]]` TOML tables. */
    val sdcard: List<SdCardTomlTable> = emptyList(),
    /** Optional IoT gateway configuration from `[net]`. */
    val net: NetTomlTable? = null,
)

/**
 * Required simulator configuration from the `[wokwi]` TOML table.
 */
@Serializable
data class WokwiTomlTable(
    val version: Int,
    /** Optional debug symbols; the official Wokwi TOML spec does not require it. */
    val elf: String? = null,
    /** Firmware path for single-board projects; omitted when `[[mcu]]` is used. */
    val firmware: String? = null,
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

/** One simulated board from a `[[mcu]]` TOML table. */
@Serializable
data class McuTomlTable(
    val part: String,
    val firmware: String,
    val elf: String? = null,
    val gdbServerPort: Int? = null,
    val rfc2217ServerPort: Int? = null,
)

/** One SD card mount from a `[[sdcard]]` TOML table. */
@Serializable
data class SdCardTomlTable(
    val part: String? = null,
    val folder: String? = null,
    val image: String? = null,
    val size: String? = null,
    val writeback: Boolean = false,
)

/** IoT gateway configuration from `[net]`. */
@Serializable
data class NetTomlTable(
    val gateway: String? = null,
    val forward: List<NetForwardTomlTable> = emptyList(),
)

/** One TCP port-forward entry from `[[net.forward]]`. */
@Serializable
data class NetForwardTomlTable(
    val local: String,
    val remote: String,
)
