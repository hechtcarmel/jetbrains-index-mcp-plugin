package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.refactoring

import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ToolNames
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.models.RefactoringResult
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.schema.SchemaBuilder
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import com.github.hechtcarmel.jetbrainsindexmcpplugin.util.ConflictMessages
import com.github.hechtcarmel.jetbrainsindexmcpplugin.util.PluginDetectors
import com.github.hechtcarmel.jetbrainsindexmcpplugin.util.ProjectUtils
import com.intellij.codeInsight.actions.OptimizeImportsProcessor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDirectory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.refactoring.move.moveFilesOrDirectories.MoveFilesOrDirectoriesProcessor
import com.intellij.util.containers.MultiMap
import com.intellij.usageView.UsageInfo
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Move file tool that uses the IDE's Move refactoring to relocate files
 * while delegating semantic updates to the IDE language plugin when supported.
 *
 * Most languages use [MoveFilesOrDirectoriesProcessor], which delegates file-move
 * semantics to language-specific [com.intellij.refactoring.move.moveFilesOrDirectories.MoveFileHandler]s.
 * PHP class files are special: PhpStorm exposes a dedicated class-move refactoring
 * processor. We route those files through that processor instead of the generic
 * file-move backend.
 *
 * Three-phase approach:
 * 1. **Read Action**: Validate source file exists
 * 2. **EDT Write Action**: Ensure destination directory exists (create if needed)
 * 3. **EDT**: Execute the appropriate move backend
 */
open class MoveFileTool : AbstractRefactoringTool() {

    override val name = "ide_move_file"

    override val description = """
        Move a file to a new directory using the IDE's refactoring engine. Applies language-aware reference and namespace/package updates when the IDE provides a semantic move backend for that file type. Works across module boundaries in workspaces — use it for cross-module refactoring (e.g. moving a class from module-a to module-b with full import and reference updates).

        Use when relocating files to maintain correct imports and references.

        Parameters:
        - file (REQUIRED): Source file path relative to project root
        - destination (REQUIRED): Target directory path relative to project root. Created automatically if it doesn't exist.

        Returns: success status, list of affected files, and result message.

        Examples:
        - Move file: {"file": "src/main/java/com/old/MyClass.java", "destination": "src/main/java/com/new"}
        - Cross-module move: {"file": "module-a/src/main/java/com/example/Foo.java", "destination": "module-b/src/main/java/com/example"}
        - Move config file: {"file": "config/old.yml", "destination": "config/archive"}
    """.trimIndent()

    override val inputSchema: ToolSchema = SchemaBuilder.tool()
        .projectPath()
        .file(description = "Path to the source file to move, relative to project root. REQUIRED.")
        .stringProperty("destination", "Target directory path relative to project root. The file will be moved into this directory. Created automatically if it doesn't exist. REQUIRED.", required = true)
        .build()

    internal enum class MoveBackend {
        GENERIC_FILE_MOVE,
        PHP_SEMANTIC_MOVE
    }

    internal sealed class MoveBackendSelection {
        object GenericFileMove : MoveBackendSelection()
        data class PhpSemanticMove(
            val declarationPointer: SmartPsiElementPointer<PsiElement>,
            val declarationName: String
        ) : MoveBackendSelection()
        data class Unsupported(val message: String) : MoveBackendSelection()
    }

    internal data class MovePreparation(
        val psiFile: PsiFile,
        val targetDirectory: PsiDirectory,
        val sourceRelativePath: String,
        val destinationRelativePath: String,
        val backend: MoveBackend,
        val phpDeclarationPointer: SmartPsiElementPointer<PsiElement>? = null,
        val phpDeclarationName: String? = null,
        /** Repairs usage files the generic move damages; null when no language guard applies. */
        val usageGuard: MoveUsageGuard? = null,
        /** True when the file leaves a source root for a directory no module compiles. */
        val leavesSourceRoots: Boolean = false
    )

