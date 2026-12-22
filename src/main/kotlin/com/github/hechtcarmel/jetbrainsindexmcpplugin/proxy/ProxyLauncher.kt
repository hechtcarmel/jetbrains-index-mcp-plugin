package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettings
import com.intellij.openapi.diagnostic.logger
import java.io.File
import java.util.concurrent.TimeUnit

class ProxyLauncher {

    @Volatile
    var intentionallyStopped = false
        private set

    @Volatile
    private var process: Process? = null

    companion object {
        private val LOG = logger<ProxyLauncher>()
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
        )

        if (settings.proxyRestartEnabled) {
            cmd += listOf("--parent-pid", ProcessHandle.current().pid().toString())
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
                LOG.info("IDE restart enabled but launch command unavailable — kill-only mode")
            }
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

    private fun findProxyJar(): File? {
        val classUrl = this::class.java.protectionDomain?.codeSource?.location ?: return null
        val pluginJar = File(classUrl.toURI())
        val pluginDir = pluginJar.parentFile?.parentFile ?: return null
        val proxyDir = pluginDir.resolve("proxy")
        return proxyDir.listFiles()
            ?.find { it.name.startsWith("proxy-") && it.name.endsWith("-all.jar") }
    }
}
