package com.github.hechtcarmel.jetbrainsindexmcpplugin.constants

fun String.toArgumentFailure(): Result<Nothing> = Result.failure(IllegalArgumentException(this))

object ErrorMessages {
    // EDT responsiveness
    const val EDT_UNRESPONSIVE_PREFIX = "IDE UI thread has been unresponsive for"

    // Parameter validation errors
    fun missingRequiredParam(param: String) = "Missing required parameter: $param"

    // File errors
    const val DOCUMENT_NOT_FOUND = "Could not get document for file"
    const val DEFINITION_FILE_NOT_FOUND = "Definition file not found"

    // Symbol/element errors
    fun noElementAtPosition(file: String, line: Int, column: Int) =
        "No element found at position $file:$line:$column"
    const val SYMBOL_NOT_RESOLVED = "Could not resolve symbol definition"
    const val NO_NAMED_ELEMENT = "No named element at position"
    const val COULD_NOT_RESOLVE_SYMBOL = "Could not resolve symbol"
    const val DEFINITION_DOCUMENT_NOT_FOUND = "Could not get document for definition"

    // Symbol resolution errors
    const val SYMBOL_AND_POSITION_EXCLUSIVE =
        "Cannot specify both language+symbol and file+line+column. Use one or the other."
    const val SYMBOL_ID_AND_OTHER_TARGET_EXCLUSIVE =
        "Cannot specify symbolId together with another target selector. Use symbolId by itself."
    const val LANGUAGE_SYMBOL_AND_OTHER_TARGET_EXCLUSIVE =
        "Cannot specify language+symbol together with another target selector. Use language+symbol by itself."
    const val SYMBOL_OR_POSITION_REQUIRED =
        "Must specify file+line+column or language+symbol to identify the target element."
    const val SYMBOL_ID_OR_SYMBOL_OR_POSITION_REQUIRED =
        "Must specify symbolId, file+line+column, or language+symbol to identify the target element."
    fun symbolIdExpired(symbolId: String) =
        "SYMBOL_ID_EXPIRED: symbolId '${symbolId.take(64)}' is unknown, expired, belongs to a different project instance, or its PSI element can no longer be restored. Discover the symbol again to obtain a new symbolId."
    fun missingParamForSymbol(param: String) =
        "Missing required parameter: $param (required when using symbol)"
    fun missingParamForPosition(param: String, others: String) =
        "Missing required parameter: $param (required when using $others)"
    fun noSymbolReferenceHandler(language: String, supported: List<String>): String {
        val supportedList = supported.distinct().sorted()
        return if (supportedList.isEmpty()) {
            "Unsupported language for symbol references: $language. No symbol reference handlers are available in this IDE session. Use file+line+column instead."
        } else {
            "Unsupported language for symbol references: $language. Use file+line+column instead. Currently supported languages: ${supportedList.joinToString(", ")}"
        }
    }
    fun invalidSymbolFormat(symbol: String, examples: List<String>) =
        "Symbol '$symbol' does not match expected format. Examples: ${examples.joinToString(", ")}"
    private const val JS_TS_ACCEPTED_FORMS =
        "modulePath#exportName, modulePath#default, modulePath#ClassName.memberName"
    fun jsTsUnsupportedGrammar(symbol: String) =
        "unsupported_grammar: Symbol '$symbol' does not match accepted JS/TS symbol forms. Accepted forms: $JS_TS_ACCEPTED_FORMS. Use file+line+column for local symbols, local import aliases, npm/package symbols, unresolved barrel/re-export chains, or any case where the export cannot be resolved from a module-qualified form."
    fun jsTsNotFound(symbol: String) =
        "not_found: No declaration found for symbol '$symbol'. If this is a local symbol, alias, npm/package symbol, or unresolved barrel/re-export case, use file+line+column instead."
    fun jsTsAmbiguousMatch(symbol: String, candidates: List<String>) =
        "ambiguous_match: Multiple declarations match symbol '$symbol'. Candidates: ${candidates.joinToString(", ")}. If you need an exact local target or the export graph is ambiguous, use file+line+column instead."
    fun jsTsUnsupportedLanguageCapability(reason: String? = null) =
        if (reason.isNullOrBlank()) {
            "unsupported_language_capability: JavaScript/TypeScript symbol resolution is not available in this IDE session. Use file+line+column instead."
        } else {
            "unsupported_language_capability: JavaScript/TypeScript symbol resolution is not available in this IDE session. Reason: $reason. Use file+line+column instead."
        }
    fun typeNotFound(typeFqn: String, projectName: String) =
        "Type '$typeFqn' not found in project '$projectName'"
    fun memberNotFoundInType(memberName: String, typeFqn: String) =
        "No member '$memberName' found in type '$typeFqn'"
    fun noMethodsMatch(memberPart: String, typeFqn: String, signatures: List<String>) =
        "No methods match $memberPart in type $typeFqn.\nAvailable overloads:\n${signatures.joinToString(";\n")}"
    fun multipleMethodsMatch(memberPart: String, typeFqn: String, signatures: List<String>) =
        "Multiple methods match $memberPart in type $typeFqn.\nAvailable overloads:\n${signatures.joinToString(";\n")}"

    // Project resolution errors (used as error codes in JSON)
    const val ERROR_NO_PROJECT_OPEN = "no_project_open"
    const val ERROR_PROJECT_NOT_FOUND = "project_not_found"
    const val ERROR_MULTIPLE_PROJECTS = "multiple_projects_open"

    // Project resolution messages
    const val MSG_NO_PROJECT_OPEN = "No project is currently open in the IDE."
    fun msgProjectNotFound(path: String) = "No open project matches the specified path: $path"
    const val MSG_MULTIPLE_PROJECTS = "Multiple projects are open. Please specify 'project_path' parameter with one of the available project paths. For workspace projects, use the sub-project path."

    // Tool/method errors
    fun toolNotFound(name: String) = "Tool not found: $name"
    fun methodNotFound(method: String) = "Method not found: $method"

    // JSON-RPC errors
    const val PARSE_ERROR = "Failed to parse JSON-RPC request"
    const val MISSING_PARAMS = "Missing params"
    const val MISSING_TOOL_NAME = "Missing tool name"
    const val MISSING_RESOURCE_URI = "Missing resource URI"
    const val UNKNOWN_ERROR = "Unknown error"
}
