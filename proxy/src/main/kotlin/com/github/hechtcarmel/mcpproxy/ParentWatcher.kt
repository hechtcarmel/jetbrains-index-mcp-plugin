package com.github.hechtcarmel.mcpproxy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

class ParentWatcher(
    private val parentPid: Long,
    private val pollIntervalMs: Long = 5_000,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun start() {
        scope.launch {
            while (isActive) {
                delay(pollIntervalMs)
                val alive = ProcessHandle.of(parentPid)
                    .map { it.isAlive }
                    .orElse(false)
                if (!alive) {
                    exitProcess(0)
                }
            }
        }
    }

    fun stop() {
        scope.cancel()
    }

    companion object {
        fun isParentAlive(pid: Long): Boolean =
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }
}
