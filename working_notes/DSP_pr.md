# Ruby Language Handler — PR Summary

## Overview

Adds comprehensive Ruby language support to the JetBrains MCP Index plugin, enabling IDE navigation and refactoring tools for Ruby codebases in Rubymine and IntelliJ IDEA with the Ruby plugin. All interaction with the closed-source Ruby plugin uses reflection (`Class.forName()` + `.invoke()`), with zero compile-time dependency.

## What's Added

### 7 Handler Files (source)
| File | Role |
|------|------|
| `BaseRubyHandler.kt` | Shared reflection layer: lazy `Class.forName` for 15+ Ruby PSI/index classes, FQN resolution, mixin extraction, subtype discovery, lexical-scope-aware resolution |
| `RubyCallHierarchyHandler.kt` | Callers via `ReferencesSearch.search()` + override chain; callees via `PsiTreeUtil` + `getPsiCommand().getReference().resolve()` |
| `RubyTypeHierarchyHandler.kt` | Supertypes via superclass walk + mixin collection; subtypes via stub index queries + `RubyOverrideImplementUtil.getOverridingElements` |
| `RubySuperMethodsHandler.kt` | Full Ruby MRO walk with provenance tagging (`via: "superclass" \| "include" \| "prepend" \| "extend"`) |
| `RubyStructureHandler.kt` | File structure: classes, modules, methods, constants with signatures and nesting |
| `RubySymbolReferenceHandler.kt` | Symbol resolution: `Module::Class#method`, `Module::Class#method?`, `Module::Class.method`, bare class names |
| `RubyHandlers.kt` | Registration entry point for all 5 Ruby handlers |


### 8 Unit Test Files + 6 Platform Test Files
- Unit tests (fast, no IDE): mock-based metadata, `canHandle` gating, registry wiring, null contracts, FQN reconstruction, symbol regex patterns, MRO order
- Platform tests (CI-only, require Ruby plugin): real `.rb` fixture-driven tests for all handlers, including scope filtering, deep chains, edge cases, error paths

### Minimal Registration Wiring
- `LanguageHandlerRegistry.kt`: +1 line — Ruby handler registration entry
- `PluginDetectors.kt`: +2 lines — Ruby plugin detector (`org.jetbrains.plugins.ruby`)
- `build.gradle.kts`: +1 line — test dependency

---

## Special Processing: Call & Type Hierarchy

### Call Hierarchy (`RubyCallHierarchyHandler`)

**Callers** (who calls this method) uses two passes:

1. **Direct references**: `ReferencesSearch.search(rMethod, searchScope)` — the standard IntelliJ platform API — finds all PsiReference elements pointing to the target RMethod. The enclosing RMethod of each reference becomes a caller node.

2. **Override chain** (Ruby-specific): After collecting direct callers, also searches for callers of *overridden* (parent) methods via `RubyOverrideImplementUtil.getOverriddenMethods()` — a Ruby plugin symbol-tree method that returns all ancestor methods this method overrides. This ensures callers of `Animal#speak` also appear in the call hierarchy of `Dog#speak` when `Dog` overrides `speak`. Critical for Ruby's open, mixin-heavy override model.

**Callees** (what this method calls) resolves method-call targets by:
- Collecting all PsiElement descendants of the method body
- Filtering to those that have a `getReference()` method (RIdentifierImpl nodes)
- Resolving each reference to its target RMethod
- De-duplicating by name+file

Cycle detection uses a `visited` set keyed on `file:line:class.method`. Recursion bounded to max 50 stack depth and 20 results per level.

### Type Hierarchy (`RubyTypeHierarchyHandler`)

**Supertypes** (parents of a class/module) walks two parallel trees:

1. **Superclass chain**: For RClass elements, calls `getSuperClassFQN()` → resolves via `RubyClassModuleNameIndex.find()` filtered by full FQN match. Continues recursively up the chain. Uses **lexical-scope-aware resolution** (`resolveByFQNRelative`): when `class Dog < Animal` appears inside `module NS`, the raw superclass FQN "Animal" is resolved by trying `NS::Animal` first, then `Animal` — matching Ruby's constant lookup semantics.