    override suspend fun doExecute(project: Project, arguments: JsonObject): CallToolResult {
        val file = requiredStringArg(arguments, "file").getOrElse {
            return createErrorResult(it.message ?: "Missing required parameter: file")
        }
        val destination = requiredStringArg(arguments, "destination").getOrElse {
            return createErrorResult(it.message ?: "Missing required parameter: destination")
        }

        requireSmartMode(project)
        syncProjectForRefactoring(project)

        // ═══════════════════════════════════════════════════════════════════════
        // PHASE 1: VFS + READ ACTION - Validate source file
        // ═══════════════════════════════════════════════════════════════════════
        val sourceVirtualFile = resolveFile(project, file)
            ?: return createErrorResult("Source file not found: $file")
        ensureWritable(sourceVirtualFile)?.let { return it }
        val sourceInfo = suspendingReadAction {
            val psiFile = PsiManager.getInstance(project).findFile(sourceVirtualFile)
            if (psiFile == null || !psiFile.isPhysical) {
                return@suspendingReadAction null
            }
            val relativePath = psiFile.virtualFile?.let { getRelativePath(project, it) } ?: file
            Triple(psiFile, psiFile.name, relativePath)
        } ?: return createErrorResult("Source file not found: $file")

        val (_, fileName, sourceRelativePath) = sourceInfo

        // ═══════════════════════════════════════════════════════════════════════
        // PHASE 2: EDT WRITE ACTION - Ensure destination directory exists
        // ═══════════════════════════════════════════════════════════════════════
        val targetDir = ensureDestinationDirectory(project, destination)
            ?: return createErrorResult("Invalid destination '$destination': could not resolve or create directory")

        // ═══════════════════════════════════════════════════════════════════════
        // PHASE 3: READ ACTION - Validate move (same dir, name conflict, get PSI dir)
        // ═══════════════════════════════════════════════════════════════════════
        val preparation = suspendingReadAction {
            val psiFile = PsiManager.getInstance(project).findFile(sourceVirtualFile)
                ?: return@suspendingReadAction null to "Source file no longer valid"

            val targetPsiDir = PsiManager.getInstance(project).findDirectory(targetDir)
                ?: return@suspendingReadAction null to "Could not find PSI directory for destination"

            val currentDir = psiFile.containingDirectory
            if (currentDir != null && currentDir.virtualFile.path == targetDir.path) {
                return@suspendingReadAction null to "File '$file' is already in the destination directory"
            }

            if (targetPsiDir.findFile(fileName) != null) {
                return@suspendingReadAction null to "A file named '$fileName' already exists in '$destination'"
            }

            when (val backendSelection = selectMoveBackend(project, psiFile)) {
                is MoveBackendSelection.Unsupported -> null to backendSelection.message
                MoveBackendSelection.GenericFileMove -> {
                    val destinationRelativePath = getRelativePath(project, targetDir)
                    val fileIndex = ProjectRootManager.getInstance(project).fileIndex
                    MovePreparation(
                        psiFile = psiFile,
                        targetDirectory = targetPsiDir,
                        sourceRelativePath = sourceRelativePath,
                        destinationRelativePath = destinationRelativePath,
                        backend = MoveBackend.GENERIC_FILE_MOVE,
                        usageGuard = selectUsageGuard(psiFile, targetPsiDir),
                        leavesSourceRoots = fileIndex.isInSourceContent(sourceVirtualFile) &&
                            !fileIndex.isInSourceContent(targetDir)
                    ) to null
                }
                is MoveBackendSelection.PhpSemanticMove -> {
                    val destinationRelativePath = getRelativePath(project, targetDir)
                    MovePreparation(
                        psiFile = psiFile,
                        targetDirectory = targetPsiDir,
                        sourceRelativePath = sourceRelativePath,
                        destinationRelativePath = destinationRelativePath,
                        backend = MoveBackend.PHP_SEMANTIC_MOVE,
                        phpDeclarationPointer = backendSelection.declarationPointer,
                        phpDeclarationName = backendSelection.declarationName
                    ) to null
                }
            }
        }

        val (movePrep, error) = preparation
        if (movePrep == null) {
            return createErrorResult(error ?: "Unknown validation error")
        }

        // ═══════════════════════════════════════════════════════════════════════
        // PHASE 4: EDT - Execute move processor (manages its own write actions)
        // ═══════════════════════════════════════════════════════════════════════
        return executeMove(project, movePrep)
    }

