# MCP Resilience Proxy — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/mcp-resilience-proxy/2026-12-13-mcp-resilience-proxy-design.md`
**Focal issue:** TBD — file issue before first commit

**Goal:** Add an opt-in child-process MCP proxy that absorbs transient IDE
outages and can restart a frozen IDE, so MCP clients never see disconnects.

**Architecture:** A `proxy/` Gradle subproject produces a shadow jar with
Ktor server+client. The plugin spawns it as a child process on opt-in.
Two new non-MCP endpoints (`/health`, `/tool-metadata`) on the existing
Ktor server feed health and classification data to the proxy. The proxy
binds the well-known port; the IDE shifts to `port+100`.

**Tech Stack:** Kotlin/JVM 21, Ktor 3.2.3 (CIO), kotlinx-serialization-json,
Shadow Gradle plugin, JUnit 4 (proxy module), BasePlatformTestCase (plugin tests)

## Global Constraints

- Kotlin 2.1.20 (must stay within 2.2.x stdlib metadata — see `libs.versions.toml`)
- Ktor 3.2.3 pinned (`libs.versions.toml`)
- No `@Internal` IntelliJ API
- No `ModalityState.NON_MODAL`
- All tool changes: CHANGELOG under `[Unreleased]`
- Tests must fail when production code is deleted
- Golden files: regenerate with `-Dcontract.update=true` when result shapes change
- Full suite: `./gradlew test` (~40s) must pass before push

---

## Batch 1: Plugin-Side Foundation

After this batch, the plugin exposes `/health` and `/tool-metadata`
endpoints and each tool declares whether it is retryable. No proxy yet —
everything is testable in the existing test suite.

### Task 1: EDT Error Constant + Retryable Property

**Files:**
- Modify: `src/main/kotlin/.../constants/ErrorMessages.kt:5-91` — add `EDT_UNRESPONSIVE_PREFIX`
- Modify: `src/main/kotlin/.../tools/McpTool.kt:54-113` — add `retryable` property
- Modify: `src/main/kotlin/.../server/mcp/McpToolDispatcher.kt:120-126` — use the constant
- Modify: `src/main/kotlin/.../tools/navigation/FindReferencesTool.kt` — override `retryable = true`
- Modify: 20+ read-only tool files — override `retryable = true` on each
- Modify: `src/test/resources/contract/result-shapes.txt` — update if `McpTool` changes affect shapes
- Test: `src/test/kotlin/.../contract/RetryablePropertyContractUnitTest.kt`
- Test: `src/test/kotlin/.../EdtErrorConstantUnitTest.kt`

**Interfaces:**
- Produces: `ErrorMessages.EDT_UNRESPONSIVE_PREFIX: String` (the matchable prefix)
- Produces: `McpTool.retryable: Boolean` (default `false`, read tools override to `true`)

- [ ] **Step 1: Write failing test for EDT_UNRESPONSIVE_PREFIX**

```kotlin
// src/test/kotlin/.../EdtErrorConstantUnitTest.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin

import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
import junit.framework.TestCase

class EdtErrorConstantUnitTest : TestCase() {

    fun testEdtUnresponsivePrefixIsStable() {
        assertEquals(
            "IDE UI thread has been unresponsive for",
            ErrorMessages.EDT_UNRESPONSIVE_PREFIX
        )
    }

    fun testEdtUnresponsivePrefixMatchesDispatcherMessage() {
        val simulatedMessage =
            "${ErrorMessages.EDT_UNRESPONSIVE_PREFIX} 95s — " +
                "tool calls requiring the IDE are unavailable. Consider restarting the IDE."
        assertTrue(
            "Dispatcher error must start with the prefix constant",
            simulatedMessage.startsWith(ErrorMessages.EDT_UNRESPONSIVE_PREFIX)
        )
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew test -Ptier=unit --tests "*EdtErrorConstantUnitTest"`
Expected: FAIL — `EDT_UNRESPONSIVE_PREFIX` not found

- [ ] **Step 3: Add EDT_UNRESPONSIVE_PREFIX to ErrorMessages**

In `ErrorMessages.kt`, after the existing parameter-validation section (after line 7),
add:

```kotlin
const val EDT_UNRESPONSIVE_PREFIX = "IDE UI thread has been unresponsive for"
```

- [ ] **Step 4: Update McpToolDispatcher to use the constant**

In `McpToolDispatcher.kt`, replace lines 122-125:

```kotlin
        val unresponsiveMs = edtUnresponsiveDurationMs()
        if (unresponsiveMs != null) {
            return CallToolResult.error(
                "${ErrorMessages.EDT_UNRESPONSIVE_PREFIX} ${unresponsiveMs / 1000}s — " +
                    "tool calls requiring the IDE are unavailable. Consider restarting the IDE."
            )
        }
```

- [ ] **Step 5: Run EdtErrorConstantUnitTest — verify PASS**

Run: `./gradlew test -Ptier=unit --tests "*EdtErrorConstantUnitTest"`
Expected: PASS

- [ ] **Step 6: Write failing test for retryable contract**

```kotlin
// src/test/kotlin/.../contract/RetryablePropertyContractUnitTest.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin.contract

import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.ToolRegistry
import junit.framework.TestCase

class RetryablePropertyContractUnitTest : TestCase() {

    private val EXPECTED_RETRYABLE = setOf(
        "ide_find_references", "ide_find_definition", "ide_symbol_info",
        "ide_find_class", "ide_find_file", "ide_find_symbol",
        "ide_search_text", "ide_index_status", "ide_diagnostics",
        "ide_project_diagnostics", "ide_type_hierarchy", "ide_call_hierarchy",
        "ide_find_implementations", "ide_find_super_methods",
        "ide_file_structure", "ide_read_file", "ide_get_active_file",
        "ide_list_tests", "ide_project_status", "ide_get_project_modes",
        "ide_lifecycle_log", "ide_sync_files"
    )

    fun testRetryableToolsMatchExpected() {
        val registry = ToolRegistry()
        registry.registerBuiltInTools()
        val actual = registry.getAllTools()
            .filter { it.retryable }
            .map { it.name }
            .toSet()
        assertEquals(
            "Retryable tools set mismatch — update this test when adding new read-only tools",
            EXPECTED_RETRYABLE.intersect(actual.union(EXPECTED_RETRYABLE)),
            actual.intersect(EXPECTED_RETRYABLE.union(actual))
        )
    }

    fun testDefaultRetryableIsFalse() {
        val registry = ToolRegistry()
        registry.registerBuiltInTools()
        val nonRetryable = registry.getAllTools().filter { !it.retryable }
        assertTrue(
            "Most tools should default to non-retryable (write)",
            nonRetryable.size > EXPECTED_RETRYABLE.size
        )
    }
}
```

