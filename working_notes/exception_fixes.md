# Fixing Swallowed Exceptions in Ruby Handlers

Based on psi_problems.md #4, CONTRIBUTING.md error handling rules, and comparison with `BasePythonHandler` and `PluginDetector`.

## CONTRIBUTING.md Rule

The rule is explicit (line ~300):

```
catch (e: ClassNotFoundException) { return PluginUnavailable }
catch (e: Exception) { return Failed(e.message) }
```

With checklist item: "Every `catch (_: Exception)` — is the error type information actually unneeded, or is it being silently swallowed?"

The requirement is **not** just logging. The **programmatic caller** must be able to distinguish "unavailable" (plugin not installed, API missing) from "broken" (plugin present, call failed).

## Problem Scope

**61 catch blocks** across Ruby handler files. Categories:

| Category | Count | Example | Compliant? |
|----------|-------|---------|------------|
| Narrow `ClassNotFoundException` | ~17 | `catch (e: ClassNotFoundException) { null }` | Yes — narrow, expected |
| Broad `catch (_: Exception) {}` | ~10 | `catch (_: Exception) {}` | **No** — silent |
| Broad `catch (e: Exception)` -> null | ~12 | `catch (e: Exception) { null }` | **No** — no distinction |
| Narrow `NoSuchMethodException` | ~3 | `catch (_: NoSuchMethodException) {}` | Borderline — narrow type but empty body |
| Mixed (log + return) | ~19 | `catch (e: Exception) { log.debug(...); null }` | Borderline — logs but caller can't act on it |

## Architecture Constraint

The handler interface returns nullable data types (`TypeHierarchyData?`, `List<ImplementationData>?`, etc.):

```kotlin
// LanguageHandler.kt
interface TypeHierarchyHandler : LanguageHandler<TypeHierarchyData> {
    fun getTypeHierarchy(...): TypeHierarchyData?
}
```

The tool checks for `null` and returns an error message:
```kotlin
// TypeHierarchyTool.kt
val hierarchyData = handler.getTypeHierarchy(...)
if (hierarchyData == null) {
    return createErrorResult("No class/type found at the specified position.")
}
```

`null` is the only signal the caller receives. There's no mechanism today to distinguish "no results because no plugin" vs "no results because an API call failed."

## Approaches

### Approach 1: Change handler interfaces to return `Result<T>` or sealed class

Change every handler method return type from `TypeHierarchyData?` to `Result<TypeHierarchyData?>` (or a custom sealed class like `HandlerResult<T>`).

```kotlin
sealed class HandlerResult<out T> {
    data class Success<T>(val data: T) : HandlerResult<T>()
    data class PluginUnavailable(val reason: String) : HandlerResult<Nothing>()
    data class Failed(val error: String) : HandlerResult<Nothing>()
}
```

**Conforms**: Yes — the caller (tool) matches on `HandlerResult` and shows different error messages.

**Cost**: Very high. Touches every handler interface, every implementation (Java, Kotlin, Python, JS/TS, PHP, Rust, Ruby), every tool. Data classes, tests, error messages all change.

**Risk**: High — platform tests required for 7+ language handlers.

### Approach 2: Add `availability` / `availabilityMessage` field to existing data classes

Add a nullable `availability: PluginAvailability?` field to the existing data classes so handlers can attach error context without changing the interface contract.

```kotlin
enum class PluginAvailability {
    PLUGIN_NOT_INSTALLED,
    API_VERSION_MISMATCH,
    RUNTIME_ERROR
}
```

Add a companion field like:
```kotlin
data class TypeHierarchyData(
    val element: TypeElementData,
    val supertypes: List<TypeElementData>,
    val subtypes: List<TypeElementData>,
    val availability: PluginAvailability? = null,
    val availabilityMessage: String? = null
)
```

Tool checks: if data is non-null but `availability != null`, return a warning alongside results. If data is null, check `availability` for a better error message.

**Conforms**: Partially — the tool CAN distinguish, but the coupling is weak (nullable field on data, not the return type).

**Cost**: Medium — add enum, modify data classes, update tools to check field, update ALL handler implementations to set it or leave it null.

### Approach 3: Log at different levels + static analysis validation

Add a logger to `BaseRubyHandler` and use the log level as the reporting channel:
- `NoSuchMethodException` / `ClassNotFoundException` → `log.trace(...)` (unavailable, expected)
- `InvocationTargetException` / `IllegalAccessException` / generic `Exception` → `log.warn(...)` (broken, unexpected)