    /**
     * Ensures the destination directory exists, creating it on EDT if needed.
     * Uses [VfsUtil.createDirectoryIfMissing] which is the standard IDE API for this.
     */
    private suspend fun ensureDestinationDirectory(project: Project, destination: String): VirtualFile? {
        // First try resolving without creating (fast path, no write action needed)
        val existing = resolveFile(project, destination)
        if (existing != null && existing.isDirectory) {
            return existing
        }

        // Create directory on EDT inside a write action
        val basePath = project.basePath ?: return null
        val baseDir = LocalFileSystem.getInstance().findFileByPath(basePath) ?: return null

        var created: VirtualFile? = null
        edtAction {
            WriteCommandAction.writeCommandAction(project)
                .withName("Create Directory: $destination")
                .withGroupId("MCP Refactoring")
                .run<Throwable> {
                    created = try {
                        VfsUtil.createDirectoryIfMissing(baseDir, destination)
                    } catch (_: Exception) {
                        null
                    }
                }
        }
        return created
    }

    /**
     * Executes the move refactoring on EDT using MoveFilesOrDirectoriesProcessor.
     *
     * The processor manages its own WriteCommandAction internally, so we do NOT
     * wrap it in another WriteCommandAction. We only ensure it runs on EDT.
     */
    private suspend fun executeMove(
        project: Project,
        preparation: MovePreparation
    ): CallToolResult {
        var success = false
        var errorMessage: String? = null
        var affectedFiles = linkedSetOf<String>()
        var backendWarnings: List<String> = emptyList()
        var notSaved: List<String> = emptyList()
        val fileName = preparation.psiFile.name

        edtAction {
            try {
                if (!preparation.psiFile.isValid || !preparation.targetDirectory.isValid) {
                    errorMessage = "Source file or target directory is no longer valid"
                    return@edtAction
                }

                val filePointer = SmartPointerManager.createPointer(preparation.psiFile)
                val modifiedFilesBeforeMove = collectUnsavedProjectFiles(project)
                val unsavedBefore = FileDocumentManager.getInstance().unsavedDocuments.toSet()

                when (preparation.backend) {
                    MoveBackend.GENERIC_FILE_MOVE -> backendWarnings = executeGenericFileMove(preparation)
                    MoveBackend.PHP_SEMANTIC_MOVE -> executePhpSemanticMove(project, preparation)
                }

                if (preparation.backend == MoveBackend.PHP_SEMANTIC_MOVE) {
                    cleanupMovedPhpFileImports(filePointer.element)
                }

                PsiDocumentManager.getInstance(project).commitAllDocuments()
                affectedFiles = collectAffectedFiles(project, preparation, filePointer, fileName, modifiedFilesBeforeMove)
                notSaved = saveChangedDocuments(project, unsavedBefore)

                success = true
            } catch (e: Exception) {
                errorMessage = e.message
            }
        }

        if (notSaved.isNotEmpty()) return createErrorResult(changesNotSavedMessage(notSaved))

        return if (success) {
            val newPath = if (preparation.destinationRelativePath.isBlank()) {
                fileName
            } else {
                "${preparation.destinationRelativePath}/$fileName"
            }
            val backendNote = when (preparation.backend) {
                MoveBackend.GENERIC_FILE_MOVE -> " using IDE file move semantics"
                MoveBackend.PHP_SEMANTIC_MOVE -> " using PhpStorm semantic PHP move"
            }
            val warnings = buildList {
                addAll(backendWarnings)
                if (preparation.leavesSourceRoots) {
                    add(
                        "Destination '${preparation.destinationRelativePath}' is outside every source root: " +
                            "'$fileName' is no longer part of any module's sources, so builds and code " +
                            "intelligence stop seeing it until that directory belongs to a module source root " +
                            "(reload the build system with ${ToolNames.RELOAD_PROJECT}, link it with " +
                            "${ToolNames.LINK_BUILD_SYSTEM}, or register it with ${ToolNames.CREATE_MODULE})."
                    )
                }
            }
            createJsonResult(
                RefactoringResult(
                    success = true,
                    affectedFiles = affectedFiles.toList(),
                    changesCount = affectedFiles.size,
                    message = "Successfully moved '${preparation.sourceRelativePath}' to '$newPath'$backendNote",
                    warnings = warnings.takeIf { it.isNotEmpty() }
                )
            )
        } else {
            createErrorResult("Move failed: ${errorMessage ?: "Unknown error"}", ToolNames.DIAGNOSTICS)
        }
    }