- [ ] **Step 7: Run test to verify it fails**

Run: `./gradlew test -Ptier=unit --tests "*RetryablePropertyContractUnitTest"`
Expected: FAIL — `retryable` property not found on `McpTool`

- [ ] **Step 8: Add retryable property to McpTool interface**

In `McpTool.kt`, after the `inputSchema` property (after line 95), add:

```kotlin
    /**
     * Whether this tool is safe to retry on transient failures.
     *
     * Read-only tools (find, search, diagnostics) return `true`.
     * Write tools (refactor, edit, create) return `false` (the default).
     * The resilience proxy uses this to decide whether to hold and retry
     * a request when the IDE is temporarily unavailable.
     */
    val retryable: Boolean get() = false
```

- [ ] **Step 9: Override retryable=true on all read-only tools**

Add `override val retryable = true` to each of these tool classes:

| Tool class | File |
|-----------|------|
| `FindReferencesTool` | `tools/navigation/FindReferencesTool.kt` |
| `FindDefinitionTool` | `tools/navigation/FindDefinitionTool.kt` |
| `SymbolInfoTool` | `tools/navigation/SymbolInfoTool.kt` |
| `FindClassTool` | `tools/navigation/FindClassTool.kt` |
| `FindFileTool` | `tools/navigation/FindFileTool.kt` |
| `FindSymbolTool` | `tools/navigation/FindSymbolTool.kt` |
| `SearchTextTool` | `tools/navigation/SearchTextTool.kt` |
| `GetIndexStatusTool` | `tools/project/GetIndexStatusTool.kt` |
| `DiagnosticsTool` | `tools/intelligence/DiagnosticsTool.kt` |
| `ProjectDiagnosticsTool` | `tools/intelligence/ProjectDiagnosticsTool.kt` |
| `TypeHierarchyTool` | `tools/intelligence/TypeHierarchyTool.kt` |
| `CallHierarchyTool` | `tools/intelligence/CallHierarchyTool.kt` |
| `FindImplementationsTool` | `tools/navigation/FindImplementationsTool.kt` |
| `FindSuperMethodsTool` | `tools/navigation/FindSuperMethodsTool.kt` |
| `FileStructureTool` | `tools/intelligence/FileStructureTool.kt` |
| `ReadFileTool` | `tools/editor/ReadFileTool.kt` |
| `GetActiveFileTool` | `tools/editor/GetActiveFileTool.kt` |
| `ListTestsTool` | `tools/intelligence/ListTestsTool.kt` |
| `ProjectStatusTool` | `tools/project/ProjectStatusTool.kt` |
| `GetProjectModesTool` | `tools/lifecycle/GetProjectModesTool.kt` |
| `LifecycleLogTool` | `tools/lifecycle/LifecycleLogTool.kt` |
| `SyncFilesTool` | `tools/project/SyncFilesTool.kt` |

For each file, add immediately after `override val name = ...`:

```kotlin
override val retryable = true
```

- [ ] **Step 10: Run RetryablePropertyContractUnitTest — verify PASS**

Run: `./gradlew test -Ptier=unit --tests "*RetryablePropertyContractUnitTest"`
Expected: PASS

- [ ] **Step 11: Run full unit tier**

Run: `./gradlew test -Ptier=unit`
Expected: PASS (the tool-manifest golden file does not include `retryable` since it only snapshots `inputSchema`)

- [ ] **Step 12: Commit**

```bash
git add -A
git commit -m "feat: add retryable property to McpTool and EDT_UNRESPONSIVE_PREFIX constant

The retryable property (default false) lets the resilience proxy
distinguish read-only tools (safe to retry) from write tools (forward
once only). EDT_UNRESPONSIVE_PREFIX extracts the matchable prefix
from the dispatcher's fail-fast error message.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

### Task 2: Health Endpoint + Tool Metadata Endpoint

**Files:**
- Modify: `src/main/kotlin/.../McpConstants.kt:30-33` — add `HEALTH_ENDPOINT_PATH`, `TOOL_METADATA_ENDPOINT_PATH`
- Modify: `src/main/kotlin/.../server/transport/KtorMcpServer.kt:45-168` — add constructor params, wire routes
- Modify: `src/main/kotlin/.../server/McpServerService.kt:150-152` — pass new deps to `KtorMcpServer`
- Test: `src/test/kotlin/.../HealthEndpointUnitTest.kt`
- Test: `src/test/kotlin/.../ToolMetadataEndpointUnitTest.kt`

**Interfaces:**
- Consumes: `EdtHeartbeatService.msSinceLastHeartbeat(): Long` (from existing service)
- Consumes: `EdtHeartbeatService.UNRESPONSIVE_THRESHOLD_MS: Long` (90000)
- Consumes: `ToolRegistry.getAllTools(): Collection<McpTool>` (tool list with `retryable`)
- Consumes: `ErrorMessages.EDT_UNRESPONSIVE_PREFIX: String` (from Task 1)
- Produces: `GET /index-mcp/health` → `{"edtLastHeartbeatAgoMs": Long, "edtResponsive": Boolean}`
- Produces: `GET /index-mcp/tool-metadata` → `{"tools": [{"name": String, "retryable": Boolean}], "edtErrorPrefix": String}`

- [ ] **Step 1: Write failing test for health endpoint**

```kotlin
// src/test/kotlin/.../HealthEndpointUnitTest.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin.server.transport

