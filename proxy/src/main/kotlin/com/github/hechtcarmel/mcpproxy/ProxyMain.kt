package com.github.hechtcarmel.mcpproxy

fun main(args: Array<String>) {
    val config = parseArgs(args)
    val restarter = IdeRestarter(config)
    val proxy = ProxyServer(config)

    val healthMonitor = HealthMonitor(config) { restarter.triggerRestart() }
    healthMonitor.start()

    if (config.parentPid != null) {
        ParentWatcher(config.parentPid, config.parentPollIntervalMs).start()
    }

    proxy.start()

    Runtime.getRuntime().addShutdownHook(Thread {
        proxy.close()
        healthMonitor.close()
        restarter.shutdown()
    })

    Thread.currentThread().join()
}

internal fun parseArgs(args: Array<String>): ProxyConfig {
    var listenPort = 29170
    var targetPort = 29270
    var parentPid: Long? = null
    var ideRestartCmd: String? = null
    var killThreshold = 120_000L
    var retryBudget = 40_000L

    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--listen" -> listenPort = args[++i].toInt()
            "--target" -> targetPort = args[++i].toInt()
            "--parent-pid" -> parentPid = args[++i].toLong()
            "--ide-restart-cmd" -> ideRestartCmd = args[++i]
            "--kill-threshold" -> killThreshold = args[++i].toLong() * 1000
            "--retry-budget" -> retryBudget = args[++i].toLong() * 1000
            else -> System.err.println("Unknown argument: ${args[i]}")
        }
        i++
    }

    return ProxyConfig(
        listenPort = listenPort,
        targetPort = targetPort,
        parentPid = parentPid,
        ideRestartCmd = ideRestartCmd,
        killThresholdMs = killThreshold,
        retryBudgetMs = retryBudget,
    )
}
