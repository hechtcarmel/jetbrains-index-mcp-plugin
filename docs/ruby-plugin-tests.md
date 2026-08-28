# Running the Ruby Plugin Tests

This document describes how to configure and run the Ruby handler tests 
(`Ruby*`) from scratch.

---

## Quick Steps

```bash
# 1. Confirm the Ruby plugin lib directory exists and contains ruby.jar
PLUGIN_DIR="/Users/dueberb/Library/Application\ Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/"
ls "$PLUGIN_DIR"

# 2. Add to ~/.gradle/gradle.properties (substitute your IDEA version and username)
cat >> ~/.gradle/gradle.properties <<'EOF'
platformVersion=2025.3.2
localRubyPluginPath=/Users/dueberb/Library/Application Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/ruby.jar
EOF

# 3. Run the Ruby platform tests
./gradlew test --tests "*Ruby*"
```

---

## Prerequisites

| Requirement | Notes |
|---|---|
| IntelliJ IDEA Ultimate installed locally | The Ruby plugin requires Ultimate; Community editions will not work |
| Ruby plugin installed in that IDEA | Install via **Settings > Plugins > Ruby** inside IDEA Ultimate |
| JDK 17+ | Required by the Gradle build |

The Ruby plugin is **not** available on the JetBrains Marketplace for free download — it ships with
RubyMine or as an optional plugin for IDEA Ultimate. You must have a valid license.

---

## Why a special configuration is needed

The Ruby plugin (`org.jetbrains.plugins.ruby`) has three hard module dependencies that
`BasePlatformTestCase` does not load by default:

- `com.intellij.modules.ultimate` — Ruby requires IDEA Ultimate
- `com.intellij.modules.json` — Ruby contributes file-type extensions
- `org.jetbrains.plugins.yaml` — Ruby contributes YAML support

Without these, the plugin is disabled at test startup with the message:

```
depends on 'com.intellij.modules.ultimate' which is not installed
```

When that happens, `.rb` files resolve to plain TEXT, and every Ruby platform test
skips via `Assume.assumeTrue` rather than failing noisily.

Additionally, the Ruby plugin on the Marketplace is a paid, closed-source artifact.
Downloading it via `platformPlugins` causes a Kotlin version mismatch between the
locally-built plugin and the downloaded Ruby plugin JAR. The correct approach is to
point the build at the already-installed copy on disk.

---

## Configuration

All configuration is done via Gradle properties. 

### 1. Find your Ruby plugin path

The Ruby plugin directory is inside your IDEA Ultimate installation's user data:

```
~/Library/Application Support/JetBrains/IntelliJIdea<version>/plugins/ruby/lib/
```

Example (macOS, IDEA 2025.3):

```
/Users/<you>/Library/Application Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/
```

Verify the path exists and contains `ruby.jar`:

```bash
ls ~/Library/Application\ Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/
```

### 2. Set the Gradle properties

Add these two lines to `~/.gradle/gradle.properties`:

```properties
# Must match the IDEA version whose Ruby plugin you are pointing at
platformVersion=2025.3.2

# Path to the locally-installed Ruby plugin JAR (`localPlugin` needs
# a JAR with META-INF/plugin.xml, not a directory)
localRubyPluginPath=/Users/<you>/Library/Application Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/ruby.jar
```

> **platformVersion** must match the IDEA version that owns the Ruby plugin directory.
> Mismatches cause binary incompatibilities at runtime.

> **localRubyPluginPath** must point to the `ruby.jar` file inside the
> `lib/` subdirectory of the Ruby plugin. `localPlugin(file(...))` requires
> a JAR with a `META-INF/plugin.xml` — pointing at the `lib/` directory
> itself does not work.

---

## What `build.gradle.kts` does with these properties

When `localRubyPluginPath` is set, `build.gradle.kts` automatically:

1. Calls `localPlugin(file(localRubyPluginPath))` to add the Ruby plugin as a test dependency.
2. Adds `bundledModules("com.intellij.modules.ultimate", "com.intellij.modules.json", "org.jetbrains.plugins.yaml")`
   so the module dependency checks pass and the Ruby plugin initializes correctly.

No code changes are required — the properties alone activate the Ruby test path.

---

## Running the tests

```bash
./gradlew test --tests "*ruby.Ruby*PlatformTest" \
  -PplatformVersion=2025.3.2 \
  "-PlocalRubyPluginPath=/Users/<you>/Library/Application Support/JetBrains/IntelliJIdea2025.3/plugins/ruby/lib/ruby.jar"
```

Or, if the properties are already in `~/.gradle/gradle.properties`:

```bash
./gradlew test --tests "*ruby.Ruby*PlatformTest"
```

Expected result (as of the initial implementation):

```
TOTAL=69  PASSED=69  FAILED=0  SKIPPED=0
```

---

## How tests guard against a missing plugin

Every Ruby platform test class contains a `requireRubyPlugin()` helper called at the
top of each test:

```kotlin
private fun requireRubyPlugin() {
    Assume.assumeTrue(
        "Ruby plugin not available — set localRubyPluginPath or platformPlugins in gradle.properties",
        PluginDetectors.ruby.isAvailable
    )
    val handler = LanguageHandlerRegistry.getTypeHierarchyHandler(
        myFixture.addFileToProject("__gate__.rb", "class Gate; end")
    )
    Assume.assumeTrue(
        "RubyTypeHierarchyHandler not registered — plugin present but handler not wired",
        handler is RubyTypeHierarchyHandler
    )
}
```

If `localRubyPluginPath` is not set, all tests in Ruby platform test classes skip
(reported as `SKIPPED`, not `FAILED`). This is intentional — CI does not have the
Ruby plugin available and must not fail because of it.

---

## Test files

| File | What it covers |
|---|---|
| `RubyStructureHandlerPlatformTest.kt` | `ide_file_structure` — classes, modules, methods, nesting |
| `RubyTypeHierarchyPlatformTest.kt` | `ide_type_hierarchy` — inheritance, mixins, module nesting |
| `RubyCallHierarchyHandlerPlatformTest.kt` | `ide_call_hierarchy` — callers, callees, scope/filtering |
| `RubyFindSuperMethodsHandlerPlatformTest.kt` | `ide_find_super_methods` — override chains, mixins |

All fixtures are in `src/test/testData/ruby/`.

---

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| All Ruby tests SKIPPED | `localRubyPluginPath` not set or wrong path | Verify path contains `ruby.jar` |
| `depends on 'com.intellij.modules.ultimate'` | `bundledModules` not applied | Ensure `localRubyPluginPath` is set (the `bundledModules` call is conditional on it) |
| `ClassNotFoundException` for Ruby PSI classes | `platformVersion` mismatches the Ruby plugin version | Set `platformVersion` to match the IDEA version that owns the plugin |
| Kotlin version mismatch at runtime | Using `platformPlugins` to download Ruby instead of `localPlugin` | Use `localRubyPluginPath` instead of `platformPlugins` for the Ruby plugin |
