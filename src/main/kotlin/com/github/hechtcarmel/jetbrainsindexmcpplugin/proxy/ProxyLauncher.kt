package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettings
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import java.util.concurrent.TimeUnit

class ProxyLauncher {

    @Volatile
    var intentionallyStopped = false
        private set

    @Volatile
    private var process: Process? = null

    companion object {
        private val LOG = logger<ProxyLauncher>()
        private val PLUGIN_ID = PluginId.getId("com.github.hechtcarmel.jetbrains-index-mcp-plugin")
    }

    fun start() {
        intentionallyStopped = false
        val settings = McpSettings.getInstance()
        val proxyPort = settings.serverPort
        val idePort = proxyPort + 100
        val javaHome = System.getProperty("java.home")
        val javaCmd = "$javaHome/bin/java"

        val proxyJar = findProxyJar() ?: run {
            LOG.warn("Proxy jar not found in plugin distribution")
            return
        }

        val cmd = mutableListOf(
            javaCmd, "-jar", proxyJar.toString(),
            "--listen", proxyPort.toString(),
            "--target", idePort.toString(),
            "--parent-pid", ProcessHandle.current().pid().toString(),
        )

        val launchCmd = ProcessHandle.current().info().command().orElse(null)
        val launchArgs = ProcessHandle.current().info().arguments().orElse(null)
        if (launchCmd != null) {
            val fullCmd = if (launchArgs != null) {
                "$launchCmd ${launchArgs.joinToString(" ")}"
            } else {
                launchCmd
            }
            cmd += listOf("--ide-restart-cmd", fullCmd)
        } else {
            LOG.info("Could not capture IDE launch command — proxy will run in buffering-only mode")
        }

        LOG.info("Starting proxy: ${cmd.joinToString(" ")}")
        process = ProcessBuilder(cmd)
            .inheritIO()
            .start()
    }

    fun stop() {
        intentionallyStopped = true
        val p = process ?: return
        p.destroy()
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
        }
        process = null
    }

    fun isAlive(): Boolean = process?.isAlive == true

    private fun findProxyJar(): java.io.File? {
        val plugin = PluginManagerCore.getPlugin(PLUGIN_ID) ?: return null
        val pluginDir = plugin.pluginPath.toFile()
        return pluginDir.resolve("lib").listFiles()
            ?.find { it.name.startsWith("proxy-") && it.name.endsWith("-all.jar") }
    }
}
