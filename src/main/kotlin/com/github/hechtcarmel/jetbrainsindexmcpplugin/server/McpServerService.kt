package com.github.hechtcarmel.jetbrainsindexmcpplugin.server

import com.github.hechtcarmel.jetbrainsindexmcpplugin.McpBundle
import com.github.hechtcarmel.jetbrainsindexmcpplugin.McpConstants
import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
import com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy.ProxyLauncher
import com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy.ProxySettings
import com.github.hechtcarmel.jetbrainsindexmcpplugin.ServerStatusListener
import com.github.hechtcarmel.jetbrainsindexmcpplugin.server.mcp.McpServerFactory
import com.github.hechtcarmel.jetbrainsindexmcpplugin.server.mcp.McpToolDispatcher
import com.github.hechtcarmel.jetbrainsindexmcpplugin.server.transport.KtorMcpServer
import com.github.hechtcarmel.jetbrainsindexmcpplugin.server.transport.LegacySseTransports
import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettings
import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettingsConfigurable
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.ToolRegistry
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.util.Alarm
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Application-level service managing the MCP server infrastructure.
 *
 * This service manages:
 * - Embedded Ktor CIO server with configurable port
 * - Tool registry for MCP tools
 * - The MCP Kotlin SDK server factory that turns the registry into a protocol server
 * - Legacy SSE transport bookkeeping
 * - Coroutine scope for non-blocking tool execution
 *
 * Serves Streamable HTTP (primary) and legacy HTTP+SSE for older MCP clients.
 */