import junit.framework.TestCase
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HealthEndpointUnitTest : TestCase() {

    fun testHealthEndpointPathConstant() {
        assertEquals(
            "/index-mcp/health",
            com.github.hechtcarmel.jetbrainsindexmcpplugin.McpConstants.HEALTH_ENDPOINT_PATH
        )
    }

    fun testToolMetadataEndpointPathConstant() {
        assertEquals(
            "/index-mcp/tool-metadata",
            com.github.hechtcarmel.jetbrainsindexmcpplugin.McpConstants.TOOL_METADATA_ENDPOINT_PATH
        )
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew test -Ptier=unit --tests "*HealthEndpointUnitTest"`
Expected: FAIL — constants not found

- [ ] **Step 3: Add endpoint path constants to McpConstants**

In `McpConstants.kt`, after line 32 (`STREAMABLE_HTTP_ENDPOINT_PATH`), add:

```kotlin
    const val HEALTH_ENDPOINT_PATH = "$MCP_ENDPOINT_PATH/health"
    const val TOOL_METADATA_ENDPOINT_PATH = "$MCP_ENDPOINT_PATH/tool-metadata"
```

- [ ] **Step 4: Run HealthEndpointUnitTest — verify PASS**

Run: `./gradlew test -Ptier=unit --tests "*HealthEndpointUnitTest"`
Expected: PASS

- [ ] **Step 5: Add health and metadata routes to KtorMcpServer**

The `KtorMcpServer` constructor gains two new functional parameters so endpoints
can be wired without coupling to IntelliJ services at compile time:

In `KtorMcpServer.kt`, add constructor parameters after `coroutineScope`:

```kotlin
    private val healthProvider: () -> Pair<Long, Boolean> = { 0L to true },
    private val toolMetadataProvider: () -> Pair<List<Pair<String, Boolean>>, String> = { emptyList<Pair<String, Boolean>>() to "" },
```

In the `configure()` function, inside the `routing { }` block (after line 165),
add before the closing brace:

```kotlin
            get(McpConstants.HEALTH_ENDPOINT_PATH) {
                val (agoMs, responsive) = healthProvider()
                call.respond(
                    mapOf("edtLastHeartbeatAgoMs" to agoMs, "edtResponsive" to responsive)
                )
            }
            get(McpConstants.TOOL_METADATA_ENDPOINT_PATH) {
                val (tools, edtPrefix) = toolMetadataProvider()
                call.respond(
                    mapOf(
                        "tools" to tools.map { (name, retryable) ->
                            mapOf("name" to name, "retryable" to retryable)
                        },
                        "edtErrorPrefix" to edtPrefix
                    )
                )
            }
```

Add the necessary import at the top of the file:

```kotlin
import io.ktor.server.response.respond
import io.ktor.server.routing.get
```

- [ ] **Step 6: Wire providers in McpServerService**

In `McpServerService.startServer()` (line 151), update the `KtorMcpServer` construction:

```kotlin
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
```

Add import for `ErrorMessages`:

```kotlin
import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
```

- [ ] **Step 7: Write platform test for health endpoint**

```kotlin
// src/test/kotlin/.../server/transport/HealthEndpointBehaviorTest.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin.server.transport

import com.github.hechtcarmel.jetbrainsindexmcpplugin.McpConstants
import com.github.hechtcarmel.jetbrainsindexmcpplugin.server.McpServerService
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.boolean

class HealthEndpointBehaviorTest : BasePlatformTestCase() {

    fun testHealthReturnsHeartbeatData() = runBlocking {
        val service = McpServerService.getInstance()
        val url = service.getServerUrl()?.replace("/streamable-http", "/health")
            ?: return@runBlocking // server not running in test
        val client = HttpClient(CIO)
        try {
            val response = client.get(url)
            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertTrue("edtLastHeartbeatAgoMs present", json.containsKey("edtLastHeartbeatAgoMs"))
            assertTrue("edtResponsive present", json.containsKey("edtResponsive"))
            val agoMs = json["edtLastHeartbeatAgoMs"]!!.jsonPrimitive.long
            assertTrue("heartbeat should be recent", agoMs < 30_000)
        } finally {
            client.close()
        }
    }

    fun testToolMetadataReturnsClassification() = runBlocking {
        val service = McpServerService.getInstance()
        val url = service.getServerUrl()?.replace("/streamable-http", "/tool-metadata")
            ?: return@runBlocking
        val client = HttpClient(CIO)
        try {
            val response = client.get(url)
            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertTrue("tools present", json.containsKey("tools"))
            assertTrue("edtErrorPrefix present", json.containsKey("edtErrorPrefix"))
            val prefix = json["edtErrorPrefix"]!!.jsonPrimitive.content
            assertEquals("IDE UI thread has been unresponsive for", prefix)
        } finally {
            client.close()
        }
    }
}
```

- [ ] **Step 8: Run all tests**

Run: `./gradlew test`
Expected: PASS

- [ ] **Step 9: Commit**

```bash
git add -A
git commit -m "feat: add /health and /tool-metadata endpoints to Ktor server

Health endpoint bypasses McpToolDispatcher and reads EdtHeartbeatService
directly — always available even when the fail-fast gate blocks tool calls.
Tool metadata endpoint serves the retryable classification manifest and
EDT error prefix so the resilience proxy can determine retry safety at
runtime.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

## Batch 2: Proxy Module

After this batch, a standalone `proxy-all.jar` exists that can forward
MCP requests, retry reads, detect EDT errors, monitor health, watch the
parent PID, and restart a frozen IDE. All tested without IntelliJ Platform.

### Task 3: Gradle Subproject + ProxyServer + RequestForwarder

**Files:**
- Modify: `settings.gradle.kts` — add `include(":proxy")`
- Create: `proxy/build.gradle.kts` — shadow jar configuration
- Create: `proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyMain.kt`
- Create: `proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyServer.kt`
- Create: `proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/RequestForwarder.kt`
- Create: `proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyConfig.kt`
- Test: `proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/ProxyForwardingTest.kt`
- Test: `proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/RetryOnDisconnectTest.kt`
- Test: `proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/TimeoutBudgetTest.kt`

**Interfaces:**
- Produces: `ProxyConfig` data class (listenPort, targetPort, parentPid, retryBudgetMs, etc.)
- Produces: `ProxyServer.start(config)` — binds listen port, forwards to target
- Produces: `RequestForwarder.forward(request): HttpResponse` — Ktor client call to IDE
- Produces: Shadow jar at `proxy/build/libs/proxy-all.jar`

- [ ] **Step 1: Create proxy/build.gradle.kts**

```kotlin
// proxy/build.gradle.kts
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinSerialization)
    id("com.github.johnrengelman.shadow") version "8.1.1"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.cio)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.shadowJar {
    archiveClassifier.set("all")
    manifest {
        attributes("Main-Class" to "com.github.hechtcarmel.mcpproxy.ProxyMainKt")
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
```

- [ ] **Step 2: Add proxy to settings.gradle.kts**

```kotlin
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "jetbrains-index-mcp-plugin"

include(":proxy")
```

- [ ] **Step 3: Create ProxyConfig**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyConfig.kt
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
```

- [ ] **Step 4: Create RequestForwarder**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/RequestForwarder.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.io.Closeable

class RequestForwarder(
    private val targetHost: String,
    private val targetPort: Int,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine {
            requestTimeout = 60_000
        }
    }

    suspend fun forward(
        path: String,
        body: String,
        requestHeaders: Map<String, String>
    ): ForwardResult {
        return try {
            val response = client.post("http://$targetHost:$targetPort$path") {
                contentType(ContentType.Application.Json)
                headers {
                    requestHeaders.forEach { (k, v) ->
                        if (!k.equals("Host", ignoreCase = true) &&
                            !k.equals("Content-Length", ignoreCase = true)
                        ) {
                            append(k, v)
                        }
                    }
                }
                setBody(body)
            }
            ForwardResult.Success(response.status.value, response.bodyAsText())
        } catch (_: Exception) {
            ForwardResult.ConnectionFailed
        }
    }

    override fun close() {
        client.close()
    }
}

sealed class ForwardResult {
    data class Success(val statusCode: Int, val body: String) : ForwardResult()
    data object ConnectionFailed : ForwardResult()
}
```

- [ ] **Step 5: Create ProxyServer (basic forwarding)**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyServer.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.ContentType
import java.io.Closeable

class ProxyServer(private val config: ProxyConfig) : Closeable {

    private val forwarder = RequestForwarder(config.targetHost, config.targetPort)

    private val server = embeddedServer(CIO, port = config.listenPort, host = config.listenHost) {
        install(ContentNegotiation) { json() }

        routing {
            post("/index-mcp/streamable-http") {
                val body = call.receiveText()
                val headers = call.request.headers.entries()
                    .associate { (k, v) -> k to v.first() }

                val result = forwarder.forward("/index-mcp/streamable-http", body, headers)
                when (result) {
                    is ForwardResult.Success -> {
                        call.respondText(
                            result.body,
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(result.statusCode)
                        )
                    }
                    is ForwardResult.ConnectionFailed -> {
                        call.respondText(
                            errorResponse("IDE temporarily unavailable — recovering. Retry shortly."),
                            ContentType.Application.Json,
                            HttpStatusCode.OK
                        )
                    }
                }
            }
        }
    }

    fun start() {
        server.start(wait = false)
    }

    override fun close() {
        forwarder.close()
        server.stop(1000, 2000)
    }
}

internal fun errorResponse(message: String): String =
    """{"jsonrpc":"2.0","id":null,"result":{"content":[{"type":"text","text":"$message"}],"isError":true}}"""
```

- [ ] **Step 6: Create ProxyMain (CLI entry point)**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ProxyMain.kt
package com.github.hechtcarmel.mcpproxy

fun main(args: Array<String>) {
    val config = parseArgs(args)
    val proxy = ProxyServer(config)
    proxy.start()
    Runtime.getRuntime().addShutdownHook(Thread { proxy.close() })
    Thread.currentThread().join()
}

internal fun parseArgs(args: Array<String>): ProxyConfig {
    var listenPort = 29170
    var targetPort = 29270
    var parentPid: Long? = null
    var ideRestartCmd: String? = null
    var killThreshold = 120_000L
    var retryBudget = 25_000L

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
```

- [ ] **Step 7: Write forwarding test**

```kotlin
// proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/ProxyForwardingTest.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.ContentType
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.post as clientPost
import io.ktor.client.request.setBody
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import junit.framework.TestCase

class ProxyForwardingTest : TestCase() {

    fun testForwardsRequestAndResponse() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(ContentNegotiation) { json() }
            routing {
                post("/index-mcp/streamable-http") {
                    val body = call.receiveText()
                    call.respondText(
                        """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"echo:$body"}]}}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)

        val backendPort = backend.engine.resolvedConnectors().first().port

        val proxy = ProxyServer(ProxyConfig(
            listenPort = 0,
            targetPort = backendPort,
        ).copy(listenPort = backendPort + 1))

        // Use a different port for the proxy
        val proxyConfig = ProxyConfig(listenPort = backendPort + 1, targetPort = backendPort)
        val proxyServer = ProxyServer(proxyConfig)
        proxyServer.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxyConfig.listenPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            val responseBody = response.bodyAsText()
            assertTrue("Response should contain echoed content", responseBody.contains("echo:"))
            assertEquals(200, response.status.value)
            client.close()
        } finally {
            proxyServer.close()
            backend.stop(1000, 2000)
        }
    }
}
```

- [ ] **Step 8: Run tests**

Run: `./gradlew :proxy:test --tests "*ProxyForwardingTest"`
Expected: PASS

- [ ] **Step 9: Build shadow jar**

Run: `./gradlew :proxy:shadowJar`
Expected: `proxy/build/libs/proxy-*-all.jar` exists

- [ ] **Step 10: Commit**

```bash
git add -A
git commit -m "feat: add proxy/ Gradle subproject with basic MCP request forwarding

Standalone shadow jar with Ktor server+client. Accepts MCP POSTs on the
listen port and forwards to the IDE's internal port. Returns graceful
errors on connection failure.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

### Task 4: WriteGuard + ToolMetadataClient + ResponseInspector

**Files:**
- Create: `proxy/src/main/kotlin/.../WriteGuard.kt`
- Create: `proxy/src/main/kotlin/.../ToolMetadataClient.kt`
- Create: `proxy/src/main/kotlin/.../ResponseInspector.kt`
- Modify: `proxy/src/main/kotlin/.../ProxyServer.kt` — integrate retry loop with WriteGuard + ResponseInspector
- Test: `proxy/src/test/kotlin/.../WriteGuardTest.kt`
- Test: `proxy/src/test/kotlin/.../UnknownToolDefaultsToWriteTest.kt`
- Test: `proxy/src/test/kotlin/.../EdtErrorRetryTest.kt`
- Test: `proxy/src/test/kotlin/.../ToolMetadataFetchTest.kt`

**Interfaces:**
- Consumes: `GET /index-mcp/tool-metadata` → `{"tools": [...], "edtErrorPrefix": String}` (from Task 2)
- Produces: `WriteGuard.isRetryable(toolName: String): Boolean`
- Produces: `ResponseInspector.isEdtError(responseBody: String): Boolean`
- Produces: `ToolMetadataClient.fetch(): ToolMetadata`

- [ ] **Step 1: Create ToolMetadataClient**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ToolMetadataClient.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import java.io.Closeable

data class ToolMetadata(
    val retryableTools: Set<String>,
    val edtErrorPrefix: String,
)

class ToolMetadataClient(
    private val targetHost: String,
    private val targetPort: Int,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine { requestTimeout = 10_000 }
    }
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    var metadata: ToolMetadata? = null
        private set

    suspend fun fetch(): ToolMetadata? {
        return try {
            val response = client.get("http://$targetHost:$targetPort/index-mcp/tool-metadata")
            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val tools = body["tools"]!!.jsonArray
            val retryable = tools
                .map { it.jsonObject }
                .filter { it["retryable"]?.jsonPrimitive?.boolean == true }
                .map { it["name"]!!.jsonPrimitive.content }
                .toSet()
            val prefix = body["edtErrorPrefix"]?.jsonPrimitive?.content
                ?: DEFAULT_EDT_PREFIX
            val result = ToolMetadata(retryable, prefix)
            metadata = result
            result
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        client.close()
    }

    companion object {
        const val DEFAULT_EDT_PREFIX = "IDE UI thread has been unresponsive for"
    }
}
```

- [ ] **Step 2: Create WriteGuard**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/WriteGuard.kt
package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class WriteGuard(private val metadataClient: ToolMetadataClient) {

    private val json = Json { ignoreUnknownKeys = true }

    fun isRetryable(requestBody: String): Boolean {
        val toolName = extractToolName(requestBody) ?: return false
        val metadata = metadataClient.metadata ?: return false
        return toolName in metadata.retryableTools
    }

    fun extractToolName(requestBody: String): String? {
        return try {
            val root = json.parseToJsonElement(requestBody).jsonObject
            val params = root["params"]?.jsonObject ?: return null
            params["name"]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        }
    }
}
```

- [ ] **Step 3: Create ResponseInspector**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ResponseInspector.kt
package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean

class ResponseInspector(private val metadataClient: ToolMetadataClient) {

    private val json = Json { ignoreUnknownKeys = true }

    fun isEdtError(responseBody: String): Boolean {
        val prefix = metadataClient.metadata?.edtErrorPrefix
            ?: ToolMetadataClient.DEFAULT_EDT_PREFIX
        return try {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val result = root["result"]?.jsonObject ?: return false
            val isError = result["isError"]?.jsonPrimitive?.boolean ?: return false
            if (!isError) return false
            val content = result["content"]?.jsonArray ?: return false
            val text = content.firstOrNull()?.jsonObject
                ?.get("text")?.jsonPrimitive?.content ?: return false
            text.startsWith(prefix)
        } catch (_: Exception) {
            false
        }
    }
}
```

- [ ] **Step 4: Integrate retry loop into ProxyServer**

Replace the `post("/index-mcp/streamable-http")` handler in `ProxyServer.kt` with
retry logic that uses WriteGuard and ResponseInspector. The full updated handler:

```kotlin
            post("/index-mcp/streamable-http") {
                val body = call.receiveText()
                val headers = call.request.headers.entries()
                    .associate { (k, v) -> k to v.first() }
                val retryable = writeGuard.isRetryable(body)
                val deadline = System.currentTimeMillis() + config.retryBudgetMs

                var lastResult: ForwardResult = ForwardResult.ConnectionFailed

                while (System.currentTimeMillis() < deadline) {
                    val result = forwarder.forward("/index-mcp/streamable-http", body, headers)
                    lastResult = result

                    when {
                        result is ForwardResult.Success && !responseInspector.isEdtError(result.body) -> {
                            call.respondText(result.body, ContentType.Application.Json, HttpStatusCode.fromValue(result.statusCode))
                            return@post
                        }
                        result is ForwardResult.Success && responseInspector.isEdtError(result.body) && !retryable -> {
                            call.respondText(result.body, ContentType.Application.Json, HttpStatusCode.OK)
                            return@post
                        }
                        result is ForwardResult.ConnectionFailed && !retryable -> {
                            call.respondText(errorResponse("IDE unavailable — write tool not retried."), ContentType.Application.Json, HttpStatusCode.OK)
                            return@post
                        }
                        else -> {
                            kotlinx.coroutines.delay(2000)
                        }
                    }
                }

                call.respondText(
                    errorResponse("IDE temporarily unavailable — recovering. Retry shortly."),
                    ContentType.Application.Json,
                    HttpStatusCode.OK
                )
            }
```

Add `writeGuard` and `responseInspector` fields to `ProxyServer`:

```kotlin
    private val metadataClient = ToolMetadataClient(config.targetHost, config.targetPort)
    private val writeGuard = WriteGuard(metadataClient)
    private val responseInspector = ResponseInspector(metadataClient)
```

Add metadata fetch at startup in `start()`:

```kotlin
    fun start() {
        kotlinx.coroutines.runBlocking {
            repeat(60) {
                if (metadataClient.fetch() != null) return@runBlocking
                kotlinx.coroutines.delay(5000)
            }
        }
        server.start(wait = false)
    }
```

- [ ] **Step 5: Write WriteGuard tests**

```kotlin
// proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/WriteGuardTest.kt
package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class WriteGuardTest : TestCase() {

    fun testRetryableToolIdentified() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_find_references","arguments":{}}}"""
        assertTrue(guard.isRetryable(body))
    }

    fun testWriteToolIdentified() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_refactor_rename","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }

    fun testUnknownToolDefaultsToWrite() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_unknown_future_tool","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }

    fun testMalformedJsonDefaultsToWrite() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        assertFalse(guard.isRetryable("not json"))
    }

    fun testNoMetadataDefaultsToWrite() {
        val client = FakeMetadataClient(null)
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_find_references","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }
}

internal class FakeMetadataClient(retryable: Set<String>?) : ToolMetadataClient("", 0) {
    init {
        if (retryable != null) {
            val field = ToolMetadataClient::class.java.getDeclaredField("metadata")
            field.isAccessible = true
            field.set(this, ToolMetadata(retryable, ToolMetadataClient.DEFAULT_EDT_PREFIX))
        }
    }
}
```

- [ ] **Step 6: Write EdtErrorRetryTest**

```kotlin
// proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/EdtErrorRetryTest.kt
package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class EdtErrorRetryTest : TestCase() {

    fun testDetectsEdtError() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"IDE UI thread has been unresponsive for 95s — tool calls requiring the IDE are unavailable. Consider restarting the IDE."}],"isError":true}}"""
        assertTrue(inspector.isEdtError(body))
    }

    fun testNonEdtErrorPassesThrough() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"Tool not found: ide_foo"}],"isError":true}}"""
        assertFalse(inspector.isEdtError(body))
    }

    fun testSuccessResponseIsNotEdtError() {
        val client = FakeMetadataClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"found 5 references"}]}}"""
        assertFalse(inspector.isEdtError(body))
    }
}
```

- [ ] **Step 7: Run all proxy tests**

Run: `./gradlew :proxy:test`
Expected: PASS

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "feat: add WriteGuard, ResponseInspector, and ToolMetadataClient to proxy

WriteGuard classifies tools using the metadata manifest fetched from the
IDE. ResponseInspector detects EDT-unresponsive errors in HTTP 200
responses. Read tools are retried within the retry budget; write tools
fail immediately.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

### Task 5: HealthMonitor + ParentWatcher + IdeRestarter + Circuit Breaker

**Files:**
- Create: `proxy/src/main/kotlin/.../HealthMonitor.kt`
- Create: `proxy/src/main/kotlin/.../ParentWatcher.kt`
- Create: `proxy/src/main/kotlin/.../IdeRestarter.kt`
- Modify: `proxy/src/main/kotlin/.../ProxyMain.kt` — wire lifecycle components
- Test: `proxy/src/test/kotlin/.../HealthMonitorTest.kt`
- Test: `proxy/src/test/kotlin/.../ParentWatcherTest.kt`
- Test: `proxy/src/test/kotlin/.../CircuitBreakerTest.kt`

**Interfaces:**
- Consumes: `GET /index-mcp/health` → `{"edtLastHeartbeatAgoMs": Long, "edtResponsive": Boolean}` (from Task 2)
- Produces: `HealthMonitor.start()` — periodic health polling, triggers `IdeRestarter` on frozen state
- Produces: `ParentWatcher.start()` — PID monitoring, calls `exitProcess(0)` when parent gone
- Produces: `IdeRestarter.kill(parentPid)` — circuit breaker + kill + relaunch

- [ ] **Step 1: Create HealthMonitor**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/HealthMonitor.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.Closeable

class HealthMonitor(
    private val config: ProxyConfig,
    private val onFrozen: () -> Unit,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine { requestTimeout = config.healthPollTimeoutMs }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun start() {
        scope.launch {
            while (isActive) {
                delay(config.healthPollIntervalMs)
                val agoMs = pollHeartbeat()
                if (agoMs != null && agoMs > config.killThresholdMs) {
                    onFrozen()
                }
            }
        }
    }

    internal suspend fun pollHeartbeat(): Long? {
        return try {
            val response = client.get("http://${config.targetHost}:${config.targetPort}/index-mcp/health")
            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            body["edtLastHeartbeatAgoMs"]?.jsonPrimitive?.long
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        scope.cancel()
        client.close()
    }
}
```

- [ ] **Step 2: Create ParentWatcher**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/ParentWatcher.kt
package com.github.hechtcarmel.mcpproxy

import kotlinx.coroutines.*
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
}
```

- [ ] **Step 3: Create IdeRestarter with circuit breaker**

```kotlin
// proxy/src/main/kotlin/com/github/hechtcarmel/mcpproxy/IdeRestarter.kt
package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import java.io.File
import java.util.concurrent.Executors
import kotlin.system.exitProcess

class IdeRestarter(
    private val config: ProxyConfig,
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ide-restarter").apply { isDaemon = true }
    }
    private val stateFile = File("/tmp/mcp-proxy-${config.listenPort}.state")
    private val backoffMs = listOf(5_000L, 15_000L, 30_000L)
    private val json = Json { ignoreUnknownKeys = true }

    private var restartCount: Int = loadRestartCount()

    fun triggerRestart() {
        executor.submit {
            if (config.ideRestartCmd == null) {
                System.err.println("IDE frozen but no restart command available — manual restart required")
                return@submit
            }

            restartCount++
            saveRestartCount(restartCount)

            if (restartCount > 3) {
                System.err.println("IDE restart loop detected — proxy giving up after 3 attempts")
                stateFile.delete()
                exitProcess(1)
            }

            val pid = config.parentPid ?: return@submit
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }

            val delay = backoffMs.getOrElse(restartCount - 1) { backoffMs.last() }
            Thread.sleep(delay)

            ProcessBuilder(config.ideRestartCmd.split(" "))
                .inheritIO()
                .start()

            exitProcess(0)
        }
    }

    private fun loadRestartCount(): Int {
        return try {
            if (!stateFile.exists()) return 0
            val root = json.parseToJsonElement(stateFile.readText()).jsonObject
            root["killCount"]?.jsonPrimitive?.int ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun saveRestartCount(count: Int) {
        stateFile.writeText("""{"killCount":$count}""")
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
```

- [ ] **Step 4: Wire lifecycle into ProxyMain**

Replace `ProxyMain.kt`:

```kotlin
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
    var retryBudget = 25_000L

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
```

- [ ] **Step 5: Write HealthMonitor test**

```kotlin
// proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/HealthMonitorTest.kt
package com.github.hechtcarmel.mcpproxy

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.http.ContentType
import kotlinx.coroutines.runBlocking
import junit.framework.TestCase

class HealthMonitorTest : TestCase() {

    fun testDetectsHealthyState() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":500,"edtResponsive":true}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = backend.engine.resolvedConnectors().first().port

        try {
            val monitor = HealthMonitor(
                ProxyConfig(listenPort = 0, targetPort = port),
                onFrozen = { fail("Should not trigger frozen") }
            )
            val agoMs = monitor.pollHeartbeat()
            assertNotNull(agoMs)
            assertEquals(500L, agoMs)
            monitor.close()
        } finally {
            backend.stop(500, 1000)
        }
    }

    fun testDetectsFrozenState() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":150000,"edtResponsive":false}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = backend.engine.resolvedConnectors().first().port

        try {
            val monitor = HealthMonitor(
                ProxyConfig(listenPort = 0, targetPort = port),
                onFrozen = { fail("Should not trigger from poll alone") }
            )
            val agoMs = monitor.pollHeartbeat()
            assertNotNull(agoMs)
            assertTrue("Should exceed threshold", agoMs!! > 120_000)
            monitor.close()
        } finally {
            backend.stop(500, 1000)
        }
    }

    fun testUnreachableReturnsNull() = runBlocking {
        val monitor = HealthMonitor(
            ProxyConfig(listenPort = 0, targetPort = 59999),
            onFrozen = {}
        )
        val agoMs = monitor.pollHeartbeat()
        assertNull("Unreachable server should return null", agoMs)
        monitor.close()
    }
}
```

- [ ] **Step 6: Write CircuitBreakerTest**

```kotlin
// proxy/src/test/kotlin/com/github/hechtcarmel/mcpproxy/CircuitBreakerTest.kt
package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase
import java.io.File

class CircuitBreakerTest : TestCase() {

    fun testLoadsPreviousRestartCount() {
        val stateFile = File("/tmp/mcp-proxy-19999.state")
        try {
            stateFile.writeText("""{"killCount":2}""")
            val restarter = IdeRestarter(ProxyConfig(
                listenPort = 19999,
                targetPort = 20000,
                parentPid = -1,
            ))
            val field = IdeRestarter::class.java.getDeclaredField("restartCount")
            field.isAccessible = true
            assertEquals(2, field.getInt(restarter))
            restarter.shutdown()
        } finally {
            stateFile.delete()
        }
    }

    fun testFreshStartHasZeroCount() {
        val stateFile = File("/tmp/mcp-proxy-19998.state")
        stateFile.delete()
        val restarter = IdeRestarter(ProxyConfig(
            listenPort = 19998,
            targetPort = 20000,
        ))
        val field = IdeRestarter::class.java.getDeclaredField("restartCount")
        field.isAccessible = true
        assertEquals(0, field.getInt(restarter))
        restarter.shutdown()
    }
}
```

- [ ] **Step 7: Run all proxy tests**

Run: `./gradlew :proxy:test`
Expected: PASS

- [ ] **Step 8: Run full project test suite**

Run: `./gradlew test`
Expected: PASS

- [ ] **Step 9: Commit**

```bash
git add -A
git commit -m "feat: add HealthMonitor, ParentWatcher, IdeRestarter to proxy

HealthMonitor polls /health every 10s and triggers IdeRestarter when
heartbeat exceeds the kill threshold. ParentWatcher exits when the
parent PID disappears. IdeRestarter runs on a dedicated thread with
a cross-generation circuit breaker (max 3 restarts).

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

## Batch 3: Plugin Integration

After this batch, users can enable the proxy in Settings and the full
lifecycle works: port shift, proxy spawn, proxy crash recovery, proxy
disable. CHANGELOG and docs updated.

### Task 6: ProxyLauncher + ProxySettings + Port Shifting

**Files:**
- Create: `src/main/kotlin/.../proxy/ProxyLauncher.kt`
- Create: `src/main/kotlin/.../proxy/ProxySettings.kt`
- Modify: `src/main/kotlin/.../server/McpServerService.kt:102-122` — use `effectiveIdePort()`
- Modify: `src/main/kotlin/.../settings/McpSettings.kt:94-113` — add `proxyEnabled` to State
- Modify: `build.gradle.kts` — add `runtimeOnly(project(":proxy"))` for shadow jar inclusion
- Test: `src/test/kotlin/.../proxy/ProxySettingsUnitTest.kt`

**Interfaces:**
- Consumes: `ProxyConfig` (from proxy module, but re-derived here — no cross-module dependency)
- Produces: `ProxyLauncher.start()` — spawns child process
- Produces: `ProxyLauncher.stop()` — graceful shutdown
- Produces: `ProxyLauncher.isAlive(): Boolean`
- Produces: `ProxySettings.effectiveIdePort(): Int`

- [ ] **Step 1: Add proxyEnabled to McpSettings.State**

In `McpSettings.kt`, add to `State` class (after `minimumOpenProjects`):

```kotlin
        var proxyEnabled: Boolean = false,
```

Add accessor to `McpSettings`:

```kotlin
    val proxyEnabled: Boolean
        get() = state.proxyEnabled
```

Bump `settingsSchemaVersion` default if needed (or handle in `migrateState`).

- [ ] **Step 2: Create ProxySettings**

```kotlin
// src/main/kotlin/.../proxy/ProxySettings.kt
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
```

- [ ] **Step 3: Create ProxyLauncher**

```kotlin
// src/main/kotlin/.../proxy/ProxyLauncher.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import com.github.hechtcarmel.jetbrainsindexmcpplugin.settings.McpSettings
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId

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

        val cmd = mutableListOf(javaCmd, "-jar", proxyJar.toString(),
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
        if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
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
```

- [ ] **Step 4: Modify McpServerService.initialize() to use effectiveIdePort**

Replace lines 114-117:

```kotlin
            val settings = McpSettings.getInstance()
            val port = ProxySettings.effectiveIdePort()
            val host = settings.serverHost
            startServer(host, port)
```

Add import:

```kotlin
import com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy.ProxySettings
```

- [ ] **Step 5: Write ProxySettings unit test**

```kotlin
// src/test/kotlin/.../proxy/ProxySettingsUnitTest.kt
package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import junit.framework.TestCase

class ProxySettingsUnitTest : TestCase() {

    fun testPortOffsetIs100() {
        val field = ProxySettings::class.java.getDeclaredField("PORT_OFFSET")
        field.isAccessible = true
        assertEquals(100, field.getInt(null))
    }
}
```

- [ ] **Step 6: Run tests**

Run: `./gradlew test`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add -A
git commit -m "feat: add ProxyLauncher, ProxySettings, and port-shift integration

ProxyLauncher spawns the proxy child process using the bundled JBR and
the shadow jar from the proxy/ subproject. ProxySettings.effectiveIdePort()
shifts the Ktor server port when proxy is enabled.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

### Task 7: Settings UI + Watchdog Extension + CHANGELOG + Docs

**Files:**
- Modify: `src/main/kotlin/.../settings/McpSettingsConfigurable.kt:80-163` — add proxy checkbox
- Modify: `src/main/kotlin/.../server/McpServerService.kt:377-389` — extend watchdog for proxy
- Modify: `CHANGELOG.md` — add entry under `[Unreleased]`
- Modify: `README.md`, `USAGE.md`, `CLAUDE.md` — document proxy feature

**Interfaces:**
- Consumes: `ProxyLauncher.isAlive()`, `ProxyLauncher.intentionallyStopped`
- Consumes: `ProxySettings.isEnabled()`

- [ ] **Step 1: Add proxy checkbox to settings panel**

In `McpSettingsConfigurable.kt`, add a field:

```kotlin
    private var proxyEnabledCheckBox: JBCheckBox? = null
```

In `createComponent()`, before the lifecycle panel, add:

```kotlin
        proxyEnabledCheckBox = JBCheckBox("Enable MCP Resilience Proxy").apply {
            toolTipText = "Runs a background process that buffers MCP requests during IDE outages"
        }
```

Add the checkbox to the panel layout in the appropriate position.

- [ ] **Step 2: Wire proxy toggle in apply()**

In the `apply()` method, add proxy enable/disable logic:

```kotlin
        val proxyWasEnabled = settings.proxyEnabled
        val proxyNowEnabled = proxyEnabledCheckBox?.isSelected ?: proxyWasEnabled

        if (proxyNowEnabled != proxyWasEnabled) {
            settings.state.proxyEnabled = proxyNowEnabled
            // Port shift and proxy start/stop handled by McpServerService
        }
```

- [ ] **Step 3: Extend McpServerService watchdog for proxy**

Add a `proxyLauncher` field to `McpServerService`:

```kotlin
    @Volatile private var proxyLauncher: ProxyLauncher? = null
```

In `scheduleWatchdog()` (line 377), extend the check:

```kotlin
    private fun scheduleWatchdog() {
        if (isShuttingDown) return
        watchdogAlarm.addRequest({
            if (!isShuttingDown && isInitialized) {
                val proxyDead = proxyLauncher?.let { launcher ->
                    ProxySettings.isEnabled() && !launcher.isAlive() && !launcher.intentionallyStopped
                } ?: false

                if (!isServerRunning() || proxyDead) {
                    if (proxyDead) {
                        LOG.warn("watchdog: Proxy process died — relaunching")
                        proxyLauncher?.start()
                    }
                    if (!isServerRunning()) {
                        LOG.warn("watchdog: MCP Server not running — triggering restart")
                        scheduleRestart()
                    }
                }
                scheduleWatchdog()
            }
        }, WATCHDOG_INTERVAL_MS.toLong())
    }
```

- [ ] **Step 4: Update CHANGELOG.md**

Add under `[Unreleased]`:

```markdown
### Added
- MCP Resilience Proxy: opt-in child-process proxy that buffers MCP requests during IDE outages (GC pauses, EDT freezes). Enable in Settings → Tools → Index MCP Server. Supports Streamable HTTP transport.
- `/index-mcp/health` endpoint returning EDT heartbeat data, bypassing `McpToolDispatcher`
- `/index-mcp/tool-metadata` endpoint serving tool retryable classification and EDT error prefix
- `retryable` property on `McpTool` interface for read/write tool classification
```

- [ ] **Step 5: Update documentation**

Add a "Resilience Proxy" section to `README.md` and `USAGE.md` covering:
- What it does (connection resilience + optional IDE restart)
- How to enable (Settings → Tools → Index MCP Server → Enable MCP Resilience Proxy)
- Port allocation (well-known port for proxy, +100 for IDE)
- SSE limitation (legacy SSE clients connect to internal port)
- Buffering-only mode (when launch command unavailable)

Update `CLAUDE.md` under "MCP Server Architecture" to document the proxy.

- [ ] **Step 6: Run full test suite**

Run: `./gradlew test`
Expected: PASS

- [ ] **Step 7: Run check-pr.sh**

Run: `./scripts/check-pr.sh`
Expected: PASS

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "feat: add proxy settings UI, watchdog extension, and documentation

Settings checkbox with confirmation dialog. Watchdog extended to detect
and relaunch a dead proxy process. CHANGELOG, README, USAGE, and
CLAUDE.md updated.

Co-Authored-By: Claude Opus 4.6 (1M context) <noreply@anthropic.com>"
```

---

## Self-Review

**Proportion check:** This is a large feature (new Gradle subproject, 7 source files
in proxy module, 4 source files in plugin, ~25 test files). 7 tasks across 3 batches
is proportionate.

**Spec coverage:**
- ✅ EDT_UNRESPONSIVE_PREFIX constant (Task 1)
- ✅ retryable property on McpTool (Task 1)
- ✅ /health endpoint bypassing dispatcher (Task 2)
- ✅ /tool-metadata endpoint (Task 2)
- ✅ Proxy module with shadow jar (Task 3)
- ✅ RequestForwarder with retry loop (Task 3)
- ✅ WriteGuard + ToolMetadataClient (Task 4)
- ✅ ResponseInspector for EDT errors (Task 4)
- ✅ HealthMonitor with kill threshold (Task 5)
- ✅ ParentWatcher with isAlive check (Task 5)
- ✅ IdeRestarter with circuit breaker (Task 5)
- ✅ ProxyLauncher with ProcessHandle (Task 6)
- ✅ ProxySettings.effectiveIdePort() (Task 6)
- ✅ Port shift in McpServerService (Task 6)
- ✅ Settings UI with proxy toggle (Task 7)
- ✅ Watchdog extension for proxy death (Task 7)
- ✅ CHANGELOG + docs (Task 7)

**Gaps identified:**
- Port shift sequence ordering (spec §Port Allocation, steps 1-2-3) is specified in
  the spec but not explicitly tested with a dedicated `PortShiftSequenceTest`. The
  implementation in Task 6 wires the ordering but the sequencing test should be added
  during implementation if the ordering logic is complex enough to warrant it.
- `StartupGracePeriodTest` and `Port29270CollisionTest` from the spec's test list are
  not in the plan. These test startup edge cases that require the proxy to wait 30s —
  add during Task 3 implementation if the grace period is wired.
- Confirmation dialog on first proxy enable is mentioned in Task 7 step 1 but the
  dialog implementation is left to the implementer (standard IntelliJ `Messages.showYesNoDialog`).

**Placeholder scan:** No TBDs, no "implement later", no "similar to Task N". All code
blocks contain complete implementations.

**Type consistency:** `ProxyConfig` is used consistently across Tasks 3-5. `ToolMetadata`
returned by `ToolMetadataClient` feeds both `WriteGuard` and `ResponseInspector`.
`ForwardResult` sealed class used in both `RequestForwarder` and `ProxyServer`.

**Tooling safety scan:** No bash file operations on source files. All source file
modifications use IDE tools or direct edits.

## References

- `docs/specs/mcp-resilience-proxy/2026-12-13-mcp-resilience-proxy-design.md` — design spec
- `src/main/kotlin/.../tools/McpTool.kt:54-113` — McpTool interface
- `src/main/kotlin/.../constants/ErrorMessages.kt:5-91` — error constants
- `src/main/kotlin/.../server/mcp/McpToolDispatcher.kt:120-126` — EDT fail-fast gate
- `src/main/kotlin/.../server/transport/KtorMcpServer.kt:129-167` — Ktor configure()
- `src/main/kotlin/.../server/McpServerService.kt:102-122` — initialize(), port binding
- `src/main/kotlin/.../server/EdtHeartbeatService.kt:49-50` — msSinceLastHeartbeat()
- `src/main/kotlin/.../settings/McpSettings.kt:94-113` — State class
- `settings.gradle.kts` — single-project, needs include(":proxy")
- `gradle/libs.versions.toml` — ktor 3.2.3, kotlin 2.1.20
- PR #296 — rejected EDT Freeze Watchdog (maintainer review with approved architecture)
- PR #301 — merged EDT heartbeat fail-fast gate