    internal open fun selectMoveBackend(
        project: Project,
        psiFile: PsiFile
    ): MoveBackendSelection {
        if (!PluginDetectors.php.isAvailable || !isPhpFile(psiFile)) {
            return MoveBackendSelection.GenericFileMove
        }

        val phpDeclarations = findNamedPhpDeclarations(psiFile)
        if (phpDeclarations.isEmpty()) {
            return MoveBackendSelection.GenericFileMove
        }
        if (phpDeclarations.size > 1) {
            return MoveBackendSelection.Unsupported(
                "PHP semantic move is ambiguous for '${psiFile.name}' because it contains multiple named PHP declarations. " +
                    "Use PhpStorm's interactive Move refactoring for this file."
            )
        }

        val declaration = phpDeclarations.single()
        val declarationName = (declaration as? PsiNamedElement)?.name ?: psiFile.name
        val pointer = SmartPointerManager.getInstance(project).createSmartPsiElementPointer(declaration)
        return MoveBackendSelection.PhpSemanticMove(pointer, declarationName)
    }

    /**
     * Picks the [MoveUsageGuard] for a generic move, or null when no language needs one.
     *
     * Only Java has a guard today ([JavaOnDemandImportGuard], issue #360). Its class is loaded
     * lazily on first use, so the plugin-availability check here is what keeps IDEs without the
     * Java plugin from ever resolving Java PSI types.
     */
    private fun selectUsageGuard(psiFile: PsiFile, targetDirectory: PsiDirectory): MoveUsageGuard? {
        if (!PluginDetectors.java.isAvailable) return null
        return JavaOnDemandImportGuard.forMove(psiFile, targetDirectory)
    }

    /**
     * Runs the generic file move and returns the plain-text warnings it produced: the
     * sanitized conflict messages the processor detected, followed by one line per usage file
     * whose imports the [MoveUsageGuard] had to restore. Empty when the move was clean.
     */
    internal open fun executeGenericFileMove(
        preparation: MovePreparation
    ): List<String> {
        val project = preparation.psiFile.project
        val processor = HeadlessMoveProcessor(
            project,
            arrayOf<PsiElement>(preparation.psiFile),
            preparation.targetDirectory,
            true,
            false, // searchInComments
            false, // searchInNonJavaFiles
            null,  // moveCallback
            null,  // prepareSuccessfulCallback
            preparation.usageGuard
        )

        processor.setPreviewUsages(false)
        // MoveFilesOrDirectoriesProcessor.performRefactoring reads the thread's progress
        // indicator without a null check, and headless write actions don't install one
        // (ApplicationImpl.runEdtProgressWriteAction only installs the indicator when the
        // UI is initialized), so install one for the duration of the move.
        ProgressManager.getInstance().runProcess(
            { processor.run() },
            EmptyProgressIndicator()
        )
        val restoredImportWarnings = processor.restoredImports.map { restored ->
            val imports = restored.imports.joinToString(", ") { "'$it'" }
            "Restored import $imports in '${getRelativePath(project, restored.file)}': the IDE move removed " +
                "it although '${preparation.psiFile.name}' stays in the same package, so the file would no " +
                "longer have compiled."
        }
        return processor.capturedConflicts + restoredImportWarnings
    }

    internal open fun executePhpSemanticMove(project: Project, preparation: MovePreparation) {
        val declaration = preparation.phpDeclarationPointer?.element
            ?: error("PHP declaration for semantic move is no longer valid")
        val phpClassClass = loadPhpClassClass()
        if (!phpClassClass.isInstance(declaration)) {
            error(
                "PhpStorm semantic move is unavailable for PHP declaration '${preparation.phpDeclarationName ?: preparation.psiFile.name}'. " +
                    "Only PHP class-like declarations are supported."
            )
        }

        val destinationNamespace = determinePhpDestinationNamespace(project, preparation)
            ?: error(
                "PhpStorm semantic move could not determine the destination namespace for '${preparation.destinationRelativePath}'. " +
                    "Use a PSR-mapped source directory or PhpStorm's interactive Move refactoring."
            )

        runPhpMoveClassProcessor(project, preparation, phpClassClass.cast(declaration), destinationNamespace)
    }

