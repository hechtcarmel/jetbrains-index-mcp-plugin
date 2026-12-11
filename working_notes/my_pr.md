# PR: Add Ruby language handlers with Ruby-aware call/type/super hierarchy semantics

## Summary

This PR adds first-class Ruby handler support (registered via
`RubyHandlers`/`LanguageHandlerRegistry`) for:

- `ide_call_hierarchy` (`RubyCallHierarchyHandler`)
- `ide_type_hierarchy` (`RubyTypeHierarchyHandler`)
- `ide_find_super_methods` (`RubySuperMethodsHandler`)
- `ide_file_structure` (`RubyStructureHandler`)
- `ide_resolve_symbol` (`RubySymbolReferenceHandler`)

It also extends hierarchy data with a `via` provenance field so
super-method edges can distinguish `superclass` vs Ruby mixin origins
(`include`, `prepend`, `extend`).

## AI Disclaimer

I was able to bring some knowledge of Ruby, the class/module hierarchy, and
how symbols are resolved. I brought almost no knowlege of kotlin or the
Intellij SDK and thus leaned on a variety of LLMs to do most of the real
work.

## Changes to existing code: `LanguageHandler.kt`

In addition to adding files in `kotlin/com/github/hechtcarmel/jetbrainsindexmcpplugin/handlers/ruby`,
there is a small change adding a `via` attribute to `LanguageHandler.kt` to 
accomodate ruby's messy hierarchies, noting whether a path is derived via
superclass, module inclusion, module extension, or module prepending.

Its default value of `superclass`
should allow existing language handlers to remain unchanged. 

## Special handling for Ruby hierarchies

Ruby differs from other supported languages in that the call/superclass
hierarchy is a mess

1. **No single-inheritance tree.** Ruby's method lookup is an MRO (method
   resolution order) built from `include` / `prepend` / `extend` mixins
   layered around the classic superclass chain. A "parent" in a hierarchy
   is not necessarily a superclass — it can be a module mixed in three
   different ways, each of which lands in a *different position* in the
   lookup order.

2. **FQN resolution is ambiguous.** Open classes, re-opened namespaces, and
   dynamic definitions mean no single API reliably returns a
   fully-qualified name. Resolution requires a layered strategy with
   fallbacks of decreasing fidelity.

3. **How the hierarchy is constructed is important.** The order in which
   mixins are included, prepended, or extended affects method resolution
   and must be accurately represented in the hierarchy. To accomodate this,
   I added a a new `via` attribute to `LanguageHandler.kt`. It defaults to
   `superclass` so no existing code has to change.

## Ruby plugin closed-source and not always available

The Ruby plugin is not bundled and not open. It ships only in RubyMine /
IntelliJ Ultimate. We cannot link against its PSI (`RClass`, `RModule`,
`RMethod`, `RCallExpression`) at compile time, and it may be entirely
absent at runtime. **All Ruby PSI access is therefore via reflection.**

## Unit and CI Testing

- There are a handful of unit tests that run in any environment. They're
  not...worthless, but they're unable to tell much of a story given that
  everything is closed.
- The platforms tests will be skipped when run in the absense of the ruby
  plugin.

## Running the platform tests

To acutally run the platform tests, you need an installed RubyMine or
Intellij Ultimate with the ruby plugin installed. There also has to be a
match in which version of kotlin was used to build each, but I don't
understand all the ins-and-outs of that.

Modify `scripts/ruby-plugin-tests` to point at the location of the ruby
plugin and the correct version numbering and run `ruby-plugin-tests enable`
to modify `build.gradle.kts` so the platform tests can be run.
`ruby-plugin-tests disable` backs out those changes.

