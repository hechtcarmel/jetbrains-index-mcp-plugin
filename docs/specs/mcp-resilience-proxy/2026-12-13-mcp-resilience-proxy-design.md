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
GET /index-mcp/tool-metadata → {"tools": [{"name": "ide_find_references", "retryable": true}, ...]}
```

Both bypass `McpToolDispatcher`. The health endpoint reads directly from
`EdtHeartbeatService`. The metadata endpoint reads from `ToolRegistry`.
Neither requires project context.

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
    ├── ParentWatcherTest.kt
    ├── IdeRestarterTest.kt
    ├── CircuitBreakerTest.kt
    ├── TimeoutBudgetTest.kt
    └── UnknownToolDefaultsToWriteTest.kt

plugin (existing)/
├── ProxyLauncher.kt            # Spawns and monitors the child process
├── ProxySettings.kt            # Settings UI additions
└── ProxyLifecycleTest.kt       # Integration tests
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

The proxy holds read requests for up to **25 s** before giving up. This
value is set conservatively below Claude Code's observed 30 s HTTP read
timeout, so the proxy can always deliver a graceful response before the
client closes the connection. The invariant must hold: **proxy retry
deadline < client HTTP timeout**. If the IDE does not recover within
25 s, the proxy returns an MCP tool error:
`"IDE temporarily unavailable — recovering. Retry shortly."`
This keeps the client's own retry loop alive instead of hard-failing
the transport.

#### Transient outage — EDT-semantic error (HTTP 200, isError=true)

When the EDT is frozen but Ktor workers remain responsive (EDT-exclusive
freeze), `McpToolDispatcher.callInEpoch` returns `CallToolResult.error`
synchronously. Ktor sends this as HTTP 200 with `isError=true`. The proxy
receives a successful HTTP response — transport retry does not trigger.

`ResponseInspector` inspects every response body. If `isError=true` and
the error text matches the prefix `"IDE UI thread has been unresponsive for"`,
the proxy applies the same read/write routing logic as for transport failures:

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
Proxy health monitor → ide_index_status → edtLastHeartbeatAgoMs > 120000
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
to bind the well-known port as the proxy port and both attempt to bind
the internal port. The second instance's proxy will fail to bind the
well-known port (address in use). In this case, `ProxyLauncher` catches
the bind failure, logs an error notification ("Resilience proxy could
not start: port 29170 already in use — running in direct mode"), and
`McpServerService` binds to the well-known port directly instead. The
second instance runs without proxy protection; this is an unsupported
configuration. Running multiple instances of different products (IntelliJ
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
up to 30 s for a successful `ide_index_status` response on port 29270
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

| `edtLastHeartbeatAgoMs` | Interpretation | Proxy action |
|-------------------------|---------------|--------------|
| < 90,000 | Healthy | Forward normally |
| 90,000–120,000 | Degraded | Forward read requests; hold if error received; log warning |
| > 120,000 | Frozen | Kill + relaunch + exit (circuit breaker applies) |
| Connection refused | IDE down | Buffer read requests, fail writes |

The 90s threshold aligns with `EdtHeartbeatService.UNRESPONSIVE_THRESHOLD_MS`.
The 120s kill threshold provides a 30s buffer above the fail-fast gate
to avoid racing with legitimate recovery.

### Write Safety

The proxy parses the JSON-RPC request body to extract `params.name`.
Tools are classified:

**Write tools (forward once, never retry):**
All tools that modify files, project state, IDE state, or lifecycle:
`ide_refactor_rename`, `ide_move_file`, `ide_edit_member`,
`ide_replace_member`, `ide_insert_member`, `ide_replace_text_in_file`,
`ide_create_file`, `ide_change_signature`, `ide_refactor_safe_delete`,
`ide_convert_java_to_kotlin`, `ide_optimize_imports`, `ide_reformat_code`,
`ide_structural_search_replace`, `ide_rename_module`, `ide_import_modules`,
`ide_create_module`, `ide_open_workspace`, `ide_open_project`,
`ide_close_project`, `ide_restart`, `ide_install_plugin`,
`ide_reload_project`, `ide_link_build_system`,
`ide_build_project`, `ide_run_tests`,
`ide_enroll_all_projects`, `ide_release_all_projects`,
`ide_release_project`, `ide_set_all_project_modes`, `ide_set_project_mode`,
`ide_set_lifecycle_log_file`, `ide_set_power_save_mode`, `ide_open_file`.

**Read tools (safe to retry):**
`ide_find_references`, `ide_find_definition`, `ide_find_class`,
`ide_find_file`, `ide_find_symbol`, `ide_search_text`, `ide_index_status`,
`ide_diagnostics`, `ide_project_diagnostics`, `ide_type_hierarchy`,
`ide_call_hierarchy`, `ide_find_implementations`, `ide_find_super_methods`,
`ide_file_structure`, `ide_read_file`, `ide_get_active_file`,
`ide_list_tests`, `ide_symbol_info`, `ide_project_status`,
`ide_get_project_modes`, `ide_lifecycle_log`, `ide_sync_files`.

Note: `ide_project_diagnostics` is a read-only long-poll (like
`ide_diagnostics`) and is correctly classified as retryable. The
long-poll tools `ide_build_project` and `ide_run_tests` are write tools
because they trigger side effects (compilation, test execution); retrying
them would launch duplicate runs.

The classification is exhaustive for all tools registered in the current
codebase. When new tools are added to the plugin, they default to
**write** (safe default — no retry) until this classification is updated.

### Process Lifecycle

**Spawn:** Plugin calls `ProxyLauncher.start()` during
`McpServerService.initialize()` when the setting is enabled:

```
<jbr>/bin/java -jar <plugin-dir>/proxy.jar \
  --listen 29170 \
  --target 29270 \
  --parent-pid <ide-pid> \
  --ide-restart-cmd <captured-launch-command> \
  --kill-threshold 120
