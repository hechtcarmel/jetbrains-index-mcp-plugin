import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask

plugins {
    id("java") // Java support
    alias(libs.plugins.kotlin) // Kotlin support
    alias(libs.plugins.kotlinSerialization) // Kotlin Serialization Plugin
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform Gradle Plugin
    alias(libs.plugins.changelog) // Gradle Changelog Plugin
    alias(libs.plugins.qodana) // Gradle Qodana Plugin
    alias(libs.plugins.kover) // Gradle Kover Plugin
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

val mavenPluginTests = providers.gradleProperty("mavenPluginTests").map(String::toBoolean).orElse(false)
val kotlinPluginTests = providers.gradleProperty("kotlinPluginTests").map(String::toBoolean).orElse(false)

// Set the JVM language level used to build the project.
kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral()

    // IntelliJ Platform Gradle Plugin Repositories Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-repositories-extension.html
    intellijPlatform {
        defaultRepositories()
    }
}

// Dependencies are managed with Gradle version catalog - read more: https://docs.gradle.org/current/userguide/platforms.html#sub:version-catalog
/**
 * Artifacts the IntelliJ Platform already puts on the plugin classloader's parent. Bundling a
 * second copy of any of them is either forbidden (kotlin-stdlib, kotlinx-coroutines — see
 * https://jb.gg/intellij-platform-kotlin-coroutines) or pure weight.
 *
 * Verified present in the 2025.3 distribution:
 *   kotlin-stdlib, kotlinx-coroutines, slf4j-api  → lib/util-8.jar
 *   kotlin-reflect                                → lib/module-intellij.libraries.kotlin.reflect.jar
 *
 * kotlin-reflect matters beyond weight: Ktor drags in a version built against a newer stdlib
 * than the platform ships, and reflect/stdlib must move together.
 *
 * NOT excluded, deliberately:
 *   ktor-server        — the platform bundles only the Ktor *client*
 *   kotlinx-serialization, kotlinx-io, kotlinx-collections-immutable — the platform has them,
 *       but the SDK's generated serializers are compiled against 1.11.0 and the platform's are
 *       older; plugin-first classloading keeps ours local to this plugin.
 */
fun ExternalModuleDependency.excludePlatformProvided() {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-reflect")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-jdk8")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-bom")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-slf4j")
    exclude(group = "org.slf4j")
}

// Configure project's dependencies
// The Maven adapter is optional at runtime. Keep Maven out of the default
// headless suite so unrelated Maven-only tools do not alter its discovery contract.
val mavenCompilerApi = files(provider { intellijPlatform.platformPath.resolve("plugins/maven/lib/maven.jar") })