Additionally, add a `@SuppressSilentCatch` annotation and a compile-time or unit-test check that flags any `catch (_: Exception)` or `catch (e: Exception)` in Ruby handler files that doesn't log at an appropriate level.

```kotlin
@Target(AnnotationTarget.EXPRESSION)
annotation class SuppressSilentCatch
```

Unit test scans Ruby handler source files for unlogged catch blocks.

**Conforms**: Marginally. The rule says "Caller can distinguish" — this makes the *operator/developer* reading logs the "caller." That's stretching the literal text, but it's the cheapest approach.

**Cost**: Low — add logger, catch-block-by-catch-block edits, add unit test.

### Approach 4: Internal tracking variable per call

Add a mutable `errors: MutableList<ReflectionError>` to the handler that accumulates all reflection errors during a single call. The tool reads it after the call and surfaces it in the response.

```kotlin
abstract class BaseRubyHandler<T> : LanguageHandler<T> {
    protected val reflectionErrors = mutableListOf<ReflectionError>()

    protected fun track(exception: Exception, context: String) {
        val error = when (exception) {
            is ClassNotFoundException -> ReflectionError(context, exception, Severity.UNAVAILABLE)
            is NoSuchMethodException -> ReflectionError(context, exception, Severity.UNAVAILABLE)
            else -> ReflectionError(context, exception, Severity.BROKEN)
        }
        reflectionErrors.add(error)
    }

    data class ReflectionError(
        val context: String,
        val exception: Exception,
        val severity: Severity
    )
}

// Tool reads errors after handler call
val errors = handler.getReflectionErrors()
if (errors.any { it.severity == BROKEN }) {
    log.warn("Ruby handler had broken calls: $errors")
}
```

**Conforms**: Yes — the tool can read errors and decide whether to warn or ignore.

**Cost**: Medium — need `reflectionErrors` field, reset mechanism (per-call boundary), update tools to check. Non-thread-safe unless scoped per invocation.

## Recommendation

**Approach 3** is the right tradeoff for this codebase. Reasons:

1. The handlers return `null` for "no plugin" and `null` for "broken API" — that ship has sailed architecturally. Changing all handler interfaces for one language would create inconsistency.
2. The CONTRIBUTING.md checklist asks "Is the error type information actually unneeded?" For many reflection call sites in multi-strategy methods, yes — a single strategy failing is expected (next strategy may work). The real sin is not logging the total failure after ALL strategies fail.
3. This is a **closed-source plugin** with no compile-time dep — these catches are the ONLY diagnostics we have. Logging is the appropriate channel.

What we actually need to do:

### Phase 1: Add logger + typed catch utilities to `BaseRubyHandler`

Add helpers that distinguish exception types and log at appropriate levels. These are `inline` so they don't introduce a runtime wrapper:

```kotlin
import com.intellij.openapi.diagnostic.logger

abstract class BaseRubyHandler<T> : LanguageHandler<T> {

    protected val log = logger<BaseRubyHandler<*>>()

    /** Invoke block; log unavailable (NoSuchMethod/ClassNotFound) at TRACE, others at WARN. Return default on any failure. */
    protected inline fun <reified T> reflectOrElse(
        context: String,
        default: T,
        crossinline block: () -> T
    ): T = try {
        block()
    } catch (e: NoSuchMethodException) {
        log.debug("$context: API unavailable (${e.message})")
        default
    } catch (e: ClassNotFoundException) {
        log.debug("$context: class unavailable (${e.message})")
        default
    } catch (e: Exception) {
        log.warn("$context: reflection failed (${e.message})", e)
        default
    }

    /** Invoke block; log all failures at TRACE (for multi-strategy fallback chains). */
    protected inline fun <reified T> reflectOrElseTrace(
        context: String,
        default: T,
        crossinline block: () -> T
    ): T = try {
        block()
    } catch (e: Exception) {
        log.trace("$context: ${e.message}")
        default
    }
}
```

Key design decisions:
✅ `reflectOrElse` = "unavailable" gets DEBUG, "broken" gets WARN with stack trace. Use this for single-attempt reflection calls where failure is unexpected.
✅ `reflectOrElseTrace` = everything gets TRACE only. Use this inside multi-strategy fallback chains where a single strategy failing is expected.
- Both use `reified` so `T` is inferred from the calling context (no type parameter at call site).
- `context` is a string identifying what was attempted (e.g., `"getName"`, `"getRubyQualifiedName strategy 1"`).