```

The JBR path is `System.getProperty("java.home")` at spawn time.
The IDE restart command is captured at spawn time by `ProxyLauncher`
using `ProcessHandle.current().info().command()` and
`ProcessHandle.current().info().arguments()` — this records the actual
invocation used to start the JVM, not a reconstructed ApplicationInfo
string. This correctly handles Toolbox installations, EAP builds, and
non-standard install paths. The command and arguments are joined and
passed as `--ide-restart-cmd`.

`ProxyLauncher` stores the returned `Process` reference.

**Run:** Proxy polls `ProcessHandle.of(parentPid)` every 5 s. Exit
condition uses `.isAlive()` not `.isPresent()`:
`ProcessHandle.of(parentPid).map { it.isAlive() }.orElse(false) == false`.
This correctly handles zombie processes on Unix where the PID remains in
the process table after exit but `isAlive()` returns `false`.

**Kill + relaunch:** When the heartbeat exceeds the kill threshold:
1. **Immediately** cancel all held read requests and return MCP tool
   errors (`"IDE frozen — restarting. Retry in ~30 s."`). Do not wait
   for the next ParentWatcher poll cycle. This ensures held requests
   are not silently dropped during the up-to-5 s poll gap.
2. `ProcessHandle.of(parentPid).ifPresent { it.destroyForcibly() }`.
   The `ifPresent` guard handles the race where the IDE exits in the
   instant between the kill decision and the kill call.
3. Execute `--ide-restart-cmd` via `ProcessBuilder`
4. Exit with code 0 (parent PID gone triggers normal exit)

The new IDE instance starts, the plugin initializes, and
`ProxyLauncher.start()` spawns a fresh proxy.

**Proxy crash recovery:** If the proxy process dies while the IDE is
still running (OOM, unhandled exception), `ProxyLauncher` detects this
via the existing `McpServerService` watchdog alarm (which runs every 30s).
The watchdog checks `proxyLauncher.isAlive()` in addition to the Ktor
server state. If the proxy is dead but was not intentionally stopped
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
- **Fail-fast gate (`McpToolDispatcher`):** Returns immediate errors
  when EDT is unresponsive for >90s. With the proxy, these errors are
  caught and can trigger the proxy's retry/kill logic instead of
  reaching the client. When `ide_index_status` itself hits this gate,
  the proxy treats the tool error as a Degraded state signal. During
  the degraded window (90–120 s), the proxy holds read requests rather
  than delivering gate errors to the client.
- **Long-poll tools** (`ide_build_project`, `ide_run_tests`,
  `ide_project_diagnostics`, `ide_open_project`, `ide_open_workspace`):
  These execute synchronously to completion — they block the HTTP
  connection until done and do **not** return an async operation ID.
  When the IDE is killed mid-execution, the proxy's kill flow step 1
  ("immediately cancel all held requests") covers these: the proxy
  returns `"IDE frozen — restarting. Retry in ~30 s."` on the open
  HTTP connection before killing the IDE. The client can retry the
  full operation from scratch against the new IDE.
  Note: `ide_build_project` and `ide_run_tests` are classified as write
  tools (no retry by proxy) since retrying them would launch duplicate
  builds or test runs. `ide_project_diagnostics` is a read tool
  (retryable) since it reads without side effects.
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
| `HealthMonitorTest` | Parses `ide_index_status` JSON for healthy/frozen states; detects tool-error escalation to Frozen after 30 s |
| `DegradedWindowHoldTest` | Proxy holds reads and fails writes when health poll returns degraded state |
| `StartupGracePeriodTest` | Proxy waits 30 s before accepting clients when 29270 is unavailable at start |
| `Port29270CollisionTest` | After 30 s of 29270 refused with live parentPid, proxy returns diagnostic error |
| `ParentWatcherTest` | Proxy exits when monitored PID disappears |
| `IdeRestarterTest` | Verifies kill command and launch command execution |
| `TimeoutBudgetTest` | Proxy responds within configured budget even when backend is slow |
| `UnknownToolDefaultsToWriteTest` | Unrecognized tool name gets write (no-retry) semantics |

### Plugin integration tests

| Test | What it verifies |
|------|-----------------|
| `ProxyLauncherTest` | Child process spawned with correct arguments, correct JBR path |
| `PortShiftTest` | Ktor binds to internal port when proxy enabled, well-known port when disabled |
| `PortShiftSequenceTest` | startServer(29270) completes before stopServer(29170) before ProxyLauncher.start() |
| `SettingsToggleTest` | Enabling proxy shifts port and spawns process; disabling calls stop() and proxy exits before Ktor rebinds 29170 |
| `InstallButtonTest` | "Install on Coding Agents" uses proxy port when enabled |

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
| Write tool retry causes corruption | Write guard: forward once, never retry. Unknown tools default to write semantics. |
| Kill threshold too aggressive | 120s is 30s above the fail-fast gate's 90s threshold. Conservative. Configurable via `--kill-threshold`. |
| Port +100 collides | Unlikely on loopback. Could add a setting if it becomes an issue. |
| SSE clients broken by proxy enable | SSE limitation documented in settings UI. SSE is a legacy transport; primary clients use Streamable HTTP. |
| Same-product multi-instance port conflict | Second instance's proxy fails to bind, falls back to direct mode with user notification. |

## References

- PR #296 — EDT Freeze Watchdog (rejected, maintainer review)
- PR #301 — EDT heartbeat fail-fast gate (merged, `edtResponsive` / `edtLastHeartbeatAgoMs` fields exist)
- `EdtHeartbeatService.kt` — heartbeat implementation
- `McpToolDispatcher.kt` — fail-fast gate, timeout handling
- `McpServerService.kt` — server lifecycle, watchdog
- `KtorMcpServer.kt` — Ktor transport layer
- Maintainer's approved architecture quote (PR #296 review comment)