dependencies {
    compileOnly(mavenCompilerApi)
    // MCP protocol: JSON-RPC envelope, initialize/version negotiation, tools/list, tools/call,
    // Streamable HTTP + legacy SSE transports, DNS-rebinding protection.
    implementation(libs.mcp.kotlin.sdk.server) { excludePlatformProvided() }

    implementation(libs.jtoon)
    // Persistent collections let hierarchy continuation snapshots share unchanged storage across
    // retriable cursor pages. The artifact itself is not platform-provided, so it is bundled; the
    // exclusion only drops its transitive kotlin-stdlib, which the IDE already ships.
    implementation(libs.kotlinx.collections.immutable) { excludePlatformProvided() }

    // Ktor engine. ktor-server-core arrives transitively from the SDK at the version the SDK was
    // compiled against, which is exactly what we want. CORS is not a dependency: the plugin
    // reflects loopback origins itself (see LocalOriginGuard) because Ktor's CORS plugin matches
    // hosts including the port, and this server accepts any loopback port.
    implementation(libs.ktor.server.cio) { excludePlatformProvided() }
    // kotlin-sdk 0.10.0 installs the SSE plugin but not ContentNegotiation, and its transports
    // answer with `call.respond(<serializable>)`. Without a JSON converter registered Ktor turns
    // every MCP response into an empty 406. Later SDK versions install it themselves; until we
    // can move to one, McpKtorServer installs it and these two artifacts supply it.
    implementation(libs.ktor.server.content.negotiation) { excludePlatformProvided() }
    implementation(libs.ktor.serialization.kotlinx.json) { excludePlatformProvided() }

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.opentest4j)
    // Drives the running server with an independent MCP implementation — the strongest available
    // statement that the wire contract is intact.
    testImplementation(libs.mcp.kotlin.sdk.client) { excludePlatformProvided() }
    testImplementation(libs.ktor.client.cio) { excludePlatformProvided() }
    testImplementation(libs.mockk) {
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
        exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-bom")
    }

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        pluginVerifier()

        intellijIdea(providers.gradleProperty("platformVersion"))

        // Plugin Dependencies. Uses `platformBundledPlugins` property from the gradle.properties file for bundled IntelliJ Platform plugins.
        bundledPlugins(providers.gradleProperty("platformBundledPlugins").map { it.split(',') })

        // Plugin Dependencies. Uses `platformPlugins` property from the gradle.properties file for plugin from JetBrains Marketplace.
        plugins(providers.gradleProperty("platformPlugins").map { it.split(',') })

        // Module Dependencies. Uses `platformBundledModules` property from the gradle.properties file for bundled IntelliJ Platform modules.
        bundledModules(providers.gradleProperty("platformBundledModules").map { it.split(',') })

        testFramework(TestFrameworkType.Platform)
        // Makes LightJavaCodeInsightFixtureTestCase and the JAVA_* project descriptors available.
        // NOTE: no test currently supplies a descriptor, so fixtures still run without an SDK and
        // java.lang.* does not resolve. Wiring getProjectDescriptor() is the remaining half — see
        // the "Known gaps" note in CONTRIBUTING.md.
        testFramework(TestFrameworkType.Plugin.Java)

        // `ide_list_tests` reads the `com.intellij.testFramework` extension point. The Java plugin
        // declares that EP but ships no implementations, so without the JUnit plugin the extension
        // list is empty and the tool can only ever return "No test frameworks are registered" —
        // i.e. the tool is untestable. Test-scoped so production dependencies are unchanged.
        testBundledPlugin("JUnit")
        if (mavenPluginTests.get()) {
            testBundledPlugins("com.intellij.properties", "org.jetbrains.idea.maven")
        }
        if (kotlinPluginTests.get()) {
            testBundledPlugin("org.jetbrains.kotlin")
        }
    }
}

if (mavenPluginTests.get()) {
    kotlin.sourceSets.named("test") {
        kotlin.srcDir("src/mavenPluginTest/kotlin")
    }
}

if (kotlinPluginTests.get()) {
    kotlin.sourceSets.named("test") {
        kotlin.srcDir("src/kotlinPluginTest/kotlin")
    }
    // Fixtures use reflection; the bundled plugin's newer metadata is not needed for compilation.
    tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
        libraries.setFrom(files(sourceSets.main.get().output, configurations.testCompileClasspath).filter {
            !it.invariantSeparatorsPath.contains("/plugins/Kotlin/")
        })
    }
}

// All platform tests need the IDE's matching stdlib, not just opt-in Kotlin plugin tests.
// PlatformTaskSupport also calls newer Kotlin APIs (e.g. sequenceOf(Object)); Gradle's
// injected stdlib can shadow the IDE runtime and fail during modal progress/conflict discovery.
configurations.testRuntimeClasspath {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
}

