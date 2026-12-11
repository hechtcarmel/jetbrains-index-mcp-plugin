# PR Proposal — Ruby type-hierarchy (focus: files under ruby/)

## Title

Implement Ruby type-hierarchy handling: classes, modules, and mixins

## Summary

This PR (as reflected in the ruby/ tree) documents and tests the approach used to model Ruby's type system for the IDE/MCP: treating RClass and RModule as hierarchy roots, resolving superclasses and module mixins as supertypes, discovering subtypes via multiple indexed strategies and reverse lookups, and providing defensive fallbacks when plugin APIs are absent or incomplete.

## Files read (ruby/)

- ruby/research/RubyTypeHierarchyHandler.md
- ruby/agent_tests/type_hierarchy/* (fixtures, plans, results, test_instructions.md)
- ruby/agent_tests/call_hierarchy/* (fixtures and reports used as additional behavioral examples)
- ruby/research/* (related research notes referenced by the handler design)

Paths referenced above are relative to the repository root.

## How the Ruby type system is handled (concise, technical)

- Types recognized
  - Both RClass and RModule are treated as type "containers" (hierarchy roots).
  - Kind is recorded as either "CLASS" or "MODULE" on type nodes.

- Qualified names (FQN) strategy
  - Multi-step FQN extraction:
    1. Try `getFQN()` → `getFullPath()` (FQN object path)
    2. Try `getQualifiedName()` / `getFullyQualifiedName()` (string APIs)
    3. Reconstruct from containing modules via a PSI parent-walk (reconstructFqn)
    4. Fallback to `getName()` when nothing else yields a namespaced result
  - This layered approach handles the Ruby plugin's mixed FQN APIs and nested namespacing edge cases.

- Supertypes (what a type has as parents)
  - Class inheritance: read `RClass.getSuperClassFQN()` (checked for invalid sentinel via `FQN.same`) and resolve the referenced FQN via index/API lookups.
  - Module mixins: `include`, `extend`, and `prepend` are treated as module supertypes for both classes and modules.
  - Extraction of include/extend/prepend targets uses a prioritized approach:
    - Preferred: `RubyIncludeExtendCallTypes` (INCLUDE/EXTEND/PREPEND_CALL) + `getCallData()` reflection to obtain FQN objects.
    - Secondary: collect RCall PSI descendants and extract call data via reflected call-type helpers.
    - Tertiary: a robust text/regex PSI scan resolving short names through `RubyClassModuleNameIndex` when reflective helpers are unavailable.

- Subtypes (what inherits/includes a given type)
  - Class-subtype discovery strategies (in order):
    1. `RubyInheritanceResolutionIndex.ForSuperClasses` — direct stub-index mapping from superclass-FQN to subclass elements (fast path).
    2. `RubyInheritanceIndex` with post-filtering by `getSuperClassFQN()`.
    3. Enumerate `RubyClassModuleNameIndex` keys and filter candidates by `getSuperClassFQN()` as a fallback.
  - Mixin-subtypes: use `RubyIncludedExtendedFQNIndex.getOnIncludedElements()` and `RubyOverrideImplementUtil.getOverridingElements()` (symbol-tree reverse lookup) to find classes/modules that include/extend/prepend a module.
  - Results are de-duplicated and capped (MAX_SUBTYPES = 100).

- Traversal & safety
  - Recursive supertype traversal uses a `visited` set to prevent cycles and a hard depth cap (MAX_HIERARCHY_DEPTH = 50).
  - Scope/resolution respects the requested navigation scope (project files vs libraries) using the same visibility filtering used across handlers (`shouldIncludeNavigationElement`).

- Representation
  - Type nodes include: name, qualifiedName (when resolvable), file (relative path), line number, kind (CLASS/MODULE), language = "Ruby", and nested `supertypes` for recursive representation.

## Index / PSI fallbacks and resilience

- The design prefers plugin-provided indexes and symbol-tree helpers for performance and correctness, but explicitly falls back to PSI collection and, if necessary, text-scans to extract module names when the plugin's reflective API surface differs between RClass and RModule or is otherwise unavailable.
- `resolveByFQN()` itself uses multiple lookups: `RubyClassModuleNameIndex.find(shortName)` filtered by full FQN, then `RubyInheritanceResolutionIndex` when present.
- These fallbacks are documented in `ruby/research/RubyTypeHierarchyHandler.md` and exercised by the agent tests.

## Tests (ruby/agent_tests/type_hierarchy)

I read the ruby agent-tests and the test instructions; they validate the handler for these scenarios (representative list):

- Simple inheritance (class A; class B < A)
- Included modules show up as supertypes (include)
- Module-only files (module Auditable) return MODULE kind
- Namespaced classes (module Admin; class User) produce Admin::User qualified names
- Deep inheritance chains (grandparent → parent → child) with recursive supertypes
- Subtype discovery (multiple siblings inheriting the same parent)
- Non-class position resolves to containing class (method inside class)
- extend / prepend semantics (extend as module-level supertype, prepend shows as module supertype)
- Combination of superclass + includes + extends (class with both class and module supertypes)
- Module including another module (module composition)
- Nested modules (A::B)
- Class with no explicit superclass (root/leaf behavior)
- Files with multiple classes — handler resolves to first top-level class/module
- Empty class bodies and syntax error resilience (handler must not crash)
- Standard-library inheritance with project_and_libraries scope (e.g., < String)
- Multiple included modules in one class
- Self-reference / cyclic includes — visited set prevents infinite recursion
- Subtype limit enforcement (100 subtypes)
- Multi-level transitive mixins (mixins appearing transitively through the superclass chain)
- Invalid-position (file with no class/module) → handler returns null

These tests (fixtures + plans + results) live under: `ruby/agent_tests/type_hierarchy/` (fixtures, test_instructions.md, plans, results) and are intended to be 1:1 with platform tests.

## Docs & rationale (files read)

- `ruby/research/RubyTypeHierarchyHandler.md` contains the API research and justification for each chosen lookup/fallback strategy (indexes vs PSI vs text).  It documents PSI types (RClass, RModule, RContainer, FQN) and the indexes used (`RubyInheritanceIndex`, `RubyClassModuleNameIndex`, `RubyIncludedExtendedFQNIndex`), and explains why we need multi-strategy resolution for Ruby's dynamic/mixin-heavy model.

## Why this approach

- Ruby has a hybrid type model: single inheritance (class < superclass) plus mixins (include/extend/prepend) that affect lookup and override semantics. Reliable, performant type-hierarchy queries therefore require:
  - Using the plugin's FQN-aware indexes and symbol-tree helpers when available, and
  - Defensive PSI/text fallbacks for cases where reflective helpers are absent or return short names.
- The handler mirrors the guardrails used by other language handlers (depth limit, visited set, subtype cap, scope filtering) so behavior is predictable and safe in large or malformed codebases.

---

Files to review (ruby/):

- ruby/research/RubyTypeHierarchyHandler.md
- ruby/agent_tests/type_hierarchy/*
- ruby/agent_tests/call_hierarchy/*
- ruby/research/*

(Added note: platform/unit tests under `src/test/kotlin/.../handlers/ruby` were also inspected to confirm the expected behaviors exercised by the agent tests; the agent-test matrix under `ruby/agent_tests` is the canonical source for MCP integration validation.)
