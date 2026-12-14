package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettings

object ProxySettings {

    private const val PORT_OFFSET = 100

    fun effectiveIdePort(): Int {
        val settings = McpSettings.getInstance()
        return if (settings.proxyEnabled) {
            settings.serverPort + PORT_OFFSET
        } else {
            settings.serverPort
        }
    }

    fun proxyPort(): Int = McpSettings.getInstance().serverPort

    fun isEnabled(): Boolean = McpSettings.getInstance().proxyEnabled
}