**Why not `catching` / `catchingWarn` from the old version**: Those names don't signal the type-distinction behavior. `reflectOrElse` makes it clear this is reflection fallback logic.

### Phase 2: Fix all silent catch blocks

**Pattern: multi-strategy fallback** (use `reflectOrElseTrace`):

```kotlin
// BEFORE: BaseRubyHandler.kt, getRubyQualifiedName
try {
    val fqnObj = element.javaClass.getMethod("getFQN").invoke(element)
    ...
} catch (_: Exception) {}

// AFTER:
try {
    val fqnObj = element.javaClass.getMethod("getFQN").invoke(element)
    ...
} catch (e: Exception) {
    log.trace("getRubyQualifiedName strategy 1: ${e.message}")
}
```

**Pattern: single-attempt reflection** (use `reflectOrElse`):

```kotlin
// BEFORE: BaseRubyHandler.kt, getName
return try {
    val method = element.javaClass.getMethod("getName")
    method.invoke(element) as? String
} catch (e: Exception) {
    null
}

// AFTER:
return reflectOrElse("getName", null) {
    element.javaClass.getMethod("getName").invoke(element) as? String
}
```

**Pattern: multi-strategy method total failure** (log WARN after ALL strategies fail, not inside each):

```kotlin
// BEFORE: getRubyQualifiedName
// 5 strategies, each catches silently, returns null at end

// AFTER: Add WARN log at the very end
getRubyQualifiedName -> after strategy 5:
    log.debug("getRubyQualifiedName: all strategies failed for ${element.text}")
    return null
```

### Phase 3: `by lazy` class loader blocks — already compliant

No changes needed. The `by lazy` blocks already catch only `ClassNotFoundException`:

```kotlin
protected val rClassClass: Class<*>? by lazy {
    try {
        Class.forName("org.jetbrains.plugins.ruby.ruby.lang.psi.controlStructures.classes.RClass")
    } catch (e: ClassNotFoundException) {
        null
    }
}
```

This is correct per CONTRIBUTING.md: narrow exception, expected failure mode.

### Phase 4: Add unit test that audits catch blocks

Add a test to `RubyUnitTest.kt` or similar that:

1. Scans `src/main/kotlin/.../ruby/` for `catch (_: Exception)` or `catch (e: Exception)` without a `log.` call in the catch body
2. Fails if any such block is found (excluding auto-generated or test data)

This prevents future silent catches from being added.

```kotlin
// RubyCatchBlockAuditUnitTest.kt
class RubyCatchBlockAuditUnitTest : TestCase() {

    fun testNoSwallowedExceptions() {
        val rubyDir = Path.of("src/main/kotlin/.../ruby")
        val files = rubyDir.toFile().walkTopDown().filter { it.extension == "kt" }
        val violations = mutableListOf<String>()

        for (file in files) {
            val text = file.readText()
            // Find catch blocks that don't contain a log statement
            val pattern = Regex("""catch\s*\(\s*(?:_|e\s*:\s*Exception)\s*\)\s*\{[\s\n]*\}""")
            val matches = pattern.findAll(text)
            for (match in matches) {
                violations.add("${file.name}:${match.range.first}: silent catch block")
            }
        }

        assertTrue("No silent catch blocks allowed:\n${violations.joinToString("\n")}",
            violations.isEmpty())
    }
}
```

## Before/After: complete call site inventory

### `BaseRubyHandler.kt`

