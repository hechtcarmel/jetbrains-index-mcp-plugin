package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.navigation

import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ParamNames
import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ToolNames
import com.github.hechtcarmel.jetbrainsindexmcpplugin.handlers.LanguageHandlerRegistry
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.AbstractMcpTool
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.models.MethodInfo
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.models.SuperMethodInfo
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.models.SuperMethodsResult
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.schema.SchemaBuilder
import com.intellij.openapi.project.Project
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject

/**
 * Tool for finding super methods across multiple languages.
 *
 * Supports: Java, Kotlin, Python, JavaScript, TypeScript, PHP, Rust, Scala
 *
 * Delegates to language-specific handlers via [LanguageHandlerRegistry].
 */
class FindSuperMethodsTool : AbstractMcpTool() {

    override val name = ToolNames.FIND_SUPER_METHODS
    override val retryable = true


    override val description = """
        Find parent methods that a method overrides or implements. Use to navigate up the inheritance chain—from implementation to interface, or from override to original declaration.

        Languages: Java, Kotlin, Python, JavaScript, TypeScript, PHP, Scala.

        NOT supported for Rust: Rust uses trait implementations rather than classical inheritance, so there are no "super methods" in the traditional sense. Use ide_find_definition or ide_type_hierarchy instead.

        Returns: full hierarchy chain from immediate parent (depth=1) to root, with file locations (line/column) and containing class info.

        Target (mutually exclusive):
        - target: nested selector containing exactly one of symbolId, position {file, line, column}, or qualifiedName + language
        - top-level symbolId: opaque handle returned by a previous semantic call
        - top-level file + line + column: position-based lookup (position can be anywhere within the method body)
        - top-level language + symbol: fully qualified symbol reference (supported languages: ${supportedSymbolReferenceLanguagesDescription()})

        Example: {"file": "src/UserServiceImpl.java", "line": 25, "column": 10}
        Example: {"target": {"symbolId": "<opaque-id>"}}
        Example: {"language": "Java", "symbol": "com.example.UserServiceImpl#getUser(String)"}
        Example: {"language": "TypeScript", "symbol": "src/service#UserService.getUser"}
        Example: {"language": "PHP", "symbol": "\\App\\Service\\UserService::find()"}
        """.trimIndent()

    override val inputSchema: ToolSchema = SchemaBuilder.tool()
        .projectPath()
        .target()
        .symbolId()
        .file(required = false, description = "Project-relative file path, or a dependency/library absolute path or jar:// URL previously returned by the plugin. Required for position-based lookup.")
        .lineAndColumn(required = false)
        .languageAndSymbol(required = false)
        .build()

    override suspend fun doExecute(project: Project, arguments: JsonObject): CallToolResult {
        requireSmartMode(project)

        return suspendingReadAction {
            val element = resolveElementFromArguments(
                project,
                arguments,
                allowLibraryFilesForPosition = true,
                allowSymbolId = true
            ).getOrElse {
                return@suspendingReadAction createErrorResult(it.message ?: ErrorMessages.COULD_NOT_RESOLVE_SYMBOL)
            }

            // Find appropriate handler for this element's language
            val handler = LanguageHandlerRegistry.getSuperMethodsHandler(element)
            if (handler == null) {
                return@suspendingReadAction createErrorResult(
                    "No super methods handler available for language: ${element.language.id}. " +
                    "Supported languages: ${LanguageHandlerRegistry.getSupportedLanguagesForSuperMethods()}"
                )
            }

            val superMethodsData = handler.findSuperMethods(element, project)
            if (superMethodsData == null) {
                val isSymbolMode = optionalStringArg(arguments, ParamNames.LANGUAGE) != null
                return@suspendingReadAction createErrorResult(
                    if (isSymbolMode) "No method found for the specified symbol. Ensure the symbol refers to a method declaration."
                    else "No method found at position. Ensure the position is within a method declaration or body."
                )
            }

            val methodTarget = superMethodsData.method.pointerTarget ?: element
            val requestedId = optionalStringArg(arguments, ParamNames.SYMBOL_ID)?.takeIf {
                element === methodTarget
            }
            // Handlers may lift a parameter or local variable to its enclosing method. A read
            // must issue a different method handle instead of changing the input handle's target.
            createJsonResult(SuperMethodsResult(
                method = MethodInfo(
                    name = superMethodsData.method.name,
                    signature = superMethodsData.method.signature,
                    containingClass = superMethodsData.method.containingClass,
                    file = superMethodsData.method.file,
                    line = superMethodsData.method.line,
                    column = superMethodsData.method.column,
                    language = superMethodsData.method.language,
                    symbolId = bindExactSymbolId(
                        project,
                        methodTarget,
                        requestedId
                    )
                ),
                hierarchy = superMethodsData.hierarchy.map { superMethod ->
                    SuperMethodInfo(
                        name = superMethod.name,
                        signature = superMethod.signature,
                        containingClass = superMethod.containingClass,
                        containingClassKind = superMethod.containingClassKind,
                        file = superMethod.file,
                        line = superMethod.line,
                        column = superMethod.column,
                        isInterface = superMethod.isInterface,
                        depth = superMethod.depth,
                        language = superMethod.language,
                        symbolId = superMethod.pointerTarget?.let { bindExactSymbolId(project, it) }
                    )
                },
                totalCount = superMethodsData.hierarchy.size
            ))
        }
    }
}