2. **Mixin modules**: Collects `include`/`extend`/`prepend` targets via three fallback strategies:
   - `getIncludedModules()` reflection (primary, works on RClass)
   - `PsiTreeUtil.collectElementsOfType(RCall)` + `getCallData()` (works on both RClass and RModule)
   - Regex text-scan for `include ModuleName` patterns (tertiary fallback)

**Subtypes** (children of a class/module) uses two strategies:

1. **Class inheritance**: Queries `RubyInheritanceResolutionIndex$ForSuperClasses` stub index (maps superclass FQN → subclass elements). Falls back through a 3-tier chain: direct FQN match → "Object::" prefix → namespaced short-name lookup with lexical resolution of each candidate's superclass.

2. **Module mixins**: Calls `RubyOverrideImplementUtil.getOverridingElements()` — the Ruby plugin's own "Find Implementations" method backed by the v2 ClassModuleSymbol tree. Returns all classes/modules that include/extend/prepend the target module. O(1) indexed lookup, matches IDE behavior exactly.

### Super Methods (`RubySuperMethodsHandler`)

Walks the **full Ruby Method Resolution Order (MRO)** and tags each parent with provenance:

For instance methods:
1. Modules `include`d by the declaring class (`via: "include"`)
2. Superclass chain, expanding each superclass as: `prepend` → the class itself (`via: "superclass"`) → `include`

For class methods (`def self.foo`):
1. Modules `extend`ed by the declaring class (`via: "extend"`)
2. Bare superclass chain (no prepend/include mixin expansion)

This is finer-grained than `RubyOverrideImplementUtil.getOverriddenMethods()`, which returns a flat, undifferentiated list. Walking the MRO ourselves surfaces *how* each parent entered the method-lookup chain — critical for understanding `super` dispatch in Ruby.

## Key Design Decisions

1. **Reflection, not compile-time deps**: All Ruby PSI access uses `Class.forName()` + `.invoke()` wrapped in `runCatching`. Fails gracefully to null/empty when the Ruby plugin is absent.

2. **Lexical-scope-aware FQN resolution**: `resolveByFQNRelative()` walks the referrer's enclosing namespaces innermost→outermost before falling back to bare name. Fixes the common case of `class Child < Parent` inside a module, where the Ruby plugin returns the unqualified "Parent" but the true FQN is `Module::Parent`.

3. **Multi-strategy fallback chains**: Every operation has 2-3 fallback strategies. Stub indexes (fast, conditional) → PSI tree traversal (broad, always works) → text-scan regex (last resort, works without any index). This ensures tools work even when indexes are incomplete.

4. **Mixin kind distinction**: The type hierarchy distinguishes CLASS from MODULE, and the super-methods handler adds a `via` field to distinguish inheritance from mixin inclusion. This matters for Ruby tooling since `super` dispatch semantics differ by kind.

5. **Gradual null-safety**: When the Ruby plugin is unavailable, every handler returns null or empty gracefully — the MCP server continues to function for other languages.

## Test Coverage

| Layer | Count | What |
|-------|-------|------|
| Unit tests | ~12 files, 60+ tests | Handler metadata, mock-based gating, FQN reconstruction, symbol regex, MRO order, null contracts |
| Platform tests | 6 files | Real `.rb` fixture tests: call hierarchy (simple, deep, scope, edges), type hierarchy, find-super-methods |
| Fixture `.rb` files | 40+ files | Cover: instance/class methods, predicate/bang names, mixin overrides, deep chains, namespaced classes, recursive calls, empty files |

## Files Changed

- `src/main/kotlin/.../handlers/LanguageHandlerRegistry.kt` — +1 line
- `src/main/kotlin/.../util/PluginDetectors.kt` — +2 lines
- `src/main/kotlin/.../handlers/ruby/` — 11 new files (~2,500 lines)
- `src/test/kotlin/.../handlers/ruby/` — 12 new files (~1,500 lines)
- `ruby/agent_tests/` — 40+ fixture `.rb` files + test instruction docs
- `ruby/research/` — 2 research docs (type hierarchy, PSI reference)
- `build.gradle.kts`, `AGENTS.md`, `build-and-install.sh` — supporting changes
