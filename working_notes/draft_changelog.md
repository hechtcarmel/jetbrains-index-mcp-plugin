### Added
- **Ruby language support** — six new navigation tools for Ruby code using the JetBrains Ruby plugin's PSI layer via reflection (no compile-time dependency). Tools are available when the Ruby plugin is installed and enabled:
  - **`ide_type_hierarchy`** — class hierarchy with supertypes, subtypes, and transitive mixin resolution via `RubyInheritanceIndex`, `RubyClassModuleNameIndex`, and `RubyInheritanceResolutionIndex`. Includes a fix for FQN resolution that correctly uses `RubyClassModuleNameIndex` as the primary strategy instead of `RubyInheritanceIndex` (which maps superclass-short-name to subclass, not FQN to element).
  - **`ide_call_hierarchy`** — caller and callee chains for Ruby methods.
  - **`ide_find_super_methods`** — override chain traversal for Ruby methods, supporting `super` calls and mixed-in overrides.
  - **`ide_file_structure`** — Ruby file structure with classes, modules, methods, constants, and their nesting.
  - **`ide_find_symbol`** — symbol lookup by name for Ruby classes, modules, and methods using `RubyClassModuleNameIndex` and `RubyGotoClassContributor`.
  - **`ide_find_references`** / **`ide_find_definition`** — Ruby symbol reference resolution and definition lookup.

### Changed
- **Ruby handler error handling** — added `reflectOrElse` and `reflectOrElseTrace` helper methods to `BaseRubyHandler` for consistent reflection error handling across all Ruby handlers. The helpers use three-tier logging: `NoSuchMethodException`/`ClassNotFoundException` at DEBUG, unexpected exceptions at WARN with stack trace, and all exceptions at TRACE for multi-strategy fallback chains. Remaining `catch (Exception)` blocks in all five Ruby handler files now log failures instead of swallowing them silently.