// Configure IntelliJ Platform Gradle Plugin - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = providers.gradleProperty("pluginVersion")

        // Extract the <!-- Plugin description --> section from README.md and provide for the plugin's manifest
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"

            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        val changelog = project.changelog // local variable for configuration cache compatibility
        // Get the latest available change notes from the changelog file
        changeNotes = providers.gradleProperty("pluginVersion").map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        // The pluginVersion is based on the SemVer (https://semver.org) and supports pre-release labels, like 2.1.7-alpha.3
        // Specify pre-release label to publish the plugin in a custom Release Channel automatically. Read more:
        // https://plugins.jetbrains.com/docs/intellij/deployment.html#specifying-a-release-channel
        channels = providers.gradleProperty("pluginVersion")
            .map { listOf(it.substringAfter('-', "").substringBefore('.').ifEmpty { "default" }) }
    }

    pluginVerification {
        // Marketplace review rejects internal API usage; fail CI on it too
        // (the default failure level covers only compatibility problems).
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
        )
        ides {
            recommended()
            // Keep the explicitly supported compatibility range under verifier coverage.
            create("IU", "2025.3")
            // CI must use a published IDE release version, not a raw build number.
            // 2026.1 resolves correctly in JetBrains repositories and still keeps 261 as the baseline.
            create("IU", "2026.1")
        }
    }
}

// Configure Gradle Changelog Plugin - read more: https://github.com/JetBrains/gradle-changelog-plugin
changelog {
    groups.empty()
    versionPrefix.set("")
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
}

tasks {
    wrapper {
        gradleVersion = providers.gradleProperty("gradleVersion").get()
    }

    // The plugin reports its own version to MCP clients in `initialize`. Every platform API that
    // can read it off the descriptor — PluginManagerCore.getPlugin, PluginManager.getPlugins,
    // getPluginByClass, findEnabledPlugin — is @ApiStatus.Internal as of 2026.2, and the verifier
    // fails the build on internal API usage. So the build stamps the version into a resource
    // instead. Scoped to the one file: `expand` would otherwise choke on `$` in McpBundle.
    processResources {
        val pluginVersion = providers.gradleProperty("pluginVersion")
        inputs.property("pluginVersion", pluginVersion)
        filesMatching("mcp-server.properties") {
            expand("pluginVersion" to pluginVersion.get())
        }
    }

    test {
        // Skips must be visible. A silently-skipped test is indistinguishable from a
        // passing one in the console, which is how 16 JS/TS tests went years without
        // executing.
        testLogging {
            events("skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }

        // Gradle's -D lands on the daemon, not the forked test JVM, so it has to be forwarded
        // explicitly for ToolManifestContractUnitTest's golden-file regeneration to see it.
        providers.systemProperty("contract.update").orNull?.let {
            systemProperty("contract.update", it)
        }

        // Tier selection: `./gradlew test -Ptier=unit` or `-Ptier=platform`.
        //
        // Gradle's `--tests` flag has no negation operator and OR-combines repeated
        // occurrences, so the once-documented
        //   --tests "*Test" --tests "!*UnitTest*"
        // silently selected the entire suite. Filters are applied here instead, on the
        // single Test task the IntelliJ Platform plugin fully configures — a separately
        // registered Test task resolves to NO-SOURCE because it inherits none of that
        // platform wiring.
        when (providers.gradleProperty("tier").orNull) {
            null, "all" -> Unit
            "unit" -> filter { includeTestsMatching("*UnitTest") }
            "platform" -> filter {
                includeTestsMatching("*Test")
                excludeTestsMatching("*UnitTest")
            }
            else -> throw GradleException("Unknown -Ptier value. Use: unit, platform, or all.")
        }
    }

    // NOTE: publishPlugin intentionally does NOT depend on patchChangelog (upstream template
    // removed it too). At publish time CHANGELOG.md already contains the version section —
    // either from the version-bump PR or from the Release workflow's explicit patch step —
    // and re-patching with an empty [Unreleased] would create a duplicate section.

//    runIde {
//        jvmArgs("-Xmx20g", "-Xms1g")
//    }

    // Copy the proxy shadow jar into the plugin sandbox so ProxyLauncher can find it.
    // The jar is a standalone executable — it must NOT be on the plugin's classpath
    // (it bundles its own Ktor). It sits in lib/ alongside the plugin jars but is only
    // ever launched via ProcessBuilder.
    named<org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask>("prepareSandbox") {
        dependsOn(":proxy:shadowJar")
        from(project(":proxy").layout.buildDirectory.file("libs/proxy-all.jar")) {
            into("${pluginName.get()}/proxy")
        }
    }
}
