# Ruby handler unit-test fixes — plan

**Scope**: `src/test/kotlin/.../handlers/ruby/*UnitTest.kt` plus two surgical
source hooks to make pure logic testable. Goal: eliminate the coverage
illusion, remove brittle/tautological tests, fix the misnamed platform test,
and close the completeness gaps identified in the critique.

## Guiding constraints
- Touch as little production code as possible. Only two source files get a
  small, testability-motivated refactor (extract already-existing pure logic
  into `internal` companion helpers). No behavior change.
- Real regressions must be catchable: tests call the actual handler code, not
  local re-implementations.
- Respect the project test split: logic that genuinely needs Ruby PSI stays in
  `*PlatformTest.kt` (those already exist and cover it).

## Source changes (minimal, no behavior change)

### 1. `BaseRubyHandler.kt`
- Add a `companion object` with:
  ```kotlin
  internal fun extractModuleNamesFromText(sourceText: String, callName: String): List<String>
  ```
  containing the exact regex currently inlined in
  `getModuleFQNsViaPsiTextWalk` (`\b$callName\s+([A-Z][A-Za-z_:]*)\b`), returning
  raw group-1 matches in source order.
- `getModuleFQNsViaPsiTextWalk` iterates `extractModuleNamesFromText(...)`
  instead of building the regex inline. Dedup/index-resolution/cap unchanged.

### 2. `RubyStructureHandler.kt`
- Companion gains two `internal` pure helpers:
  - `deriveMethodSignatureFromText(text): String?` — the full signature logic
    including the **no-parens fallback** branch (`() ` for paren-less defs).
  - `deriveSelfModifier(text): List<String>` — the `def self.` detection.
- `buildMethodSignature` / `getRubyMethodModifiers` delegate to them.

## Test changes

### 3. Rename misnamed platform test (classification bug)
`RubyTypeHierarchyHandlerUnitTest.kt` extends `BasePlatformTestCase` → it is a
platform test but the `*UnitTest*` gradle filter selects it and it hangs
headless.
- `git mv` → `RubyBaseHandlerPlatformTest.kt`; rename class to
  `RubyBaseHandlerPlatformTest`. Content (real-PSI `BaseRubyHandler` method
  coverage + type-hierarchy integration) is kept — it is the strongest suite.

### 4. `RubyModuleFqnRegexUnitTest.kt` — kill coverage illusion
- Replace the local `extractModuleNames` copy with a delegate to
  `BaseRubyHandler.extractModuleNamesFromText(...).toSet()`. All ~30 boundary /
  false-positive cases are retained; they now exercise the real regex.

### 5. `RubyStructureHandlerUnitTest.kt` — kill illusion + fix wrong assertions
- Call `RubyStructureHandler.deriveMethodSignatureFromText` /
  `deriveSelfModifier` instead of local copies.
- **Correct the fallback assertions**: predicate (`def admin?`), bang
  (`def save!`), and paren-less (`def compute`) now assert `"()"` (real handler
  output via the fallback branch); one-liner `def method_one; end` stays `null`.
- `reconstructFqn` tested through a tiny `BaseRubyHandler` probe subclass
  calling the real protected method (no PSI needed).
- Add missing metadata + registry coverage: `languageId`, `isAvailable` w/o
  plugin, `canHandle` (false w/o plugin, rejects non-Ruby, accepts Ruby),
  registry wiring via `getSupportedLanguagesForStructure()`.

### 6. `RubyCallHierarchyHandlerUnitTest.kt` — de-brittle
- Remove: `testHandlerIsNotStub` (tautological), the private-method/field
  reflection tests (`testGetCallHierarchyDirectionCallers`,
  `testGetMethodKeyFormat...`, `testMaxStackDepthLimit`), and the stdlib-copy
  tests (`testVisitedSet*`, `testMethodKey*`).
- Keep behavioral tests (metadata, `isAvailable`, `canHandle` false w/o plugin,
  `getCallHierarchy` null paths, registry wiring).
- Add parity tests present in the SuperMethods suite: `canHandle` rejects
  non-Ruby / accepts Ruby element.
- Real `getMethodKey`/visited/cap behavior stays in
  `RubyCallHierarchyHandlerPlatformTest.kt`.

### 7. `RubyFindSuperMethodsHandlerUnitTest.kt` — de-brittle
- Remove stdlib-copy tests (`testVisitedSet*`, `testVisitedClassesSet*`,
  `testMaxSuperMethodsLimit`, `testMethodKeyFormat*`, predicate/bang key tests),
  the field-reflection `testMaxHierarchyDepthLimit`, and tautological
  `testHandlerIsNotStub`.
- Keep behavioral metadata / `canHandle` / registry / null-path tests.

### 8. `RubySymbolReferenceHandlerUnitTest.kt` — document over-match
- Add an explicit test noting the pattern permissively accepts a lowercase
  leading namespace segment (`my_gem::MyClass`) — a known over-match, since Ruby
  constants must be uppercase-initial.

## Verification
- `./gradlew test --tests "*UnitTest*"` runs only pure unit tests locally; the
  renamed platform file is no longer selected.
- Platform suites (`*PlatformTest`, incl. the renamed one) run on CI with the
  Ruby plugin.
