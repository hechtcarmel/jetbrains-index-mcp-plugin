# MCP Resilience Proxy — Design Spec

## Problem

When IntelliJ's EDT freezes (GC pressure, macOS AWT deadlocks, heavy
indexing), the Ktor MCP server becomes unresponsive or the connection
drops. MCP clients like Claude Code interpret this as a hard transport
failure — the LLM stops and the user must manually reconnect and retry.

The plugin already has an EDT heartbeat fail-fast gate (#301) that
returns an immediate error when the EDT is unresponsive, but the client
still sees this as a failure and may stop. Brief outages (GC pauses,
transport timeouts) cause the same problem even when the IDE recovers
seconds later.

## Solution

A child-process MCP proxy that sits between the MCP client and IntelliJ.
It absorbs transient failures — holding requests during brief outages
and returning responses when the IDE recovers. For sustained freezes,
it kills and relaunches the IDE.

```
Claude Code → Proxy (:29170, stable) → IntelliJ (:29270, may freeze)
                                              ↑
                              heartbeat stale >120s → kill + relaunch
```

## Prior Art

PR #296 (EDT Freeze Watchdog) proposed a cron-based watchdog that
force-killed frozen IntelliJ processes. The maintainer rejected it for
four reasons:

1. **False positive kills destroy work** — EDT legitimately parks in
   WAITING during background write actions on 2025.3+
2. **Persistence outlives the plugin** — crontab entries survive
   uninstall with no cleanup mechanism
3. **Security optics** — crontab rewriting triggers EDR alerts
4. **Insufficient consent** — one click is not enough for process killing

The maintainer explicitly approved an alternative architecture:

> "the shape I could accept is an **opt-in child process** spawned by
> the plugin at startup that monitors its parent PID and exits with it —
> no crontab, no schtasks, nothing surviving uninstall, per-IDE paths
> resolved fresh each start, behind an explicit confirmation dialog"

This design implements that architecture, with the proxy as the primary
value (connection resilience) and restart as a secondary capability.

### How the proxy addresses the four concerns

1. **False positives** — the proxy does not kill anything on a heuristic
   alone. It buffers requests and retries. A false positive means a
   slightly delayed response, not data loss. The kill threshold (120s
   stale heartbeat) is conservative and only triggers after the
   fail-fast gate has already been blocking all tool calls for 30+
   seconds beyond its own 90s threshold.
2. **Persistence** — child process monitors parent PID. Dies when IDE
   exits. No crontab, no scheduled tasks, nothing on disk.
3. **Security optics** — spawning a child process is normal IDE
   behavior (Kotlin daemon, Gradle daemon, language servers).
4. **Consent** — confirmation dialog on first enable. Lower stakes
   than a process killer — the proxy's primary function is buffering
   HTTP requests.

## Delivery

### Existing foundation

`edtResponsive` (boolean) and `edtLastHeartbeatAgoMs` (long) already
exist in `IndexStatusResult` (merged in PR #301). Both fields are
populated on every `ide_index_status` call. The proxy consumes this
API as-is; no changes to `IndexStatusResult` are needed.

### PR: MCP resilience proxy

The proxy module, launcher, settings UI, and port-shift infrastructure.
Single PR covering all proxy components, since the health API foundation
already exists.

## Architecture

### Module Structure

A `proxy/` Gradle subproject producing a **shadow (fat) jar** — Ktor
server, Ktor client, kotlinx-coroutines, and kotlinx-serialization-json
bundled into a single self-contained artifact. The proxy runs as a
standalone JVM process without an IntelliJ Platform classpath.

Gradle wiring:
- `settings.gradle.kts`: `include(":proxy")`
- `proxy/build.gradle.kts`: shadow jar configuration, no IntelliJ
  Platform plugin block; `com.github.johnrengelman.shadow` plugin
  produces `proxy/build/libs/proxy-all.jar`
- Root `build.gradle.kts`: `dependencies { runtimeOnly(project(":proxy")) }`
  to include the shadow jar in the plugin zip

The shadow jar is located at plugin runtime via `PluginManagerCore` by
`ProxyLauncher`.

**No IntelliJ Platform dependencies** — testable independently of the
platform test fixtures.

Two new non-MCP endpoints are added to `KtorMcpServer.kt`:

```
GET /index-mcp/health        → {"edtLastHeartbeatAgoMs": 1234, "edtResponsive": true}
GET /index-mcp/tool-metadata → {"tools": [...], "edtErrorPrefix": "IDE UI thread has been unresponsive for"}
```

Both bypass `McpToolDispatcher`. The health endpoint reads directly from
`EdtHeartbeatService`. The metadata endpoint reads from `ToolRegistry`
and `ErrorMessages.EDT_UNRESPONSIVE_PREFIX`. Neither requires project
context.

**Plugin prerequisite code changes (PR scope):**

1. **`ErrorMessages.kt`** — add `EDT_UNRESPONSIVE_PREFIX`:
   ```kotlin
   const val EDT_UNRESPONSIVE_PREFIX = "IDE UI thread has been unresponsive for"
   ```
   This constant is the stable, matchable prefix before the dynamic `${ms/1000}s` suffix.

2. **`McpToolDispatcher.callInEpoch`** — rewrite the EDT error return to use the constant:
   ```kotlin
   return CallToolResult.error(
       "${ErrorMessages.EDT_UNRESPONSIVE_PREFIX} ${unresponsiveMs / 1000}s — " +
           "tool calls requiring the IDE are unavailable. Consider restarting the IDE."
   )
   ```
   The metadata endpoint then returns `ErrorMessages.EDT_UNRESPONSIVE_PREFIX` as `edtErrorPrefix`.

3. **`McpTool` interface** — add a `retryable` property with a default:
   ```kotlin
   val retryable: Boolean get() = false
   ```
   The default is `false` (write/non-retryable) — the safety policy. Existing implementations
   do not need to be modified; they inherit `false`. Read-only tools explicitly override
   to `true`. The metadata endpoint reads `tool.retryable` from `ToolRegistry.getAllTools()`
   to build the classification manifest.

### Components

```
proxy/
├── build.gradle.kts                # shadow jar; Ktor, coroutines, serialization
├── src/main/kotlin/
│   ├── ProxyServer.kt          # Ktor server accepting MCP requests
│   ├── RequestForwarder.kt     # Ktor client forwarding to IDE
│   ├── ResponseInspector.kt    # Detects MCP-semantic errors (EDT gate pattern)
│   ├── ToolMetadataClient.kt   # Fetches write/read classification from IDE
│   ├── HealthMonitor.kt        # Periodic /health endpoint polling
│   ├── WriteGuard.kt           # Read/write routing using fetched metadata
│   ├── ParentWatcher.kt        # PID monitoring + exit
│   ├── IdeRestarter.kt         # Kill + relaunch (dedicated thread pool)
│   └── ProxyMain.kt            # CLI entry point
└── src/test/kotlin/
    ├── ProxyForwardingTest.kt
    ├── RetryOnDisconnectTest.kt
    ├── EdtErrorRetryTest.kt
    ├── WriteGuardTest.kt
    ├── HealthMonitorTest.kt
    ├── DegradedWindowHoldTest.kt
    ├── StartupGracePeriodTest.kt
    ├── Port29270CollisionTest.kt
    ├── ToolMetadataFetchTest.kt
    ├── ParentWatcherTest.kt
    ├── IdeRestarterTest.kt
    ├── CircuitBreakerTest.kt
    ├── TimeoutBudgetTest.kt
    └── UnknownToolDefaultsToWriteTest.kt

plugin (existing)/
├── ProxyLauncher.kt                     # Spawns and monitors the child process
├── ProxySettings.kt                     # Settings UI additions
├── ProxyLauncherTest.kt                 # Child process spawning
├── ProxyDeathRecoveryTest.kt            # Watchdog proxy restart
├── PortShiftTest.kt                     # Port binding per proxy state
├── PortShiftSequenceTest.kt             # Enable sequence ordering
├── SettingsToggleTest.kt                # Enable/disable lifecycle
├── InstallButtonTest.kt                 # Client config port selection
├── HealthEndpointTest.kt                # /health endpoint integration
├── ToolMetadataEndpointTest.kt          # /tool-metadata endpoint integration
├── ToolMetadataEndpointEdtPrefixTest.kt # /tool-metadata includes edtErrorPrefix matching ErrorMessages constant
└── RestartCommandUnavailableTest.kt     # command() empty → proxy starts without restart cmd; notification shown
```

### Transport scope

The proxy handles **Streamable HTTP only** (`POST /index-mcp/streamable-http`).

**Legacy HTTP+SSE** (`GET /index-mcp/sse`) is a persistent bidirectional
channel over two HTTP connections: a long-lived GET for the event stream
plus POSTs with session IDs. Transparent relay of SSE sessions would
require the proxy to maintain persistent connection state, which is out
of scope.

**When proxy is disabled (default):** Both Streamable HTTP and SSE clients
connect to the well-known port where the IDE's Ktor server binds.

**When proxy is enabled:** Streamable HTTP clients connect to the proxy
port (well-known port). SSE clients that require the legacy transport must
connect directly to the internal IDE port (well-known port + 100). The
"Install on Coding Agents" button generates the proxy URL for Streamable
HTTP; SSE clients are expected to connect to the internal port or disable
the proxy. This limitation is documented in the settings UI alongside the
proxy toggle.

### Request Flow

#### Happy path (IDE responsive)

```
Client POST → Proxy → Forward POST to IDE → Response → Return to client
```

Minimal overhead: one extra HTTP hop on loopback.

#### Transient outage — transport-level (connection refused / timeout)

```
Client POST → Proxy → Forward fails (connection refused / timeout)
                     → WriteGuard: write tool? Return error immediately
                     → WriteGuard: read tool? Hold, retry every 2s
                     → IDE recovers → Forward succeeds → Return to client
```

The proxy holds read requests for up to **25 s** (`--retry-budget`,
default 25) before giving up. This budget bounds **all** per-request
hold cycles — both transport-level retries (connection refused / timeout)
and EDT-semantic retries (HTTP 200 isError=true with EDT pattern). The
invariant must hold: **proxy retry deadline < client HTTP timeout**.

The 25 s value is set conservatively below Claude Code's observed 30 s
HTTP read timeout, so the proxy can always deliver a graceful response
before the client closes the connection. If the IDE does not recover
within 25 s, the proxy returns an MCP tool error:
`"IDE temporarily unavailable — recovering. Retry shortly."`
This keeps the client's own retry loop alive instead of hard-failing
the transport.

**Client timeout assumption:** The `--retry-budget` default of 25 s assumes the
MCP client's HTTP read timeout is at least 30 s. Operators using MCP clients
with shorter timeouts (e.g. 15 s or 20 s) must lower `--retry-budget` accordingly
so the proxy's graceful error is delivered before the client closes the
connection. The proxy has no way to discover the client's timeout — this is a
configuration responsibility.

**Relationship between retry budget and kill threshold:** These are
independent mechanisms at different levels. The retry budget (25 s) is
per-request — it bounds how long a single read request is held. The kill
threshold (120 s) is background — it bounds how long the health monitor
tolerates a frozen EDT before killing the IDE. During a sustained freeze,
multiple retry-budget cycles elapse: the first read request is held for
25 s, gets a graceful error, the client retries, the next request is
held for 25 s, and so on. Meanwhile, the health monitor independently
detects the freeze and kills the IDE at 120 s. The retry budget keeps
individual requests from hanging; the kill threshold handles macro
recovery.

#### Transient outage — EDT-semantic error (HTTP 200, isError=true)

When the EDT is frozen but Ktor workers remain responsive (EDT-exclusive
freeze), `McpToolDispatcher.callInEpoch` returns `CallToolResult.error`
synchronously. Ktor sends this as HTTP 200 with `isError=true`. The proxy
receives a successful HTTP response — transport retry does not trigger.

`ResponseInspector` inspects every response body. If `isError=true` and
the error text matches the EDT error prefix, the proxy applies the same
read/write routing logic as for transport failures.

**EDT error prefix ownership:** The prefix is owned by the plugin and
served to the proxy via the `/index-mcp/tool-metadata` endpoint (the
same endpoint that provides tool classification). The response includes:

```json
{
  "tools": [...],
  "edtErrorPrefix": "IDE UI thread has been unresponsive for"
}
```

`ToolMetadataClient` fetches this alongside the tool manifest at startup.
`ResponseInspector` uses the fetched prefix for pattern matching — it
contains no hardcoded error strings. If the plugin rewrites the EDT error
message, the metadata endpoint returns the new prefix, and the proxy
picks it up automatically on next startup. No cross-module constant
duplication, no stability tests needed.

The plugin's `ErrorMessages.EDT_UNRESPONSIVE_PREFIX` constant is the
single source of truth. `McpToolDispatcher.callInEpoch` uses it to build
the error message. The metadata endpoint returns it. One constant, two
consumers.

**Startup window safety:** During the metadata fetch retry window (before the
first successful `/index-mcp/tool-metadata` response), `ResponseInspector`
uses a **compile-time default** `"IDE UI thread has been unresponsive for"` as
the `edtErrorPrefix`. This matches the value of `ErrorMessages.EDT_UNRESPONSIVE_PREFIX`
(which is a stable plugin constant, not a dynamic value). Once the metadata
fetch succeeds, the fetched value replaces the default. This eliminates the
startup window safety gap: `ResponseInspector` can detect and hold EDT-frozen
read requests from the first forwarded request onward, even before metadata
is available.

```
Client POST → Proxy → Forward → HTTP 200 response received
                     → ResponseInspector: EDT-unresponsive pattern detected?
                     → WriteGuard: write tool? Pass error through immediately
                     → WriteGuard: read tool? Hold, retry every 2s
                     → HealthMonitor detects stale heartbeat via /health
                     → IDE recovers (or is restarted) → retry succeeds
```

Any other `isError=true` response (tool not found, disabled tool, etc.)
is passed through unchanged.

#### Sustained freeze (EDT frozen >120s)

```
Proxy health monitor → GET /index-mcp/health → edtLastHeartbeatAgoMs > 120000
  → Kill parent PID (ProcessHandle.destroyForcibly)
  → Launch IDE via --ide-restart-cmd
  → Proxy exits (parent PID gone)
  → New IDE starts → plugin spawns new proxy
```

Any in-flight requests get an error response before the proxy exits.

### Port Allocation

| State | Well-known port (29170) | Internal port (29270) |
|-------|------------------------|-----------------------|
| Proxy disabled (default) | IDE binds here | Not used |
| Proxy enabled | Proxy binds here | IDE binds here |

The internal port is `configured port + 100`. This is deterministic and
avoids a second port setting.

**Port shift mechanism:** `ProxySettings` exposes `effectiveIdePort()`:
when proxy is disabled, returns the configured port (the IDE's
well-known port); when proxy is enabled, returns `configured port + 100`
(the internal port). `McpServerService.initialize()` and `restartServer()`
call `ProxySettings.effectiveIdePort()` instead of reading
`McpSettings.serverPort` directly. This keeps the port-shift concern
owned by `ProxySettings`, not `McpSettings`.

**Multi-instance conflict:** Running two instances of the same IDE
product with proxy enabled on both causes a port conflict — both attempt
to bind the well-known port as the proxy port (29170) and the internal
port (29270). The second instance's proxy will fail to bind 29170
(already held by instance 1's proxy). When this happens, `ProxyLauncher`
catches the bind failure and displays a notification:
"Resilience proxy could not start: port 29170 already in use by another
IntelliJ instance. MCP is unavailable for this window. Disable the
proxy on one instance."
`McpServerService` does **not** attempt to bind 29170 directly — 29170
is still held by instance 1's proxy and the bind would also fail. The
second instance's MCP server is simply unavailable in this configuration.
This is an unsupported scenario and the user must disable the proxy on
one instance. Running multiple instances of different products (IntelliJ
on 29170, PyCharm on 29172) is fully supported as per the port table.

**Port shift sequence (enabling proxy):** The enable sequence is strictly
ordered to prevent race conditions:

1. `McpServerService.startServer(29270)` — start Ktor on the internal
   port and wait for `StartResult.Success`
2. `McpServerService.stopServer(29170)` — stop Ktor on the well-known
   port (up to 2 s graceful shutdown)
3. `ProxyLauncher.start()` — spawn the proxy; it binds port 29170

This ordering eliminates the race where the proxy tries to bind 29170
before the IDE has released it. The brief gap between steps 2 and 3
(Ktor stop + JVM startup, typically <3 s) is unavoidable: MCP clients
get "connection refused" during this window, which is shorter than
typical client retry intervals.

**Startup grace period and 29270 collision diagnostic:** The proxy waits
up to 30 s for a successful `/index-mcp/health` response on port 29270
before accepting client connections (startup grace period). If 29270
remains unavailable beyond 30 s while `parentPid` is alive, the proxy
concludes this is a port conflict (not a startup delay) and returns a
diagnostic error on all forwarded requests:
`"IDE is running but the internal MCP port (29270) is unavailable —
check for port conflicts."` This distinguishes a permanent bind failure
from a transient startup delay, without blocking indefinitely.

**Client config:** The "Install on Coding Agents" button always advertises
the well-known port — the client config never changes.

### Health Monitoring

The proxy polls a **dedicated health endpoint** on the internal port every
10s:

```
GET /index-mcp/health
→ {"edtLastHeartbeatAgoMs": 1234, "edtResponsive": true}
```

This endpoint is added to `KtorMcpServer.kt`. It reads directly from
`EdtHeartbeatService` and **bypasses `McpToolDispatcher` entirely** —
it returns heartbeat data regardless of EDT state, requires no project
context, and does not compete with tool calls for dispatcher resources.

Using `ide_index_status` as the health check would not work: when the
EDT is frozen for >90s, `McpToolDispatcher.callInEpoch` returns
`CallToolResult.error` before dispatching to `GetIndexStatusTool`,
blocking access to heartbeat data via the tool path. The dedicated
endpoint reads `EdtHeartbeatService.msSinceLastHeartbeat()` directly.

Four states:

| `edtLastHeartbeatAgoMs` | Interpretation | HealthMonitor background action |
|-------------------------|---------------|----------------------------------|
| < 90,000 | Healthy | Forward normally |
| 90,000–120,000 | Degraded | Forward normally; log warning |
| > 120,000 | Frozen | Kill + relaunch + exit (circuit breaker applies) |
| Connection refused | IDE down | Buffer read requests, fail writes |

The 90s threshold aligns with `EdtHeartbeatService.UNRESPONSIVE_THRESHOLD_MS`.
The 120s kill threshold provides a 30s buffer above the fail-fast gate
to avoid racing with legitimate recovery.

**Health state vs per-request error handling:** The state table describes
`HealthMonitor`'s background decisions (logging, escalation to kill). "Forward
normally" means `HealthMonitor` takes no additional blocking action — it does
not hold or fail requests proactively based on health state. Per-request error
handling is `ResponseInspector`'s concern: when a forwarded request returns an
EDT-pattern error (HTTP 200, isError=true), `ResponseInspector` holds read
tools and immediately fails write tools, **regardless of the current health
state**. These are independent mechanisms. In the degraded window (90–120s),
the fail-fast gate is already firing on every tool call — responses come back
as EDT errors — so `ResponseInspector` is actively holding reads and failing
writes through its per-request path, while `HealthMonitor` only logs a warning.
`DegradedWindowHoldTest` tests this end-to-end behaviour: requests that arrive
during the degraded window receive EDT-error responses, and `ResponseInspector`
routes them correctly. It does NOT test `HealthMonitor`-driven blocking.

**Health poll timeout:** The health GET is wrapped in a 5 s timeout
(`--health-poll-timeout`, default 5000 ms). If the Ktor HTTP worker itself
is frozen (CIO thread pool exhaustion, OS-level socket hang), the poll
times out and is treated as a "connection refused" state — read requests
are buffered, write requests fail. Without this timeout, a frozen HTTP
layer would silently prevent the kill threshold from ever being evaluated.

### Write Safety

Tool write/read classification is **owned by the plugin**, not the proxy.
At startup, `ToolMetadataClient` fetches the classification manifest from
the internal port:

```
GET /index-mcp/tool-metadata
→ {
    "tools": [{"name": "ide_find_references", "retryable": true}, ...],
    "edtErrorPrefix": "IDE UI thread has been unresponsive for"
  }
```

This endpoint is added to `KtorMcpServer.kt`. It reads from `ToolRegistry`
(tool classification) and `ErrorMessages.EDT_UNRESPONSIVE_PREFIX` (EDT
error pattern). The proxy retries this fetch (5s backoff) until the IDE
is ready. `WriteGuard` loads the tool manifest for routing decisions.
`ResponseInspector` loads the `edtErrorPrefix` for EDT error detection.

This eliminates the dual-ownership problem: when the plugin adds a new
tool, it declares its `retryable` flag in the tool descriptor, and the
proxy picks it up automatically without a proxy-side update. The proxy
jar contains no hardcoded tool lists.

Unknown tools default to **write** (no-retry) — the safety policy.

**Classification rationale (illustrative — the manifest is the authority):**

Retryable (read) tools: `ide_find_references`, `ide_find_definition`,
`ide_find_class`, `ide_find_file`, `ide_find_symbol`, `ide_search_text`,
`ide_index_status`, `ide_diagnostics`, `ide_project_diagnostics`,
`ide_type_hierarchy`, `ide_call_hierarchy`, `ide_find_implementations`,
`ide_find_super_methods`, `ide_file_structure`, `ide_read_file`,
`ide_get_active_file`, `ide_list_tests`, `ide_symbol_info`,
`ide_project_status`, `ide_get_project_modes`, `ide_lifecycle_log`,
`ide_sync_files`.

Non-retryable (write) tools: everything else. This includes all
refactoring and editing tools, file and project creation, lifecycle
mutations (`ide_enroll_all_projects`, `ide_set_project_mode`,
`ide_release_project`, `ide_release_all_projects`, `ide_set_all_project_modes`,
`ide_set_lifecycle_log_file`, `ide_set_power_save_mode`), build triggers
(`ide_build_project`, `ide_run_tests`), IDE management (`ide_install_plugin`,
`ide_restart`, `ide_open_file`), and workspace operations (`ide_open_project`,
`ide_open_workspace`, `ide_close_project`).

Note: `ide_build_project` and `ide_run_tests` are non-retryable because
retrying them launches duplicate builds or test runs. `ide_project_diagnostics`
is retryable because it reads without side effects.

### Process Lifecycle

**Spawn:** Plugin calls `ProxyLauncher.start()` during
`McpServerService.initialize()` when the setting is enabled:

```
<jbr>/bin/java -jar <plugin-dir>/proxy.jar \
  --listen 29170 \
  --target 29270 \
  --parent-pid <ide-pid> \
  --ide-restart-cmd <captured-launch-command> \
  --kill-threshold 120 \
  --retry-budget 25
```

The JBR path is `System.getProperty("java.home")` at spawn time.
The IDE restart command is captured at spawn time by `ProxyLauncher`
using `ProcessHandle.current().info().command()` and
`ProcessHandle.current().info().arguments()` — this records the actual
invocation used to start the JVM, not a reconstructed ApplicationInfo
string. This correctly handles Toolbox installations, EAP builds, and
non-standard install paths. The command and arguments are joined and
passed as `--ide-restart-cmd`.

**Restart command unavailable:** `ProcessHandle.Info.command()` returns
`Optional<String>` and may be empty on some platforms (Linux with
`hidepid=2` on `/proc`, certain container runtimes, JVMs that don't
support `ProcessHandle.Info`). When `command()` returns empty,
`ProxyLauncher` starts the proxy **without** `--ide-restart-cmd` and
displays a notification: "Resilience proxy running in buffering-only
mode — IDE restart capability unavailable (could not capture launch
command)." The proxy still provides connection resilience (hold-and-
retry for reads, fail-fast for writes) but skips the kill+relaunch
path. When the health monitor detects a frozen IDE (>120 s), it logs
the freeze but does not kill — the user must restart the IDE manually.
This is strictly better than not running the proxy at all.

`ProxyLauncher` stores the returned `Process` reference.

**Run:** Proxy polls `ProcessHandle.of(parentPid)` every 5 s. Exit
condition uses `.isAlive()` not `.isPresent()`:
`ProcessHandle.of(parentPid).map { it.isAlive() }.orElse(false) == false`.
This correctly handles zombie processes on Unix where the PID remains in
the process table after exit but `isAlive()` returns `false`.

**Kill + relaunch with circuit breaker:** When the heartbeat exceeds
the kill threshold:
1. **Immediately** cancel all held read requests and return MCP tool
   errors:
   `"IDE frozen — restarting. Recovery typically takes 1–2 minutes.
   Any in-progress operations (builds, test runs) must be restarted
   fresh after reconnecting."`
   Do not wait for the next ParentWatcher poll cycle. This ensures held
   requests are not silently dropped during the up-to-5 s poll gap. The
   message warns LLM clients that build/test operation IDs held before
   the restart are invalid and must not be reused.
2. Persist `restartCount` to a temp file keyed by listen port:
   `/tmp/mcp-proxy-{port}.state` (JSON: `{"killCount": N}`). Read this
   file at proxy startup to restore `restartCount` across proxy generations.
   This ensures the circuit breaker counts **all** IDE kills initiated
   across the entire restart chain, not just those by the current proxy
   process. After circuit breaker fires, the state file must be cleaned up.
3. If `restartCount >= 3`, emit a notification
   (`"IDE restart loop detected — proxy giving up after 3 attempts"`)
   and exit with code 1. `ProxyLauncher` treats exit code 1 as a
   terminal failure and does not relaunch the proxy on the new IDE.
4. `ProcessHandle.of(parentPid).ifPresent { it.destroyForcibly() }`.
   The `ifPresent` guard handles the race where the IDE exits in the
   instant between the kill decision and the kill call.
5. Wait `backoff[restartCount]` ms (5s, 15s, 30s — matching
   `McpServerService.RESTART_BACKOFF_MS`) before relaunching.
6. Execute `--ide-restart-cmd` via `ProcessBuilder`.
7. Increment `restartCount` and persist to state file.
8. Exit with code 0 (parent PID gone triggers normal exit).

The new IDE instance starts, the plugin initializes, and
`ProxyLauncher.start()` spawns a new proxy. The new proxy reads the
state file at startup and resumes the cross-generation `restartCount`.

**Thread pool isolation for IdeRestarter:** `IdeRestarter` runs on a
dedicated single-thread executor, separate from Ktor's worker pool. A
Ktor deadlock cannot block the kill decision — the restart path remains
responsive even if all Ktor workers are hung. `HealthMonitor` posts kill
requests to this executor; Ktor worker threads never participate in the
kill/relaunch path.

**Proxy crash recovery:** If the proxy process dies while the IDE is
still running (OOM, unhandled exception), `ProxyLauncher` detects this
via the existing `McpServerService` watchdog alarm (which runs every 30s).

`McpServerService.scheduleWatchdog()` **must be modified** to check proxy
liveness in addition to Ktor server state. The updated watchdog condition:
```
if (!isServerRunning() ||
    (proxyEnabled && proxyLauncher != null &&
     !proxyLauncher.isAlive() && !proxyLauncher.intentionallyStopped)) {
    scheduleRestart()  // or ProxyLauncher.restart() for proxy-only recovery
}
```
When the proxy dies, the IDE's Ktor server remains running on port 29270
and `isServerRunning()` returns `true` — only the proxy liveness check
detects the problem. `McpServerService` must hold a reference to
`ProxyLauncher` (set during `initialize()` when proxy is enabled).

If the proxy is dead but not intentionally stopped
(`ProxyLauncher.intentionallyStopped == false`), the watchdog calls
`ProxyLauncher.restart()` with the same arguments. The proxy's absence
means the well-known port (29170) is vacant — the IDE's Ktor server
remains running on the internal port (29270), so no MCP requests can
reach it until the proxy is restarted. The 30s watchdog interval means
recovery occurs within one cycle.

**Proxy disable/stop sequence:**
1. User unchecks "Enable MCP Resilience Proxy" in settings
2. `ProxyLauncher.stop()` is called:
   a. Sets `intentionallyStopped = true`
   b. Sends SIGTERM to the proxy process (or `Process.destroy()` on
      Windows, which sends a terminate signal)
   c. Waits up to 5s for the proxy to drain in-flight requests and exit
   d. If not exited within 5s, calls `Process.destroyForcibly()`
3. Only after the proxy process has exited (or been force-killed) does
   `McpServerService.restartServer(host, ProxySettings.effectiveIdePort())`
   bind the well-known port. This eliminates the race where both the
   dying proxy and the IDE fight for port 29170.
4. In-flight proxy requests at the moment of disable receive an error
   response from the proxy before it exits; the client's retry handles
   reconnection to the new direct endpoint.

**Normal shutdown:** IDE shuts down → parent PID disappears → proxy
exits. Clean, no orphans.

**Plugin uninstall:** Next IDE restart, no plugin → no
`ProxyLauncher` → no proxy spawned. Nothing to clean up.

### Settings UI

Added to Settings → Tools → Index MCP Server:

- **Enable MCP Resilience Proxy** (checkbox, default: off)
  - First enable: confirmation dialog:
    > "The resilience proxy runs as a background process alongside
    > the IDE. It buffers MCP requests during brief outages and
    > can restart the IDE if it becomes unresponsive for over 2
    > minutes. The process exits when the IDE closes. Enable?"
  - Displays proxy status when enabled: "Proxy running on :29170 →
    IDE on :29270"
  - Shows proxy PID for diagnostics
  - **SSE limitation note:** "Note: legacy SSE clients must connect
    directly to port :29270 when the proxy is enabled."

### Interaction with Existing Features

- **Watchdog (`McpServerService`):** The existing in-process watchdog
  restarts the Ktor server when it stops unexpectedly, and also monitors
  the proxy process for unexpected death (see Proxy crash recovery above).
- **Fail-fast gate (`McpToolDispatcher`):** Returns `CallToolResult.error`
  (HTTP 200, `isError=true`) when the EDT is unresponsive for >90s.
  `ResponseInspector` detects this pattern in the proxy and holds read
  requests for retry rather than passing the error to the client. Write
  tools receive the error immediately (no retry). The dedicated
  `/index-mcp/health` endpoint bypasses the fail-fast gate entirely —
  health data is always available even when tool calls are blocked.
- **Long-poll tools** (`ide_build_project`, `ide_run_tests`,
  `ide_project_diagnostics`, `ide_open_project`, `ide_open_workspace`):
  These tools use a poll-ID pattern (issue #277): each call blocks for
  at most `waitSeconds` (default 45 s, max 55 s via `LongPoll`). If the
  operation hasn't completed when the wait budget expires, the tool
  returns an in-progress result with an operation ID (`buildId` /
  `runId`). The client re-calls the same tool with that ID to continue
  waiting. `ActiveBuildRegistry` and `ActiveTestRunRegistry` track
  in-flight operations across MCP calls within the IDE process.

  **Impact of IDE kill on poll IDs:** When the HealthMonitor kills the
  IDE, these registries are destroyed. If the client holds a stale
  `buildId` or `runId` and polls the new IDE, the tool returns a
  recoverable error: `"No active build with id '...'. ... or the IDE
  was restarted. Start a new build by omitting buildId."` (and
  equivalently for `runId`). The error message is self-explanatory —
  the LLM client can retry the full operation from scratch. No proxy
  intervention is needed for stale-ID recovery: the new IDE handles it
  gracefully.

  **Proxy behaviour during kill flow:** Step 1 of the kill flow
  ("immediately cancel all held requests") covers any in-progress
  long-poll call that is currently blocking on the proxy's HTTP
  connection. The proxy returns
  `"IDE frozen — restarting. Recovery typically takes 1–2 minutes.
  Any in-progress operations (builds, test runs) must be restarted
  fresh after reconnecting."`
  on the open connection before killing the IDE.

  **Write guard classification:** `ide_build_project` and
  `ide_run_tests` are non-retryable (write) because retrying them
  launches duplicate builds or test runs. Poll calls (re-calls with
  `buildId`/`runId`) are also non-retryable: retrying a poll against a
  dead registry is harmless but pointless. `ide_project_diagnostics` is
  retryable (read) since it reads without side effects.
- **"Install on Coding Agents" button:** When proxy is enabled,
  configures the well-known port (proxy port). When disabled,
  configures the IDE's direct port. No change to client config format.

## Testing Strategy

### Proxy module tests (no IntelliJ Platform dependency)

| Test | What it verifies |
|------|-----------------|
| `ProxyForwardingTest` | Requests forwarded to mock backend, response returned to client |
| `RetryOnDisconnectTest` | Mock backend goes down, proxy holds read request, backend comes back, request succeeds |
| `WriteGuardTest` | Write tool timeout returns error without retry; read tool retries |
| `HealthMonitorTest` | Parses `/health` JSON for healthy/frozen/degraded states |
| `EdtErrorRetryTest` | Mock returns HTTP 200 isError=true with EDT pattern; read tool held and retried; write tool passes error through; prefix loaded from metadata |
| `BufferingOnlyModeTest` | Proxy started without `--ide-restart-cmd` skips kill+relaunch on frozen IDE; still holds reads and fails writes |
| `DegradedWindowHoldTest` | Proxy holds reads and fails writes when health poll returns degraded state |
| `StartupGracePeriodTest` | Proxy waits 30 s before accepting clients when 29270 is unavailable at start |
| `Port29270CollisionTest` | After 30 s of 29270 refused with live parentPid, proxy returns diagnostic error |
| `CircuitBreakerTest` | After 3 restarts, proxy exits with code 1 instead of relaunching |
| `ToolMetadataFetchTest` | Proxy fetches classification manifest at startup; retries on failure; unknown tool defaults to write |
| `ParentWatcherTest` | Proxy exits when monitored PID disappears |
| `IdeRestarterTest` | Verifies kill command and launch command execution; runs on dedicated thread separate from Ktor |
| `TimeoutBudgetTest` | Proxy responds within configured budget even when backend is slow |
| `UnknownToolDefaultsToWriteTest` | Unrecognized tool name gets write (no-retry) semantics |

### Plugin integration tests

| Test | What it verifies |
|------|-----------------|
| `ProxyLauncherTest` | Child process spawned with correct arguments, correct JBR path; Process reference stored |
| `ProxyDeathRecoveryTest` | Proxy exits abnormally; watchdog detects within 30s and relaunches |
| `PortShiftTest` | Ktor binds to internal port when proxy enabled, well-known port when disabled |
| `PortShiftSequenceTest` | startServer(29270) completes before stopServer(29170) before ProxyLauncher.start() |
| `SettingsToggleTest` | Enabling proxy shifts port and spawns process; disabling calls stop() and proxy exits before Ktor rebinds 29170 |
| `InstallButtonTest` | "Install on Coding Agents" uses proxy port when enabled |
| `HealthEndpointTest` | `/index-mcp/health` returns heartbeat data, bypasses dispatcher even when EDT is frozen |
| `ToolMetadataEndpointTest` | `/index-mcp/tool-metadata` returns classification manifest from ToolRegistry |
| `ToolMetadataEndpointEdtPrefixTest` | `/index-mcp/tool-metadata` response includes `edtErrorPrefix` matching `ErrorMessages.EDT_UNRESPONSIVE_PREFIX` |
| `RestartCommandUnavailableTest` | When `ProcessHandle.Info.command()` returns empty, proxy starts without `--ide-restart-cmd`; notification shown |

### Manual testing protocol

1. Enable proxy in settings, verify proxy process visible in `ps`
2. Call `ide_find_class` via proxy port — verify response
3. Trigger a GC pause (`jcmd <pid> GC.run`) — verify request held and succeeds
4. Kill IDE process — verify proxy exits within 10s
5. Kill proxy process directly — verify watchdog restarts proxy within 30s
6. Restart IDE — verify new proxy spawns automatically
7. Disable proxy in settings — verify port shifts back, proxy exits cleanly

## Platform Considerations

| Concern | Solution |
|---------|---------|
| JBR path | `System.getProperty("java.home")` at spawn time |
| IDE restart command | Captured at proxy spawn time via `ProcessHandle.current().info().command()` + `.arguments()` — the actual JVM invocation, not reconstructed from `ApplicationInfo`. Handles Toolbox, EAP, non-standard install paths. |
| PID monitoring | `ProcessHandle.of(pid)` (Java 9+, all JBR versions) |
| Kill | `ProcessHandle.destroyForcibly()` — cross-platform |
| macOS restart | Execute captured JVM command directly (not `open -a`). Avoids `ApplicationInfo`→bundle-name mapping fragility. |
| Linux restart | Execute captured JVM command directly |
| Windows restart | Execute captured JVM command directly |

## Risks and Mitigations

| Risk | Mitigation |
|------|-----------|
| Extra HTTP hop adds latency | Loopback-only, measured in sub-ms. Negligible vs tool execution time. |
| Proxy itself crashes | In-process watchdog in `McpServerService` detects within 30s and relaunches the proxy automatically. |
| Write tool retry causes corruption | Write guard: forward once, never retry. Unknown tools default to write semantics. Classification owned by plugin via metadata endpoint — no dual-maintenance. |
| Kill threshold too aggressive | 120s is 30s above the fail-fast gate's 90s threshold. Conservative. Configurable via `--kill-threshold`. |
| Restart loop on broken IDE | Circuit breaker: max 3 restarts with exponential backoff (5s, 15s, 30s). Gives up and exits with code 1 after third failure. |
| HealthMonitor competing with tool calls | Dedicated `/index-mcp/health` endpoint bypasses `McpToolDispatcher`. Health checks never contend for dispatcher resources. |
| IdeRestarter blocked by Ktor deadlock | Dedicated single-thread executor for `IdeRestarter`, isolated from Ktor worker pool. |
| Port +100 collides | Internal ports (29270–29299) do not overlap with any IDE's default port (29170–29199). |
| SSE clients broken by proxy enable | SSE limitation documented in settings UI. SSE is a legacy transport; primary clients use Streamable HTTP. |
| Same-product multi-instance port conflict | Second instance's proxy fails to bind; MCP is unavailable for that instance. User notified to disable proxy on one instance. |

## References

- PR #296 — EDT Freeze Watchdog (rejected, maintainer review)
- PR #301 — EDT heartbeat fail-fast gate (merged, `edtResponsive` / `edtLastHeartbeatAgoMs` fields exist)
- `EdtHeartbeatService.kt` — heartbeat implementation
- `McpToolDispatcher.kt` — fail-fast gate, timeout handling
- `McpServerService.kt` — server lifecycle, watchdog
- `KtorMcpServer.kt` — Ktor transport layer
- Maintainer's approved architecture quote (PR #296 review comment)
