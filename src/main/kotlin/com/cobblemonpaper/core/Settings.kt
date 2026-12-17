package com.cobblemonpaper.core

import org.bukkit.configuration.ConfigurationSection

data class GeneralSettings(
    val debug: Boolean = false
) {
    companion object {
        fun parse(yaml: ConfigurationSection): GeneralSettings = GeneralSettings(
            debug = yaml.getBoolean("general.debug", false)
        )
    }
}
