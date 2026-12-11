# PR: Add Ruby language handlers with Ruby-aware call/type/super hierarchy semantics

## Summary
This PR adds first-class Ruby handler support (registered via `RubyHandlers`/`LanguageHandlerRegistry`) for:
- `ide_call_hierarchy` (`RubyCallHierarchyHandler`)
- `ide_type_hierarchy` (`RubyTypeHierarchyHandler`)
- `ide_find_super_methods` (`RubySuperMethodsHandler`)
- `ide_file_structure` (`RubyStructureHandler`)
- `ide_resolve_symbol` (`RubySymbolReferenceHandler`)

It also extends hierarchy data with a `via` provenance field so super-method edges can distinguish `superclass` vs Ruby mixin origins (`include`, `prepend`, `extend`).

## Why Ruby required different handling than Java/Python
Java and Python handlers can mostly model hierarchy as classical class inheritance; Ruby cannot.

Ruby method/type relationships are shaped by:
- single superclass **plus** mixins (`include`, `prepend`, `extend`),
- module-to-module composition,
- lexical constant resolution (`NS::Dog < Animal` often reports unqualified `Animal` in PSI),
- closed-source plugin APIs that are reflection-only in this repo (no compile-time Ruby PSI deps).

So the Ruby implementation has to combine index lookups, reflective PSI calls, and fallback resolution strategies where Java/Python can use cleaner direct APIs.

## Special processing added

### 1) Call hierarchy (`RubyCallHierarchyHandler`)
- **Callers**
  - Uses `ReferencesSearch` for direct callers.
  - Adds **override-chain callers** by also searching references to overridden parent methods via `RubyOverrideImplementUtil.getOverriddenMethods`.
- **Callees**
  - Ruby call sites are not reliably exposed as a simple `RCall` tree you can traverse like Java call expressions.
  - Implementation scans PSI descendants and reflectively invokes `getReference()` per node, then resolves targets.
- **Scope hygiene fix**
  - Filters out injected-Ruby references from non-Ruby files (e.g., markdown code fences) by file extension checks (`.rb`, `.rake`).

### 2) Type hierarchy (`RubyTypeHierarchyHandler`)
- **Supertypes** now include:
  - classical superclass chain (`getSuperClassFQN`), and
  - mixin parents from `include` / `extend` / `prepend`.
- **Subtypes** combine two Ruby-specific strategies:
  - inheritance-based subtype discovery via Ruby indexes,
  - reverse mixin relationships via `RubyOverrideImplementUtil.getOverridingElements`.
- **Namespaced superclass resolution**
  - Added relative-FQN resolution (`resolveByFQNRelative`) to correctly resolve unqualified superclass references inside namespace/module contexts.

### 3) Super methods (`RubySuperMethodsHandler`)
- Instead of returning the plugin’s flat overridden-method list, the handler now **walks Ruby MRO** and builds ordered hierarchy entries.
- Each returned parent method is tagged with `via`:
  - `include`
  - `prepend`
  - `extend` (for class/singleton methods)
  - `superclass`
- This exposes semantics that Java/Python handlers do not need to represent at this granularity.

## Base Ruby infrastructure (`BaseRubyHandler`)
Added shared reflection/index utilities to make Ruby hierarchy robust despite plugin/API variance:
- multi-strategy qualified-name extraction (`getRubyQualifiedName`),
- superclass FQN extraction (`rClassGetSuperClassFQN`),
- FQN resolution and relative namespace-aware resolution,
- include/extend/prepend extraction via:
  1) direct reflective API,
  2) PSI call collection,
  3) bounded text-scan fallback,
- subtype lookup via Ruby inheritance indexes with fallback paths.

## Model/contract updates
- `SuperMethodData` now includes `via` provenance (default `"superclass"`).
- Java handler populates `via = "interface"` for interface edges, preserving compatibility while enabling richer Ruby semantics.

## Tests
Ruby-focused unit/platform tests were added/expanded for:
- call hierarchy,
- type hierarchy,
- super methods,
- file structure,
- base Ruby FQN/mixin extraction helpers.

This includes regression coverage for:
- namespaced superclass resolution,
- mixin ancestry/subtype behavior,
- caller/callee recursion and scoping,
- provenance tagging (`via`) in super-method chains.