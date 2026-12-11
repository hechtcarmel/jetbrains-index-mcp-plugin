# Add Ruby language support (type/call hierarchy, structure, super-methods, symbol refs)

## Summary

Adds full Ruby support to the MCP navigation tools (`ide_type_hierarchy`, `ide_call_hierarchy`, `ide_find_super_methods`, `ide_file_structure`, `ide_find_symbol`) via a new `handlers/ruby/` handler family, plus the plumbing needed to run against a **closed-source, non-bundled** Ruby plugin and to report **method-resolution provenance** back to callers.

Spans `c42d121` (scaffolding) → HEAD. Core new code: `BaseRubyHandler` (834 LoC) + five handlers, wired through `LanguageHandlerRegistry`, backed by ~4,000 LoC of unit + platform tests.

---

## Why Ruby is different from the existing languages

Every other supported language (Java, Kotlin, PHP, Rust) is either bundled or statically resolvable. Ruby breaks three assumptions the existing handlers were built on:

1. **No single-inheritance tree.** Ruby's method lookup is an MRO (method resolution order) built from `include` / `prepend` / `extend` mixins layered around the classic superclass chain. A "parent" in a hierarchy is not necessarily a superclass — it can be a module mixed in three different ways, each of which lands in a *different position* in the lookup order.

   2. **The Ruby plugin is not bundled and not open.** It ships only in RubyMine / IntelliJ Ultimate. We cannot link against its PSI (`RClass`, `RModule`, `RMethod`, `RCallExpression`) at compile time, and it may be entirely absent at runtime. **All Ruby PSI access is therefore via reflection.**

3. **FQN resolution is ambiguous.** Open classes, re-opened namespaces, and dynamic definitions mean no single API reliably returns a fully-qualified name. Resolution requires a layered strategy with fallbacks of decreasing fidelity.

---

## Changes required because the Ruby plugin isn't always available

- **Optional dependency wiring** — `plugin.xml` gains `<depends optional="true" config-file="ruby-features.xml">org.jetbrains.plugins.ruby</depends>`; the plugin loads and functions with or without Ruby present.
- **Runtime detection** — new `PluginDetectors.ruby`, which probes a fallback PSI class (`...psi.controlStructures.classes.RClass`) to confirm the plugin is actually loaded, not just declared.
- **Guarded, reflective registration** — `RubyHandlers.register()` early-returns when `PluginDetectors.ruby.isAvailable` is false, then `Class.forName`-probes the required PSI classes and catches `ClassNotFoundException` so a partial/mismatched plugin never crashes registration.
- **Reflection-only resolution** — `ClassResolver` gains a Ruby branch (`RubyInheritanceIndex.getElements(...)` + `FQN.of(...)`, all reflective) gated behind the availability check, keeping zero compile-time coupling to the closed plugin.
- **Layered resolution with graceful degradation** — `BaseRubyHandler` FQN/MRO resolution runs PSI `qualifiedName` → `StubIndex` (`RubyClassModuleNameIndex`, `RubyInheritanceResolutionIndex`) → **text-scan fallback** (`extractModuleNamesFromText`) so partial results are still returned when the richer indices don't answer.
- **Tests that survive a missing plugin** — split into two tiers:
  - *Pure unit tests* (`*UnitTest`, extend `TestCase`) — exercise regexes, signature derivation, and format validation with **no PSI/IDE/plugin**; MockK is used to force `PluginDetectors` state where registration is under test.
  - *Platform tests* (`*PlatformTest`, extend `BasePlatformTestCase`) — gate at runtime via `shouldRunTest() = PluginDetectors.ruby.isAvailable && super.shouldRunTest()` (IntelliJ-native skip, no failure) plus `Assume.assumeTrue` capability gates. They skip cleanly on machines without the plugin and only run when it's provisioned.
- **Dev/CI tooling** — `scripts/ruby-plugin-tests` and a helper to enable/disable the live Ruby plugin, so contributors can run the platform tier locally; `build.gradle.kts` naming filters keep `*PlatformTest` classes out of the headless `*UnitTest` run (they would otherwise hang).

---

## Provenance tracking (the `via` field)

Because Ruby's MRO mixes in modules through distinct mechanisms, a hierarchy/super-method result is only meaningful if the caller knows **how** each parent entered the chain. This PR adds a provenance channel end-to-end:

- New `via: String` field on `InheritanceNode` (`LanguageHandler.kt`) and mirrored `via: String?` on the tool-model `SymbolMatch` (`ToolModels.kt`).
- Values: `"superclass"` (default), `"include"`, `"prepend"`, `"extend"` — mapped from the Ruby call kind (`INCLUDE_CALL` / `PREPEND_CALL` / `EXTEND_CALL`) in `BaseRubyHandler`, and emitted with the correct MRO ordering by `RubySuperMethodsHandler` (prepended modules above the class, included modules below, extended modules for singleton/class methods).
- **Back-compat by design:** the field defaults to `"superclass"`, so every existing non-Ruby producer is unchanged and every existing consumer keeps working. Languages that don't distinguish mixin provenance simply never set it.

This makes results trustworthy: a consumer can tell a genuine superclass override from a module mixin, and (combined with the layered resolver) reason about how confident the resolution is.

---

## Files of note

- `handlers/ruby/BaseRubyHandler.kt` — shared reflective PSI access, FQN resolution, MRO/mixin walking, text-scan fallback.
- `handlers/ruby/Ruby{TypeHierarchy,CallHierarchy,SuperMethods,Structure,SymbolReference}Handler.kt` — the five language handlers.
- `handlers/ruby/RubyHandlers.kt` — availability-guarded, reflective registration entry point.
- `util/PluginDetectors.kt`, `util/ClassResolver.kt` — detection + reflective FQN lookup.
- `handlers/LanguageHandler.kt`, `tools/models/ToolModels.kt` — `via` provenance field.
- `resources/META-INF/{plugin.xml,ruby-features.xml}` — optional-dependency wiring.
- `src/test/.../handlers/ruby/*` — 12 test classes (6 unit, 6 platform) + `testData/ruby/structure/full_structure.rb`.

## Testing

- Unit tier runs everywhere (no plugin needed).
- Platform tier runs when the Ruby plugin is provisioned (`localRubyPluginPath` / `platformPlugins` in `gradle.properties`) and self-skips otherwise — verified: absent-plugin runs produce skips, not failures.

---

Note: the diff range still contains some scratch/working files (`*.bak`, `tests.out`, `tests_needed.md`, several `*_pr.md`/`*fixes.md` drafts). Recommend removing those before merge.