@Service(Service.Level.APP)
class McpServerService(
    private val coroutineScope: CoroutineScope
) : Disposable {

    private val toolRegistry: ToolRegistry = ToolRegistry()
    private val serverFactory: McpServerFactory
    private val legacySseTransports: LegacySseTransports = LegacySseTransports()
    private val serverEpoch: McpServerEpoch = McpServerEpoch.shared
    private val symbolIdRegistry: SymbolIdRegistry = SymbolIdRegistry.getInstance()
    private val paginationService: PaginationService =
        ApplicationManager.getApplication().getService(PaginationService::class.java)


    private val hierarchyContinuationRegistry: HierarchyContinuationRegistry =
        HierarchyContinuationRegistry.getInstance()

    // Written under the instance monitor (startServer/stopServer), read lock-free from
    // status accessors on arbitrary threads — hence @Volatile.
    @Volatile private var ktorServer: KtorMcpServer? = null
    @Volatile private var serverError: ServerError? = null

    // Watchdog: restarts the server if it stops unexpectedly.
    // The reactive path (ApplicationStopped event) fires immediately; the safety-net
    // alarm is a backup in case the reactive signal is missed.
    @Volatile private var isShuttingDown = false
    @Volatile private var restartAttempts = 0
    private val watchdogAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    @Volatile private var proxyLauncher: Any? = null

    companion object {
        private val LOG = logger<McpServerService>()
        private const val WATCHDOG_INTERVAL_MS = 30_000
        private val RESTART_BACKOFF_MS = listOf(5_000, 15_000, 30_000)

        fun getInstance(): McpServerService = service()
    }

    /**
     * Represents a server error state.
     */
    data class ServerError(
        val message: String,
        val port: Int? = null
    )

    @Volatile
    var isInitialized: Boolean = false
        private set

    init {
        LOG.info("Initializing MCP Server Service (Protocol: ${McpConstants.MCP_PROTOCOL_VERSION})")
        serverFactory = McpServerFactory(toolRegistry, McpToolDispatcher(toolRegistry))
        if (shouldStartServer()) {
            coroutineScope.launch { initialize() }
        } else {
            LOG.info("Skipping MCP Server auto-start in unit test mode")
        }
    }

    @Synchronized
    fun initialize() {
        if (isInitialized) return

        LOG.info("Performing deferred MCP Server initialization")

        toolRegistry.registerBuiltInTools()

        isInitialized = true
        val startServer = shouldStartServer()
        if (startServer) {
            EdtHeartbeatService.getInstance()
            val settings = McpSettings.getInstance()
            val port = ProxySettings.effectiveIdePort()
            val host = settings.serverHost
            startServer(host, port)
            if (ProxySettings.isEnabled()) {
                val launcher = ProxyLauncher()
                proxyLauncher = launcher
                launcher.start()
                LOG.info("MCP Server Service initialized with Ktor CIO server + proxy")
            } else {
                LOG.info("MCP Server Service initialized with Ktor CIO server")
            }
        } else {
            LOG.info("Initialized MCP tool metadata without starting server in unit test mode")
        }
    }

    private fun shouldStartServer(): Boolean {
        val application = ApplicationManager.getApplication()
        return !application.isUnitTestMode
    }

    /**
     * Starts the MCP server on the specified port.
     *
     * Synchronized (together with [stopServer]) so concurrent restarts — the init coroutine,
     * a settings apply, and the watchdog alarm — cannot interleave stop-then-start: without
     * the monitor, two racing calls can both bind an engine and the one that loses the
     * [ktorServer] write stays bound but unreachable for the rest of the IDE session.
     * Nothing executed under the monitor waits on the EDT (notifications and status updates
     * are posted via invokeLater), and the Ktor stop/bind calls are bounded.
     *
     * @param host The host to bind to
     * @param port The port to listen on
     * @return The result of the start operation
     */
    @Synchronized
    fun startServer(host: String, port: Int): KtorMcpServer.StartResult {
        watchdogAlarm.cancelAllRequests()
        val previousError = serverError
        stopServer()

        LOG.info("Starting MCP Server on $host:$port")

        val server = KtorMcpServer(
            port = port,
            host = host,
            serverFactory = serverFactory,
            legacySseTransports = legacySseTransports,
            coroutineScope = coroutineScope,
            onUnexpectedStop = { scheduleRestart() },
            healthProvider = {
                val heartbeat = EdtHeartbeatService.getInstance()
                val agoMs = heartbeat.msSinceLastHeartbeat()
                agoMs to (agoMs < EdtHeartbeatService.UNRESPONSIVE_THRESHOLD_MS)
            },
            toolMetadataProvider = {
                val tools = toolRegistry.getAllTools().map { it.name to it.retryable }
                tools to ErrorMessages.EDT_UNRESPONSIVE_PREFIX
            }
        )

        val startResult = try {
            server.start()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: CancellationException) {
            // Ktor CIO can surface an engine-side bind failure as a thrown
            // JobCancellationException with no BindException in its cause chain. Letting it
            // escape would kill the calling coroutine with no serverError recorded and no
            // notification shown.
            KtorMcpServer.StartResult.Error(e.message ?: "Server start was cancelled", e)
        }

        val result = when (startResult) {
            is KtorMcpServer.StartResult.Success -> {
                ktorServer = server
                serverError = null
                LOG.info("MCP Server started successfully on $host:$port")
                scheduleWatchdog()
                startResult
            }
            is KtorMcpServer.StartResult.PortInUse -> {
                // The failed instance may hold a partially-started application; stop it so it
                // is not abandoned with live monitor subscriptions.
                server.stop()
                val newError = ServerError("Port $port is already in use", port)
                // Only notify on a new failure — the watchdog retries below, and a permanent
                // conflict (e.g. a second IDE of the same type) must not balloon on every retry.
                if (previousError?.message != newError.message) {
                    showErrorNotification(
                        McpBundle.message("notification.serverPortInUse.title"),
                        McpBundle.message("notification.serverPortInUse.content", port, host)
                    )
                }
                serverError = newError
                // Keep the safety-net watchdog armed so a transient bind failure self-heals
                // instead of leaving the server down for the rest of the IDE session.
                scheduleWatchdog()
                startResult
            }
            is KtorMcpServer.StartResult.Error -> {
                server.stop()
                val newError = ServerError(startResult.message)
                LOG.warn("Failed to start MCP Server: ${startResult.message}", startResult.cause)
                if (previousError?.message != newError.message) {
                    showErrorNotification(
                        McpBundle.message("notification.serverStartFailed.title"),
                        McpBundle.message("notification.serverStartFailed.content", startResult.message)
                    )
                }
                serverError = newError
                scheduleWatchdog()
                startResult
            }
        }

        // Notify listeners that server status changed
        notifyStatusChanged()

        return result
    }

    /**
     * Notifies all listeners that the server status has changed.
     */
    private fun notifyStatusChanged() {
        ApplicationManager.getApplication().invokeLater({
            ApplicationManager.getApplication().messageBus
                .syncPublisher(McpConstants.SERVER_STATUS_TOPIC)
                .serverStatusChanged()
        }, ModalityState.any())
    }

    /**
     * Stops the MCP server.
     *
     * Synchronized with [startServer] so a stop can never interleave with a concurrent
     * restart's stop-then-start sequence. All handle registries cross one atomic epoch boundary:
     * old in-flight requests are rejected, and new requests cannot start until every cache is
     * clear.
     */
    @Synchronized
    fun stopServer() {
        ktorServer?.stop()
        ktorServer = null
        serverEpoch.advanceAndReset {
            symbolIdRegistry.clearForSessionReset()
            paginationService.clearForSessionReset()
            hierarchyContinuationRegistry.clearForSessionReset()
        }
    }

    /**
     * Restarts the MCP server on a new host/port.
     *
     * @param newHost The new host to bind to
     * @param newPort The new port to listen on
     * @return The result of the restart operation
     */
    fun restartServer(newHost: String, newPort: Int): KtorMcpServer.StartResult {
        LOG.info("Restarting MCP Server on $newHost:$newPort")
        return startServer(newHost, newPort)
    }

    /**
     * Returns whether the server is currently running.
     */
    fun isServerRunning(): Boolean = ktorServer?.isRunning() == true

    /**
     * Returns the current server error, if any.
     */
    fun getServerError(): ServerError? = serverError

    fun getToolRegistry(): ToolRegistry = toolRegistry

    /** Number of open legacy SSE streams. Exposed for diagnostics. */
    fun getActiveSseSessionCount(): Int = legacySseTransports.activeSessionCount()

    /**
     * Returns the Streamable HTTP endpoint URL for MCP connections (primary transport).
     * Clients should use this URL for the MCP 2025-03-26 Streamable HTTP transport.
     *
     * @return The server URL, or null if server is not running
     */
    fun getServerUrl(): String? {
        if (ktorServer == null || serverError != null) return null
        val settings = McpSettings.getInstance()
        val port = settings.serverPort
        val host = settings.serverHost
        return "http://$host:$port${McpConstants.STREAMABLE_HTTP_ENDPOINT_PATH}"
    }

    /**
     * Returns the legacy SSE endpoint URL for older MCP clients (2024-11-05 transport).
     *
     * @return The SSE URL, or null if server is not running
     */
    fun getLegacySseUrl(): String? {
        if (ktorServer == null || serverError != null) return null
        val settings = McpSettings.getInstance()
        val port = settings.serverPort
        val host = settings.serverHost
        return "http://$host:$port${McpConstants.SSE_ENDPOINT_PATH}"
    }

    /**
     * Returns the configured server port.
     */
    fun getServerPort(): Int = McpSettings.getInstance().serverPort

    /**
     * Returns information about the server status.
     */
    fun getServerInfo(): ServerStatusInfo {
        val settings = McpSettings.getInstance()
        val port = settings.serverPort
        val host = settings.serverHost
        val isRunning = isServerRunning()
        return ServerStatusInfo(
            name = McpConstants.SERVER_NAME,
            version = McpConstants.getServerVersion(),
            protocolVersion = McpConstants.MCP_PROTOCOL_VERSION,
            streamableHttpUrl = if (isRunning) "http://$host:$port${McpConstants.STREAMABLE_HTTP_ENDPOINT_PATH}" else "Server not running",
            legacySseUrl = if (isRunning) "http://$host:$port${McpConstants.SSE_ENDPOINT_PATH}" else "Server not running",
            postUrl = "http://$host:$port${McpConstants.MCP_ENDPOINT_PATH}",
            port = port,
            registeredTools = toolRegistry.getAllTools().size,
            error = serverError?.message,
            isRunning = isRunning
        )
    }

    /**
     * Shows an error notification with an action to open settings.
     */
    private fun showErrorNotification(title: String, content: String) {
        val application = ApplicationManager.getApplication()
        if (application.isHeadlessEnvironment) return
        application.invokeLater({
            NotificationGroupManager.getInstance()
                .getNotificationGroup(McpConstants.NOTIFICATION_GROUP_ID)
                .createNotification(
                    title,
                    content,
                    NotificationType.ERROR
                )
                .addAction(object : NotificationAction(McpBundle.message("notification.action.openSettings")) {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        ShowSettingsUtil.getInstance().showSettingsDialog(null, McpSettingsConfigurable::class.java)
                        notification.expire()
                    }
                })
                .notify(null)
        }, ModalityState.any())
    }

    private fun scheduleRestart() {
        if (isShuttingDown) return
        val delayMs = RESTART_BACKOFF_MS.getOrElse(restartAttempts) { RESTART_BACKOFF_MS.last() }.toLong()
        restartAttempts++
        LOG.warn("Scheduling MCP Server restart in ${delayMs}ms (attempt $restartAttempts)")
        watchdogAlarm.addRequest({
            if (!isShuttingDown) {
                val settings = McpSettings.getInstance()
                val result = startServer(settings.serverHost, ProxySettings.effectiveIdePort())
                if (result is KtorMcpServer.StartResult.Success) {
                    restartAttempts = 0
                    LOG.info("watchdog: MCP Server restarted successfully")
                    scheduleWatchdog()
                } else {
                    LOG.warn("watchdog: MCP Server restart failed ($result) — will retry")
                    scheduleRestart()
                }
            }
        }, delayMs)
    }

    private fun scheduleWatchdog() {
        if (isShuttingDown) return
        watchdogAlarm.addRequest({
            if (!isShuttingDown && isInitialized) {
                val launcher = proxyLauncher as? ProxyLauncher
                val proxyDead = launcher != null &&
                    ProxySettings.isEnabled() && !launcher.isAlive() && !launcher.intentionallyStopped

                if (proxyDead) {
                    LOG.warn("watchdog: Proxy process died — relaunching")
                    launcher?.start()
                }

                if (!isServerRunning()) {
                    LOG.warn("watchdog: MCP Server not running — triggering restart")
                    scheduleRestart()
                } else {
                    scheduleWatchdog()
                }
            }
        }, WATCHDOG_INTERVAL_MS.toLong())
    }

    fun enableProxy() {
        val settings = McpSettings.getInstance()
        val host = settings.serverHost
        val idePort = settings.serverPort + 100

        LOG.info("Enabling proxy: restarting server on internal port $idePort")
        startServer(host, idePort)

        val launcher = ProxyLauncher()
        proxyLauncher = launcher
        launcher.start()
        LOG.info("Proxy process started")
    }

    fun restartProxy() {
        val oldLauncher = proxyLauncher as? ProxyLauncher ?: return
        LOG.info("Restarting proxy to pick up new configuration")
        oldLauncher.stop()
        val newLauncher = ProxyLauncher()
        proxyLauncher = newLauncher
        newLauncher.start()
    }

    internal fun getProxyLauncherForTest(): Any? = proxyLauncher

    fun disableProxy() {
        val launcher = proxyLauncher as? ProxyLauncher
        if (launcher != null) {
            LOG.info("Disabling proxy: stopping proxy process")
            launcher.stop()
            proxyLauncher = null
        }

        val settings = McpSettings.getInstance()
        val host = settings.serverHost
        val port = settings.serverPort

        LOG.info("Restarting server on well-known port $port")
        startServer(host, port)
    }

    override fun dispose() {
        LOG.info("Disposing MCP Server Service")
        isShuttingDown = true
        watchdogAlarm.cancelAllRequests()
        (proxyLauncher as? ProxyLauncher)?.stop()
        proxyLauncher = null
        stopServer()
    }
}

/**
 * Data class containing server status information.
 */
data class ServerStatusInfo(
    val name: String,
    val version: String,
    val protocolVersion: String,
    val streamableHttpUrl: String,
    val legacySseUrl: String,
    val postUrl: String,
    val port: Int,
    val registeredTools: Int,
    val error: String? = null,
    val isRunning: Boolean = true
)