    private fun runPhpMoveClassProcessor(
        project: Project,
        preparation: MovePreparation,
        phpClass: PsiElement,
        destinationNamespace: String
    ) {
        try {
            val phpClassClass = loadPhpClassClass()
            val className = (phpClass as? PsiNamedElement)?.name
                ?: error("PHP declaration name is no longer available")

            val phpFileCreationInfoClass = Class.forName("com.jetbrains.php.refactoring.PhpFileCreationInfo")
            val moveClassSettingsClass = Class.forName("com.jetbrains.php.refactoring.move.clazz.PhpMoveClassSettings")
            val moveClassProcessorClass = Class.forName("com.jetbrains.php.refactoring.move.clazz.PhpMoveClassProcessor")
            val moveClassDialogClass = Class.forName("com.jetbrains.php.refactoring.move.clazz.PhpMoveClassDialog")

            val generateConfiguration = phpFileCreationInfoClass.getMethod(
                "generateConfiguration",
                Project::class.java,
                String::class.java,
                String::class.java
            )
            val fileCreationInfo = generateConfiguration.invoke(
                null,
                project,
                preparation.targetDirectory.virtualFile.path,
                "$className.php"
            )

            val scopeContainsMultipleClasses = moveClassDialogClass
                .getMethod("isScopeHolderContainsMultipleClasses", phpClassClass)
                .invoke(null, phpClass) as Boolean

            val settings = moveClassSettingsClass
                .getConstructor(
                    phpClassClass,
                    String::class.java,
                    phpFileCreationInfoClass,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                .newInstance(phpClass, destinationNamespace, fileCreationInfo, scopeContainsMultipleClasses, true)

            val processor = moveClassProcessorClass
                .getConstructor(
                    Project::class.java,
                    moveClassSettingsClass,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                .newInstance(project, settings, false, false)

            processor.javaClass.methods.firstOrNull { it.name == "setPreviewUsages" && it.parameterCount == 1 }
                ?.invoke(processor, false)
            processor.javaClass.getMethod("run").invoke(processor)
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException(
                "PhpStorm semantic move is unavailable in this IDE build: ${e.cause?.message ?: e.message}",
                e
            )
        }
    }

    private fun determinePhpDestinationNamespace(project: Project, preparation: MovePreparation): String? {
        val suggested = suggestPhpNamespaceFromProvider(preparation.targetDirectory)
        if (!suggested.isNullOrBlank()) {
            return normalizePhpNamespace(suggested)
        }

        val composerNamespace = determinePhpNamespaceFromComposer(project, preparation.targetDirectory)
        if (!composerNamespace.isNullOrBlank()) {
            return composerNamespace
        }

        return derivePhpNamespaceFromSourceRoot(project, preparation)
    }

    private fun suggestPhpNamespaceFromProvider(targetDirectory: PsiDirectory): String? {
        return try {
            val providerClass = Class.forName("com.jetbrains.php.roots.PhpNamespaceByPsrProvider")
            val suggestMethod = providerClass.getMethod("suggestNamespaceWithPsrRootsDetection", PsiDirectory::class.java)
            suggestMethod.invoke(null, targetDirectory) as? String
        } catch (_: ReflectiveOperationException) {
            null
        }
    }

    private fun determinePhpNamespaceFromComposer(project: Project, targetDirectory: PsiDirectory): String? {
        val projectBasePath = project.basePath?.let { Path.of(it).normalize() } ?: return null
        val targetPath = Path.of(targetDirectory.virtualFile.path).normalize()

        return findComposerFiles(projectBasePath, targetPath)
            .firstNotNullOfOrNull { composerFile ->
                determinePhpNamespaceFromComposerFile(composerFile, targetDirectory.virtualFile.path)
            }
    }

    private fun findComposerFiles(projectBasePath: Path, targetPath: Path): List<Path> {
        val composerFiles = linkedSetOf<Path>()

        if (targetPath.startsWith(projectBasePath)) {
            var current: Path? = targetPath
            while (current != null) {
                val composerFile = current.resolve("composer.json")
                if (Files.isRegularFile(composerFile)) {
                    composerFiles.add(composerFile)
                }
                if (current == projectBasePath) {
                    break
                }
                current = current.parent
            }
        }

        val projectComposer = projectBasePath.resolve("composer.json")
        if (Files.isRegularFile(projectComposer)) {
            composerFiles.add(projectComposer)
        }

        return composerFiles.toList()
    }

    private fun determinePhpNamespaceFromComposerFile(composerFile: Path, rawTargetPath: String): String? {
        val composerBasePath = composerFile.parent ?: return null

        return try {
            val root = Json.parseToJsonElement(Files.readString(composerFile)).jsonObject
            val mappings = buildList {
                addAll(extractComposerPsrMappings(root["autoload"] as? JsonObject, composerBasePath))
                addAll(extractComposerPsrMappings(root["autoload-dev"] as? JsonObject, composerBasePath))
            }
            val targetPath = normalizePath(rawTargetPath)
            val mapping = mappings
                .filter { (namespacePrefix, directoryPath) ->
                    targetPath == directoryPath || targetPath.startsWith("$directoryPath/")
                }
                .maxByOrNull { (_, directoryPath) -> directoryPath.length }
                ?: return null

            val relativePath = targetPath.removePrefix(mapping.second).trimStart('/')
            val suffix = relativePath
                .split('/')
                .filter { it.isNotBlank() }
                .joinToString("\\")

            normalizePhpNamespace(
                listOf(mapping.first, suffix)
                    .filter { it.isNotBlank() }
                    .joinToString("\\")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun extractComposerPsrMappings(section: JsonObject?, composerBasePath: Path): List<Pair<String, String>> {
        val psr4 = section?.get("psr-4") as? JsonObject ?: return emptyList()
        return buildList {
            for ((namespacePrefix, locationValue) in psr4) {
                val namespace = normalizePhpNamespace(namespacePrefix)
                when (locationValue) {
                    is JsonPrimitive -> {
                        add(namespace to resolveComposerPath(composerBasePath, locationValue.content))
                    }
                    is JsonArray -> {
                        locationValue.forEach { entry ->
                            val entryValue = entry as? JsonPrimitive ?: return@forEach
                            add(namespace to resolveComposerPath(composerBasePath, entryValue.content))
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun resolveComposerPath(composerBasePath: Path, rawPath: String): String {
        return normalizePath(composerBasePath.resolve(rawPath).normalize().toString())
    }

    private fun normalizePath(path: String): String {
        return path
            .replace('\\', '/')
            .removeSuffix("/")
    }

    private fun derivePhpNamespaceFromSourceRoot(project: Project, preparation: MovePreparation): String? {
        val currentDirectory = preparation.psiFile.containingDirectory ?: return null
        val currentNamespace = extractPhpNamespace(preparation.phpDeclarationPointer?.element ?: preparation.psiFile) ?: return null

        val fileIndex = ProjectRootManager.getInstance(project).fileIndex
        val currentSourceRoot = fileIndex.getSourceRootForFile(currentDirectory.virtualFile) ?: return null
        if (!VfsUtil.isAncestor(currentSourceRoot, preparation.targetDirectory.virtualFile, false)) {
            return null
        }

        val currentRelativeDir = VfsUtil.getRelativePath(currentDirectory.virtualFile, currentSourceRoot, '/')
            ?.takeIf { it.isNotEmpty() }
        val targetRelativeDir = VfsUtil.getRelativePath(preparation.targetDirectory.virtualFile, currentSourceRoot, '/')
            ?: return null

        val suffix = currentRelativeDir?.replace('/', '\\')
        val prefix = when {
            suffix.isNullOrEmpty() -> currentNamespace
            currentNamespace == suffix -> ""
            currentNamespace.endsWith("\\$suffix") -> currentNamespace.removeSuffix("\\$suffix")
            else -> return null
        }

        val targetSuffix = targetRelativeDir
            .takeIf { it.isNotEmpty() }
            ?.replace('/', '\\')
            .orEmpty()
        return normalizePhpNamespace(listOf(prefix, targetSuffix).filter { it.isNotBlank() }.joinToString("\\"))
    }

    private fun extractPhpNamespace(element: PsiElement): String? {
        return try {
            val method = element.javaClass.methods.firstOrNull {
                it.name == "getNamespaceName" && it.parameterCount == 0 && it.returnType == String::class.java
            } ?: return null
            method.invoke(element) as? String
        } catch (_: ReflectiveOperationException) {
            null
        }
    }

    private fun normalizePhpNamespace(namespace: String): String {
        return namespace.trim().removePrefix("\\").removeSuffix("\\")
    }

    private fun loadPhpClassClass(): Class<out PsiElement> {
        @Suppress("UNCHECKED_CAST")
        return Class.forName("com.jetbrains.php.lang.psi.elements.PhpClass") as Class<out PsiElement>
    }

    private fun collectAffectedFiles(
        project: Project,
        preparation: MovePreparation,
        movedFilePointer: SmartPsiElementPointer<PsiFile>,
        fileName: String,
        modifiedFilesBeforeMove: Set<String>
    ): LinkedHashSet<String> {
        val affectedFiles = linkedSetOf<String>()
        affectedFiles.add(preparation.sourceRelativePath)

        val modifiedFilesAfterMove = collectUnsavedProjectFiles(project)
        affectedFiles.addAll(modifiedFilesAfterMove - modifiedFilesBeforeMove)

        val movedFile = movedFilePointer.element?.virtualFile
            ?: LocalFileSystem.getInstance().findFileByPath("${preparation.targetDirectory.virtualFile.path}/$fileName")
        if (movedFile != null) {
            affectedFiles.add(getRelativePath(project, movedFile))
        }

        return affectedFiles
    }

    private fun collectUnsavedProjectFiles(project: Project): Set<String> {
        val fileDocumentManager = FileDocumentManager.getInstance()
        return fileDocumentManager.unsavedDocuments
            .mapNotNull(fileDocumentManager::getFile)
            .filter { ProjectUtils.isProjectFile(project, it) }
            .map { getRelativePath(project, it) }
            .toSet()
    }

    private fun isPhpFile(psiFile: PsiFile): Boolean {
        return psiFile.language.id == "PHP" || psiFile.viewProvider.languages.any { it.id == "PHP" }
    }

    private fun findNamedPhpDeclarations(psiFile: PsiFile): List<PsiElement> {
        val phpClassClass = try {
            loadPhpClassClass()
        } catch (_: ClassNotFoundException) {
            return emptyList()
        }

        return PsiTreeUtil.findChildrenOfType(psiFile, phpClassClass)
            .filter { it.containingFile == psiFile }
            .filter { (it as? PsiNamedElement)?.name != null }
            .sortedBy { it.textOffset }
    }

    private fun cleanupMovedPhpFileImports(movedFile: PsiFile?) {
        if (movedFile == null || !movedFile.isValid || !isPhpFile(movedFile)) {
            return
        }

        runCatching {
            OptimizeImportsProcessor(movedFile.project, movedFile).runWithoutProgress()
        }
    }
}

/**
 * Headless move processor that suppresses conflict dialogs for autonomous operation.
 *
 * Overrides [showConflicts] to always proceed (return true) instead of showing
 * a modal dialog that would block the MCP tool execution. The detected conflicts
 * are captured in [capturedConflicts] (sanitized to plain text) so the tool can
 * report them as warnings instead of silently claiming a conflict-free move.
 *
 * Wraps [performRefactoring] with the optional [usageGuard]: the guard sees which files the
 * processor is about to rewrite, then gets a chance, inside the same write action, to repair
 * what the rewrite broke. What it restored is exposed as [restoredImports].
 */
private class HeadlessMoveProcessor(
    project: Project,
    elements: Array<PsiElement>,
    newParent: PsiDirectory,
    searchForReferences: Boolean,
    searchInComments: Boolean,
    searchInNonJavaFiles: Boolean,
    moveCallback: com.intellij.refactoring.move.MoveCallback?,
    prepareSuccessfulCallback: Runnable?,
    private val usageGuard: MoveUsageGuard?
) : MoveFilesOrDirectoriesProcessor(
    project, elements, newParent, searchForReferences,
    searchInComments, searchInNonJavaFiles, moveCallback, prepareSuccessfulCallback
) {
    val capturedConflicts = mutableListOf<String>()
    var restoredImports: List<RestoredImports> = emptyList()
        private set

    override fun showConflicts(conflicts: MultiMap<PsiElement, String>, usages: Array<out UsageInfo>?): Boolean {
        capturedConflicts.addAll(ConflictMessages.sanitizeAll(conflicts.values()))
        return true
    }

    override fun performRefactoring(usages: Array<out UsageInfo>) {
        val guard = usageGuard
        if (guard == null) {
            super.performRefactoring(usages)
            return
        }
        guard.beforeRetarget(usages.mapNotNull { it.file }.distinct())
        super.performRefactoring(usages)
        restoredImports = guard.afterRetarget()
    }
}
