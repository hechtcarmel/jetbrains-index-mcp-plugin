package com.github.hechtcarmel.mcpproxy

data class ProxyConfig(
    val listenPort: Int,
    val targetPort: Int,
    val listenHost: String = "127.0.0.1",
    val targetHost: String = "127.0.0.1",
    val parentPid: Long? = null,
    val ideRestartCmd: String? = null,
    val killThresholdMs: Long = 120_000,
    val retryBudgetMs: Long = 25_000,
    val healthPollIntervalMs: Long = 10_000,
    val healthPollTimeoutMs: Long = 5_000,
    val parentPollIntervalMs: Long = 5_000,
    val startupGracePeriodMs: Long = 30_000,
)