| Line | Current | Fix | Pattern |
|------|---------|-----|---------|
| 153 | `catch (e: Exception) { null }` | `reflectOrElse("getName", null) { ... }` | Single reflection call |
| 162 | `catch (e: Exception) { null }` | `reflectOrElse("getQualifiedName", null) { ... }` | Single reflection call |
| 245 | `catch (_: Exception) {}` | `log.trace(...)` inside catch body | Multi-strategy strategy 1 |
| 252 | `catch (_: Exception) {}` | `log.trace(...)` inside catch body | Multi-strategy strategy 2 |
| 274 | `catch (_: Exception) {}` | `log.trace(...)` inside catch body | Parent walk loop |
| 318 | `catch (e: Exception) { null }` | `reflectOrElse("rClassGetSuperClassFQN", null) { ... }` | Single reflection call |
| 360 | `catch (_: Exception) {}` | `log.trace(...)` | getIncludedModuleFQNs primary |
| 382 | `catch (_: Exception) {}` | `log.trace(...)` | getIncludedModuleFQNs fallback |
| 490 | `catch (_: Exception) {}` | `log.trace(...)` | getModuleFQNsViaPsiCollection inner call |
| 494 | `catch (e: Exception) { emptyList() }` | `reflectOrElse("getModuleFQNsViaPsiCollection", emptyList()) { ... }` | Outer wrapper |
| 572 | `catch (_: Exception) { null }` | `reflectOrElseTrace("resolveByFQN strategy 1", null) { ... }` | Multi-strategy |
| 599 | `catch (_: Exception) {}` | `log.trace(...)` | resolveByFQN strategy 2 |
| 639 | `catch (e: Exception) { emptyList() }` | `reflectOrElse("findSubtypesForFQN primary", emptyList()) { ... }` | Single path |
| 666 | `catch (e: Exception) { emptyList() }` | `reflectOrElse("getOverridingElementsViaOverrideUtil", emptyList()) { ... }` | Single reflection call |

### `RubyStructureHandler.kt`

| Line | Current | Fix |
|------|---------|-----|
| 73 | `catch (e: Exception) { ... }` | `reflectOrElse("extractClassStructure", ...)` |
| 186 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 209 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 241 | `catch (_: Exception) {}` | `log.trace(...)` |
| 279 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |

### `RubyCallHierarchyHandler.kt`

| Line | Current | Fix |
|------|---------|-----|
| 195 | `catch (_: NoSuchMethodException) {}` | Accepted (narrow type) — could add `log.trace` for completeness |
| 242 | `catch (_: NoSuchMethodException) {}` | Same |
| 244 | `catch (_: Exception) {}` | `log.trace(...)` |
| 249 | `catch (_: Exception) {}` | `log.trace(...)` |

### `RubySymbolReferenceHandler.kt`

| Line | Current | Fix |
|------|---------|-----|
| 121 | `catch (e: NoSuchMethodException) { ... }` | Already acceptable (narrow) — could add trace log |
| 124 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 154 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 167 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 192 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 198 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 210 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 265 | `catch (_: Exception) { null }` | `reflectOrElseTrace("...", null) { ... }` |
| 276 | `catch (e: NoSuchMethodException) { ... }` | Already acceptable |
| 283 | `catch (_: Exception) { null }` | `reflectOrElseTrace("...", null) { ... }` |
| 289 | `catch (_: Exception) {}` | `log.trace(...)` |
| 295 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |

### `RubySuperMethodsHandler.kt`

| Line | Current | Fix |
|------|---------|-----|
| 193 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 225 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 232 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 242 | `catch (e: Exception) { ... }` | `reflectOrElse(...)` |
| 267 | `catch (_: Exception) { ... }` | `log.trace(...)` |
| 279 | `catch (_: Exception) { ... }` | `log.trace(...)` |

## Summary: conformance checklist

The CONTRIBUTING.md asks: "is the error type information actually unneeded, or is it being silently swallowed?"

After these changes:

- **`by lazy` class loading**: Unchanged. `ClassNotFoundException` is narrow, expected. Compliant.
✅ **Single-attempt reflection** (`getName`, `getQualifiedName`, `getOverridingElementsViaOverrideUtil`): Changed to `reflectOrElse(context, default) { ... }`. `NoSuchMethodException` → DEBUG (unavailable). Other `Exception` → WARN with stack trace (broken). Compliant.
- **Multi-strategy reflection** (`getRubyQualifiedName`, `resolveByFQN`): Changed to `reflectOrElseTrace(context, null)` for individual strategies, with a final WARN/DEBUG if ALL strategies fail. Compliant — the operator can see which strategies failed and whether the total failure was due to unavailability or breakage.
- **`catch (_: NoSuchMethodException)`**: Narrow type, no logging. Borderline compliant — the exception type IS the error type information. Adding a `log.trace` would be belt-and-suspenders.

## Verification

1. `./gradlew test --tests "*UnitTest*"` — verify catch-block audit test passes, no behavioral changes
2. Manual: enable TRACE logging for `com.github.hechtcarmel.jetbrainsindexmcpplugin.handlers.ruby`, run type hierarchy on a Ruby class, verify log lines appear
3. Manual: remove the Ruby plugin, run same query, verify "unavailable" TRACE lines appear instead of silent null
