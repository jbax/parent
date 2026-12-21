package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.initialization.*
import org.gradle.api.logging.*
import org.gradle.api.model.*
import org.gradle.api.plugins.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.bundling.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*

/// Moves all classpath JARs onto the module path at execution time when `enabled` resolves to true.
fun Task.moveClasspathToModulePath(
	enabled: Provider<Boolean>,
	getClasspath: () -> Set<File>,
	clearClasspath: () -> Unit,
	applyJars: (Set<File>) -> Unit
) {
	doFirst {
		if (!enabled.get()) return@doFirst
		val allJars = getClasspath()
		if (allJars.isEmpty()) return@doFirst
		applyJars(allJars)
		clearClasspath()
	}
}

/// Replaces all outgoing artifacts and variant artifacts on this configuration with `archive`.
fun Configuration.replaceOutgoingWith(archive: TaskProvider<out AbstractArchiveTask>) {
	outgoing.artifacts.clear()
	outgoing.artifact(archive)
	outgoing.variants.configureEach {
		artifacts.clear()
		artifact(archive)
	}
}

private fun Iterable<String>.anyContainsIgnoreCase(keyword: String): Boolean = any { it.contains(keyword, ignoreCase = true) }

/// True when `keyword` (e.g. `spotbugs`, `cpd`) was requested on the CLI or by the active profile's `run`/`choose` lists.
fun Project.isExplicitStaticAnalysisRequested(keyword: String): Boolean {
	if (gradle.startParameter.taskNames.anyContainsIgnoreCase(keyword)) return true
	val activeProfile = resolveActiveProfileForProject(project) ?: return false
	return activeProfile.expandedRunTasks().anyContainsIgnoreCase(keyword) ||
		activeProfile.choose.map { it.raw }.anyContainsIgnoreCase(keyword)
}

private val DEFAULT_STATIC_ANALYSIS_LIFECYCLE_TASKS = setOf("tasks", "help", "check", "build")
private val JACOCO_LIFECYCLE_TASKS = setOf("tasks", "help")

private fun Project.requestedSimpleTaskNames(): List<String> = gradle.startParameter.taskNames.map { it.substringAfterLast(':') }

/// True when `keyword` was explicitly requested or wired as a publish/release gate for a requested publish/release task.
internal fun Project.isStaticAnalysisOrGateRequested(keyword: String): Boolean {
	if (isExplicitStaticAnalysisRequested(keyword)) return true
	if (requestedSimpleTaskNames().any { it.startsWith("publish") || it == "prepareRelease" }) {
		val config = getReactorConfig()
		val gateTasks = config.csvList(ReactorConfig.KEY_PUBLISH_TASKS) + config.csvList(ReactorConfig.KEY_RELEASE_PREPARE_TASKS)
		if (gateTasks.anyContainsIgnoreCase(keyword)) return true
	}
	return false
}

/// True when a heavy static-analysis plugin matching `keyword` must be applied during configuration
/// (explicitly requested, wired as a publish/release gate for a requested publish/release task, or queried via `lifecycleTasks`).
internal fun Project.isStaticAnalysisPluginNeeded(keyword: String, lifecycleTasks: Set<String> = DEFAULT_STATIC_ANALYSIS_LIFECYCLE_TASKS): Boolean =
	isStaticAnalysisOrGateRequested(keyword) || requestedSimpleTaskNames().any { it in lifecycleTasks }

/// True when JaCoCo plugins should be applied during configuration (explicitly requested, wired as a publish/release gate, or queried via `tasks`/`help`).
internal fun Project.isJacocoPluginNeeded(): Boolean = isStaticAnalysisPluginNeeded("jacoco", JACOCO_LIFECYCLE_TASKS)

/// Resolves the `libs.versions.toml` file from explicit `reactor.catalog.file`, this build's `gradle/`, `<modulesDir>/gradle/`, or a sibling reactor.
private fun Settings.catalogSearchDirs(): List<File> {
	val reactorBuildDirectory = reactorBuildDirectoryName()
	val modulesDir = getReactorSetting(ReactorConfig.KEY_MODULES_DIR)?.let { resolvePath(rootDir, it) }
	return buildList {
		if (rootDir.buildLogicDir.isDirectory || getReactorSetting(ReactorConfig.KEY_VIEW_PARENT_DIR) != null) {
			if (modulesDir != null) add(modulesDir.gradleDir)
			add(rootDir.gradleDir)
		} else {
			add(rootDir.gradleDir)
			if (modulesDir != null) add(modulesDir.gradleDir)
		}
		add(rootDir / "../${ReactorConfig.DIR_GRADLE}")
		add(rootDir / "../$reactorBuildDirectory/${ReactorConfig.DIR_GRADLE}")
	}.distinctBy { it.canonicalPath }
}

/// Locates `libs.versions.toml` via `reactor.catalog.file`, this build's `gradle/`, `<modulesDir>/gradle/`, or a sibling reactor.
fun Settings.resolveLibsCatalogFile(): File {
	getReactorSetting(ReactorConfig.KEY_CATALOG_FILE)?.let { explicit ->
		val file = resolvePath(rootDir, explicit)
		if (file.isFile) return file
		fail("Configured ${ReactorConfig.KEY_CATALOG_FILE} does not exist: ${file.canonicalPath}")
	}
	val searchDirs = catalogSearchDirs()
	return searchDirs.map { it / "libs.versions.toml" }.firstOrNull { it.isFile }
		?: fail("org.jbax.shared-catalogs could not find libs.versions.toml. Searched: ${searchDirs.joinToString { it.canonicalPath }}. Set ${ReactorConfig.KEY_CATALOG_FILE} or ${ReactorConfig.KEY_BUILD_DIR} in gradle/reactor.properties or pass -P${ReactorConfig.KEY_BUILD_DIR}=<dir>.")
}

/// Resolves `release.versions.toml` from this build's `gradle/`, `<modulesDir>/gradle/`, or a sibling reactor, or null when absent.
fun Settings.resolveReleaseCatalogFile(): File? =
	catalogSearchDirs().map { it / "release.versions.toml" }.firstOrNull { it.isFile }

/// Discovers Git-backed private test directories for all modules in `plan`.
internal fun discoverPrivateTestRepos(rootDir: File, config: ReactorConfig, moduleDirs: Map<String, File>, logger: Logger): Map<String, File> = buildMap {
	moduleDirs.forEach { (name, dir) ->
		privateTestDirectoryFor(rootDir, config, name, dir, logger)?.takeIf { GitRepo(it).isGitRepo() }?.let { put(name, it) }
	}
}

fun ExtensionAware.extraPropertyOrNull(key: String): Any? = extensions.extraProperties.takeIf { it.has(key) }?.get(key)
fun Project.extraString(key: String): String? = extraPropertyOrNull(key)?.toString()
fun Project.extraBoolean(key: String): Boolean = extraPropertyOrNull(key) == true

fun Project.getCatalog(name: String): VersionCatalog =
	extensions.getByType(VersionCatalogsExtension::class.java).find(name).orElseThrow { GradleException("Build Error: Catalog '$name' not found. Check ${ReactorConfig.FILE_SETTINGS}") }

fun Project.library(name: String): Provider<MinimalExternalModuleDependency> =
	getCatalog(ReactorConfig.CATALOG_LIBS).findLibrary(name).orElseThrow { GradleException("Build Error: Library '$name' is missing from libs.versions.toml") }

fun Project.cpdMinimumTokenCountOrNull(): Int? {
	val raw = prop("tokens") ?: reactorSetting(ReactorConfig.KEY_CPD_MIN_TOKENS) ?: prop("cpdMinimumTokenCount") ?: return null
	return parseBoundedInt(raw, "CPD minimum token count", min = 1)
}

fun Project.versionStrOrNull(catalogName: String, versionName: String): String? =
	extensions.findByType(VersionCatalogsExtension::class.java)
		?.find(catalogName)
		?.orElse(null)
		?.findVersion(versionName)
		?.orElse(null)
		?.requiredVersion
		.trimmedOrNull()

fun Project.versionStrOrDefault(catalogName: String, versionName: String, default: String): String =
	versionStrOrNull(catalogName, versionName) ?: default

fun Project.versionStr(catalogName: String, versionName: String): String =
	getCatalog(catalogName).findVersion(versionName).orElseThrow { GradleException("Build Error: Version '$versionName' is missing from catalog '$catalogName'") }.requiredVersion

/// Latest JDK supported by this build (at least the max of `libs.versions.java` / runtime JVM, configured `reactor.target.jdk`, and `reactor.baseline.jdk`).
fun Project.latestJdk(): Int {
	val config = getReactorConfig()
	val runtimeOrCatalogJdk = versionStrOrNull(ReactorConfig.CATALOG_LIBS, "java")?.toIntOrNull()
		?: JavaVersion.current().majorVersion.toIntOrNull()
		?: ReactorConfig.DEFAULT_JAVA_VERSION
	val configuredTarget = config.fileValue(ReactorConfig.KEY_TARGET_JDK)?.toIntOrNull() ?: 0
	val configuredBaseline = config[ReactorConfig.KEY_BASELINE_JDK]?.toIntOrNull() ?: 0
	return maxOf(runtimeOrCatalogJdk, configuredTarget, configuredBaseline)
}

private val NON_ALNUM_REGEX = Regex("[^A-Za-z0-9]")

private val JAVA_MODULE_KEYWORDS = setOf(
	"abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
	"default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
	"implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
	"protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
	"throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null", "_"
)

/// Validates `reactor.java.automatic-module-name` (`none` or `auto`, default `none`).
internal fun ReactorConfig.automaticModuleNameMode(): String = when (val raw = this[ReactorConfig.KEY_JAVA_AUTOMATIC_MODULE_NAME]?.lowercase() ?: "none") {
	"none", "auto" -> raw
	else -> fail("Invalid ${ReactorConfig.KEY_JAVA_AUTOMATIC_MODULE_NAME} '$raw'; expected none or auto.")
}

private fun sanitizeJavaModuleSegment(segment: String): String {
	val cleaned = NON_ALNUM_REGEX.replace(segment, "")
	if (cleaned.isEmpty()) return ""
	val nonDigitStart = if (cleaned[0].isDigit()) "_$cleaned" else cleaned
	return if (nonDigitStart in JAVA_MODULE_KEYWORDS) "${nonDigitStart}_" else nonDigitStart
}

/// Computes valid Java module identifier `<reactor.base.package>.<sanitizedSuffix>` by stripping `<reactor.name>-`
/// and sanitizing dot-separated segments (prefixing leading digits with `_` and suffixing Java keywords with `_`).
internal fun deriveAutomaticModuleName(config: ReactorConfig, moduleName: String): String {
	val reactorName = config.baseReactorName
	val stripped = if (!reactorName.isNullOrBlank()) moduleName.removePrefix("$reactorName-") else moduleName
	return (config.basePackage.split('.') + stripped.split('.')).map(::sanitizeJavaModuleSegment).filter { it.isNotEmpty() }.joinToString(".")
}

/// Resolves and adds comma-separated catalog aliases (`alias`, `bundle:<name>`, `platform:<name>`) from `configKey` to `targetConfigs`.
internal fun Project.applyConfiguredDependencies(configKey: String, vararg targetConfigs: String) {
	val entries = getReactorConfig().csvList(configKey)
	if (entries.isEmpty()) return
	val catalog = getCatalog(ReactorConfig.CATALOG_LIBS)
	fun requireLib(alias: String) = catalog.findLibrary(alias).orElseThrow { GradleException("Build Error: Library '$alias' (from $configKey) is missing from libs.versions.toml") }
	entries.forEach { entry ->
		val depProvider: Provider<*> = when {
			entry.startsWith("bundle:") -> {
				val alias = entry.removePrefix("bundle:").trim()
				catalog.findBundle(alias).orElseThrow { GradleException("Build Error: Bundle '$alias' (from $configKey) is missing from libs.versions.toml") }
			}
			entry.startsWith("platform:") -> dependencies.platform(requireLib(entry.removePrefix("platform:").trim()))
			else -> requireLib(entry)
		}
		targetConfigs.forEach { dependencies.addProvider(it, depProvider) }
	}
}

/// Validates and parses a target JDK value against `latest`.
internal fun parseTargetJdk(raw: String, latest: Int): Int {
	val parsed = raw.toIntOrNull() ?: fail("Invalid targetJdk '$raw'; expected an integer")
	if (parsed < 1) fail("targetJdk $parsed must be a positive integer")
	if (parsed > latest) fail("targetJdk $parsed is newer than the build JDK $latest")
	return parsed
}

/// Primary baseline JDK for published artifacts (`reactor.baseline.jdk`, defaulting to file-configured `reactor.target.jdk`, else `libs.versions.java` / `latestJdk`).
fun Project.baselineJdk(): Int {
	val latest = latestJdk()
	val config = getReactorConfig()
	val raw = config[ReactorConfig.KEY_BASELINE_JDK]
		?: config.fileValue(ReactorConfig.KEY_TARGET_JDK)
		?: versionStrOrNull(ReactorConfig.CATALOG_LIBS, "java")
		?: latest.toString()
	return parseTargetJdk(raw, latest)
}

/// Target bytecode/API level (overridable via `-PtargetJdk=<N>` or `reactor.target.jdk`).
fun Project.targetJdk(): Int {
	val latest = latestJdk()
	val raw = prop("targetJdk") ?: reactorValue(ReactorConfig.KEY_TARGET_JDK, latest.toString())
	return parseTargetJdk(raw, latest)
}

fun Project.isBackportBuild(): Boolean = targetJdk() < baselineJdk()

fun Project.artifactIdSuffix(): String = if (isBackportBuild()) "-jdk${targetJdk()}" else ""

fun Project.publishedArtifactId(): String = name + artifactIdSuffix()

/// Directories next to the reactor root that never contain a module.
val reactorIgnoredDirectories = setOf(ReactorConfig.DEFAULT_BUILD_DIR, "gradle", "build", ".gradle", ReactorConfig.DIR_GIT, ".idea")

/// Retrieves all valid reactor submodules sorted by name (directories containing build.gradle.kts or nested builds).
fun discoverReactorModules(reactorRoot: File, ignored: Set<String> = reactorIgnoredDirectories): List<File> =
	reactorRoot.childDirs { dir -> dir.name !in ignored && (dir.isNestedBuild() || (!dir.ownsBuildLogic() && dir.buildFile.exists())) }

/// Sibling folder carrying its own `build-logic`: a separate reactor unless it composes projects of its own.
private fun File.ownsBuildLogic(): Boolean = this.buildLogicDir.isDirectory

fun Project.reactorModulesRoot(): File = resolvePath(rootDir, getReactorConfig().modulesDir)
fun Project.reactorIgnoredDirs(): Set<String> = getReactorConfig().ignoredDirs()

/// Builds a deterministic [ReactorViewPlan] from discovered module directories.
fun planReactorModules(
	moduleDirs: List<File>,
	view: String,
	targets: List<String>,
	mode: String,
	reactorName: String? = null,
	dependencyExtractor: ((File) -> List<String>)? = null
): ReactorViewPlan {
	val sorted = moduleDirs.sortedBy { it.name }
	val names = sorted.names().toSet()
	val modules = sorted.map { PlanModule(name = it.name, repo = it, nestedBuild = it.isNestedBuild(), hasGit = GitRepo(it).isGitRepo()) }
	val extractor = dependencyExtractor ?: { dir -> dir.declaredProjectDependencies(names, reactorName) }
	val dependencies = sorted.associate { dir -> dir.name to extractor(dir).filter { it in names }.toSet() }
	return ReactorViewPlanner.plan(view, targets, mode, modules, dependencies)
}

/// Returns missing `project(":...")` references formatted as `:from -> :missing`.
fun missingProjectDependencies(modules: Iterable<File>, known: Set<String>, reactorName: String? = null): List<String> =
	modules.flatMap { dir -> dir.declaredProjectDependencies(known, reactorName).filter { it !in known }.map { ":${dir.name} -> :$it" } }

/// Health classification for a discovered reactor module's settings file.
enum class ModuleSettingsHealth { NESTED, OK, MISSING_SETTINGS, MISSING_ROOT_NAME }

fun inspectModuleSettings(dir: File): ModuleSettingsHealth = BuildScriptInspector.inspectSettings(dir).settingsHealth

/// JPMS module name declared in `src/main/java/module-info.java`, or null when absent.
fun jpmsModuleName(moduleDir: File): String? = BuildScriptInspector.inspectModuleInfo(moduleDir).jpmsName

/// Validates that all configured gate tasks exist and switches `render-docs` to `--check` mode when included.
internal fun Project.validateAndWireGateTasks(contextLabel: String, configKey: String, gateTasks: List<String>) {
	val missingGates = gateTasks.filter { tasks.findByName(it) == null }
	if (missingGates.isNotEmpty()) fail("$contextLabel requires missing task(s) from $configKey: ${missingGates.csv()}")
	if (ReactorConfig.TASK_RENDER_DOCS in gateTasks) tasks.withType(RenderDocsTask::class.java).configureEach { checkOnly.set(true) }
}

internal fun Project.forEachExistingGateTask(gateTasks: List<String>, action: (String) -> Unit) {
	gateTasks.filter { tasks.findByName(it) != null }.forEach(action)
}

/// Candidate workspace root directories containing sibling modules/docs, ordered by priority:
/// `rootDir.parentFile`, configured `reactor.modules.dir`, and grandparents of `reactor.extensions.dir`.
fun resolveWorkspaceRoots(rootDir: File, config: ReactorConfig): List<File> = buildSet {
	rootDir.parentFile?.let { add(it.canonicalFile) }
	config[ReactorConfig.KEY_MODULES_DIR]?.let { add(resolvePath(rootDir, it).canonicalFile) }
	extensionDirectories(rootDir, config.allValues()).forEach { extDir -> extDir.parentFile?.parentFile?.let(::add) }
}.toList()

/// Candidate workspace root directories for this project's reactor configuration.
fun Project.reactorWorkspaceRoots(): List<File> = resolveWorkspaceRoots(rootDir, getReactorConfig())

/// Resolves an optional reactor-level path against the real parent build root (so views share workspace-level directories), returning null when blank.
internal fun resolveReactorOptionalPath(rootDir: File, config: ReactorConfig, rawPath: String?): File? {
	val configured = rawPath.trimmedOrNull() ?: return null
	val baseDir = config[ReactorConfig.KEY_VIEW_PARENT_DIR]?.let { resolvePath(rootDir, it) } ?: rootDir
	return resolvePath(baseDir, configured).canonicalFile
}

/// Resolves a reactor-level directory setting against the real parent build root, falling back to `defaultDir` when blank.
internal fun resolveReactorDir(rootDir: File, config: ReactorConfig, key: String, defaultDir: File): File =
	resolveReactorOptionalPath(rootDir, config, config[key]) ?: defaultDir

/// Resolves a reactor-level directory setting for this project, defaulting to `<buildDir>/<defaultBuildSubdir>` when blank.
internal fun Project.resolveReactorDir(config: ReactorConfig, key: String, defaultBuildSubdir: String): File =
	resolveReactorDir(rootDir, config, key, layout.buildDirectory.dir(defaultBuildSubdir).file)

/// Applies external `*.gradle.kts` scripts from `reactor.extensions.dir` (top-level for all, `<scope>/` for root or modules).
fun Project.applyReactorExtensions(scope: String) {
	val config = getReactorConfig()
	if (!config.boolean(ReactorConfig.KEY_EXTENSIONS_ENABLED, true)) return
	val explicitCli = gradle.startParameter.projectProperties.containsKey(ReactorConfig.KEY_EXTENSIONS_DIR)
	if (reactorViewKind() == ReactorViewKind.RELEASE_TAG && !explicitCli) return
	val dirs = extensionDirectories(rootDir, config.allValues())
	if (dirs.isEmpty()) return
	dirs.forEach { dir ->
		if (!dir.isDirectory) fail("Configured ${ReactorConfig.KEY_EXTENSIONS_DIR} directory does not exist: ${dir.absolutePath}")
		listOfNotNull(dir, (dir / scope).ifDir())
			.flatMap { it.childFiles { f -> f.name.endsWith(".gradle.kts") } }
			.forEach { script -> apply(mapOf("from" to script)) }
	}
}

/// Retrieves all valid reactor submodules, excluding the current build root itself.
fun Project.getReactorModules(): List<File> = reactorModules(rootDir, reactorModulesRoot(), reactorIgnoredDirs())

internal fun reactorModules(rootDir: File, modulesRoot: File, ignored: Set<String>): List<File> =
	discoverReactorModules(modulesRoot, ignored).filterNot { it.canonicalFile == rootDir.canonicalFile }

/// A nested Gradle build (multi-project build): its settings file includes projects or builds outside `pluginManagement`.
fun File.isNestedBuild(): Boolean = BuildScriptInspector.inspectSettings(this).isNestedBuild

fun Project.getNestedBuildModules(): List<File> = getReactorModules().filter { it.isNestedBuild() }

/// Deterministically resolves sibling module token `raw` against `knownModules` using exact match first,
/// then `<reactorName>-<raw>`, then `<callerPrefix>-<raw>` when `reactorName` is omitted.
internal fun resolveSiblingModuleNameOrNull(
	raw: String,
	knownModules: Collection<String>,
	reactorName: String? = null,
	callerName: String? = null
): String? {
	val clean = raw.trim().removePrefix(":")
	if (clean.isEmpty()) return null
	if (clean in knownModules) return clean
	val configuredPrefix = reactorName.trimmedOrNull()
	if (configuredPrefix != null) {
		val prefixed = "$configuredPrefix-$clean"
		if (prefixed in knownModules) return prefixed
	}
	if (configuredPrefix == null && callerName != null && '-' in callerName) {
		val inferredPrefix = callerName.substringBefore('-')
		val prefixed = "$inferredPrefix-$clean"
		if (prefixed in knownModules) return prefixed
	}
	return null
}

/// Resolves a sibling module token for this Gradle [Project], failing fast when neither exact nor prefixed sibling exists.
internal fun Project.resolveSiblingModuleName(raw: String): String {
	val clean = raw.trim().removePrefix(":")
	val config = getReactorConfig()
	val modulesRoot = reactorModulesRoot()
	val activeNames = rootProject.subprojects.map { it.name }.toSet()
	fun existsAsModule(candidate: String): Boolean {
		if (candidate in activeNames) return true
		val dir = modulesRoot / candidate
		return dir.isDirectory && (dir.buildFile.isFile || dir.isNestedBuild())
	}
	if (clean.isNotEmpty() && existsAsModule(clean)) return clean
	val prefixes = listOfNotNull(
		config.baseReactorName,
		config[ReactorConfig.KEY_NAME],
		name.takeIf { '-' in it }?.substringBefore('-')
	).distinct()
	if (clean.isNotEmpty()) {
		prefixes.forEach { prefix ->
			val prefixed = "$prefix-$clean"
			if (existsAsModule(prefixed)) return prefixed
		}
	}
	val checked = (listOf(clean) + prefixes.map { "$it-$clean" }).distinct().joinToString(" or ") { "'$it'" }
	fail("Unknown sibling module '$raw' in :$name (checked $checked under ${modulesRoot.path}).")
}

/// Project dependencies declared in this module's build.gradle.kts (comments ignored), including `*Modules(...)` helpers.
fun File.declaredProjectDependencies(knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
	BuildScriptInspector.inspectBuild(this).allProjectDependencies(this, knownModules, reactorName)

/// Production project dependencies only (excludes test configurations and test module helpers).
fun File.declaredMainProjectDependencies(knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
	BuildScriptInspector.inspectBuild(this).mainProjectDependencies(this, knownModules, reactorName)

private val ROOT_ONLY_INFRA_TASKS = setOf(
	"createView", "viewClone", "viewVerify", "viewSync", "viewMerge", "viewRename", "viewFromTag",
	"viewDestroy", "viewAddModule", "viewRetireModule", "viewStatus", "viewList", "initializeModule",
	"checkReactorHealth", "auditBuildSystem", "generateManifest", "reactorViewPlan",
	"analyzeCoupling", "couplingUi", "buildNestedBuilds"
)

private val ROOT_QUALIFIED_ONLY_TASKS = setOf("render-docs", "prepareRelease")

private val ROOT_TASK_VALUE_OPTIONS = setOf(
	"--views-root", "--caller-dir", "--view", "--target", "--session", "--batch",
	"--source-view", "--slug", "--base", "--branch", "--profile", "--batches", "--count",
	"--repos", "--setup-cmd", "--verify-cmd", "--pre-merge-cmd", "--new-slug", "--tag",
	"--module", "--view-name", "--jvm-args", "--mode", "--output", "--max-weak-types",
	"--max-consumers", "--base-keywords", "--port", "--release-version"
)

/// True when CLI option `token` is `--tests` and consumes `next` as its pattern argument.
internal fun consumesTestsFlagValue(token: String, next: String): Boolean = token == "--tests" && !next.startsWith("-")

/// Extracts non-option task tokens from `taskNames`, skipping values consumed by options matching `consumesNext`.
internal fun nonOptionTaskTokens(taskNames: List<String>, consumesNext: (String, String) -> Boolean): List<String> = buildList {
	var i = 0
	while (i < taskNames.size) {
		val token = taskNames[i++].trim()
		if (token.isEmpty()) continue
		if (token.startsWith("-")) {
			if (i < taskNames.size && consumesNext(token, taskNames[i])) i++
			continue
		}
		add(token)
	}
}

/// True when every requested task token targets a root-only infrastructure task (or explicitly root-qualified
/// `:render-docs` / `:prepareRelease`) so `linkReactorView()` can skip linking sibling subprojects and nested builds.
internal fun isRootOnlyAutoViewInvocation(
	taskNames: List<String>,
	excludedTaskNames: Collection<String>,
	systemPropertiesArgs: Map<String, String>,
	systemPropertyLookup: (String) -> String? = System::getProperty
): Boolean {
	if (taskNames.isEmpty() || isIdeSyncInvocation(taskNames, systemPropertiesArgs, systemPropertyLookup)) return false
	if (excludedTaskNames.any { it.trim().startsWith(":") && modulePrefixOf(it.trim()) != null }) return false
	val tokens = nonOptionTaskTokens(taskNames) { token, _ -> '=' !in token && token in ROOT_TASK_VALUE_OPTIONS }
	return tokens.isNotEmpty() && tokens.all { token ->
		if (token.startsWith(":")) {
			token.indexOf(':', 1) < 0 && token.substring(1).let { it in ROOT_ONLY_INFRA_TASKS || it in ROOT_QUALIFIED_ONLY_TASKS }
		} else {
			token in ROOT_ONLY_INFRA_TASKS
		}
	}
}

/// Derives automatic view seeds when every requested task targets a known flat module (`:mod:task`),
/// falling back to the full reactor for IDE syncs, root/unqualified tasks, cross-module `-x`, or aggregator builds.
internal fun resolveAutoViewSeeds(
	taskNames: List<String>,
	excludedTaskNames: Collection<String>,
	reactorModules: Map<String, File>,
	systemPropertiesArgs: Map<String, String>,
	systemPropertyLookup: (String) -> String? = System::getProperty,
	reactorName: String? = null
): List<String> {
	if (taskNames.isEmpty() || isIdeSyncInvocation(taskNames, systemPropertiesArgs, systemPropertyLookup)) return emptyList()
	val seeds = LinkedHashSet<String>()
	for (token in nonOptionTaskTokens(taskNames, ::consumesTestsFlagValue)) {
		val mod = modulePrefixOf(token) ?: return emptyList()
		if (mod !in reactorModules) return emptyList()
		seeds += mod
	}
	if (seeds.isEmpty()) return emptyList()
	if (excludedTaskNames.any { it.trim().startsWith(":") && modulePrefixOf(it.trim()) !in seeds }) return emptyList()
	val closure = reactorViewModules(reactorModules, seeds.toList(), dependents = false, reactorName = reactorName)
	if (closure.any { reactorModules[it]?.let { dir -> BuildScriptInspector.inspectBuild(dir).usesWholeReactorBlocks } == true }) return emptyList()
	return seeds.toList()
}

internal fun modulePrefixOf(taskPath: String): String? {
	if (!taskPath.startsWith(":")) return null
	val second = taskPath.indexOf(':', 1)
	return if (second in 2 until taskPath.lastIndex) taskPath.substring(1, second) else null
}

/// Modules of a focused reactor view; forward dependency closures walk lazily from `seeds`, reverse closures delegate to [ReactorViewPlanner].
fun reactorViewModules(
	allModules: Map<String, File>,
	seeds: List<String>,
	dependents: Boolean = false,
	reactorName: String? = null
): List<String> {
	val validSeeds = seeds.filter { it in allModules }
	if (validSeeds.isEmpty()) return emptyList()
	if (!dependents) {
		val visited = LinkedHashSet<String>()
		val pending = ArrayDeque<String>().apply { validSeeds.forEach(::add) }
		while (pending.isNotEmpty()) {
			val module = pending.removeFirst()
			if (!visited.add(module)) continue
			val dir = allModules[module] ?: continue
			dir.declaredProjectDependencies(allModules.keys, reactorName)
				.asSequence()
				.filter { it in allModules && it != module && it !in visited }
				.sorted()
				.forEach(pending::add)
		}
		return visited.sorted()
	}
	return planReactorModules(allModules.values.toList(), "view", validSeeds, ReactorViewPlanner.MODE_DEPENDENTS, reactorName = reactorName).modules
}

/// Resolves `reactor.view` or auto-view selection and links modules/nested builds into `Settings`.
internal fun Settings.linkReactorView() {
	val log = Logging.getLogger("org.jbax.reactor")
	propagateStrictTestsSetting()
	val reactorConfig = getReactorConfig()
	reactorConfig[ReactorConfig.KEY_NAME]?.let { rootProject.name = it }
	if (reactorConfig.binaryDeps != null) {
		val reactorGroup = reactorConfig.trimmed(ReactorConfig.KEY_GROUP)
		dependencyResolutionManagement {
			repositories {
				mavenLocal {
					if (reactorGroup.isNotEmpty()) content { includeGroup(reactorGroup) }
				}
			}
		}
	}
	val ignoredDirectories = reactorConfig.ignoredDirs()
	val modulesDirectory = getReactorSetting(ReactorConfig.KEY_MODULES_DIR) ?: reactorConfig.value(ReactorConfig.KEY_MODULES_DIR, "..")
	val reactorRoot = resolvePath(rootDir, modulesDirectory)

	val viewSeeds = getReactorSetting(ReactorConfig.KEY_VIEW)
		?.let(::parseCsvList)
		?.map { it.removePrefix(":") }
		?.filter { it.isNotEmpty() && it !in ignoredDirectories }
		?.distinct()
		.orEmpty()

	val viewKind = ReactorViewKind.parseOrNull(getReactorSetting(ReactorConfig.KEY_VIEW_KIND))
	val explicitCliView = gradle.startParameter.projectProperties.containsKey(ReactorConfig.KEY_VIEW) || System.getProperty(ReactorConfig.KEY_VIEW) != null
	val autoViewEligible = viewSeeds.isEmpty() && gradle.parent == null &&
		!isReactorFlagSet(ReactorConfig.KEY_VIEW_DEPENDENTS) && reactorConfig.boolean(ReactorConfig.KEY_VIEW_AUTO, true)

	if (autoViewEligible && viewKind != ReactorViewKind.WORKTREE &&
		isRootOnlyAutoViewInvocation(gradle.startParameter.taskNames, gradle.startParameter.excludedTaskNames, gradle.startParameter.systemPropertiesArgs)
	) {
		log.info("Reactor auto-view: root-only task(s) -> 0 subprojects linked")
		return
	}

	val (nestedBuilds, flatModules) = discoverReactorModules(reactorRoot, ignoredDirectories)
		.filterNot { it.canonicalFile == rootDir.canonicalFile }
		.partition { it.isNestedBuild() }
	val reactorModules = flatModules.associateBy { it.name }

	val worktreeManifestModules = if (viewKind == ReactorViewKind.WORKTREE && !explicitCliView) {
		ViewManifest.readOrNull(rootDir)?.modules?.filter { it in reactorModules }.orEmpty()
	} else {
		emptyList()
	}

	val reactorName = reactorConfig.baseReactorName
	val includeNestedBuilds = reactorConfig.boolean(ReactorConfig.KEY_NESTED_BUILDS, true)
	val autoViewSeeds = if (autoViewEligible && worktreeManifestModules.isEmpty()) {
		resolveAutoViewSeeds(
			taskNames = gradle.startParameter.taskNames,
			excludedTaskNames = gradle.startParameter.excludedTaskNames,
			reactorModules = reactorModules,
			systemPropertiesArgs = gradle.startParameter.systemPropertiesArgs,
			reactorName = reactorName
		)
	} else {
		emptyList()
	}

	fun includeFlatModules(modules: Collection<String>) {
		modules.forEach { module ->
			include(module)
			project(":$module").projectDir = reactorModules.getValue(module)
		}
	}

	fun linkSelectedModules(modules: List<String>, summary: String, quiet: Boolean) {
		missingProjectDependencies(reactorModules.values.filter { it.name in modules }, modules.toSet(), reactorName)
			.forEach { println("Reactor view: warning - $it, which is not present next to the build root") }
		if (quiet) log.info(summary) else println(summary)
		includeFlatModules(modules)
	}

	fun missingViewException(seeds: List<String>, available: Iterable<String>): GradleException = GradleException(
		"${ReactorConfig.KEY_VIEW}: none of ${seeds.joinToString(", ") { ":$it" }} exists in the reactor. Available modules: ${available.sorted().csv()}"
	)

	when {
		viewSeeds.isEmpty() && worktreeManifestModules.isEmpty() && autoViewSeeds.isEmpty() -> {
			if (includeNestedBuilds) {
				nestedBuilds.forEach { build -> log.info("Reactor: linking nested build ${build.name}"); includeBuild(build.absolutePath) }
			} else if (nestedBuilds.isNotEmpty()) {
				log.info("Reactor: nested builds disabled (${ReactorConfig.KEY_NESTED_BUILDS}=false)")
			}
			reactorModules.keys.forEach { log.info("Reactor: linking $it") }
			includeFlatModules(reactorModules.keys)
		}
		autoViewSeeds.isNotEmpty() -> {
			val viewModules = reactorViewModules(reactorModules, autoViewSeeds, dependents = false, reactorName = reactorName)
			val label = autoViewSeeds.joinToString(", ") { ":$it" }
			linkSelectedModules(viewModules, "Reactor auto-view: dependencies of $label -> ${viewModules.size} module(s): ${viewModules.csv()}", quiet = true)
		}
		else -> {
			val nestedByName = nestedBuilds.associateBy { it.name }
			val (nestedSeeds, topSeeds) = viewSeeds.partition { it in nestedByName }
			nestedSeeds.sorted().forEach { seed ->
				val build = nestedByName.getValue(seed)
				log.info("Reactor view: linking nested build ${build.name}")
				includeBuild(build.absolutePath)
			}
			if (topSeeds.isEmpty() && worktreeManifestModules.isEmpty()) {
				if (nestedSeeds.isEmpty()) throw missingViewException(viewSeeds, reactorModules.keys + nestedByName.keys)
			} else {
				val dependents = isReactorFlagSet(ReactorConfig.KEY_VIEW_DEPENDENTS)
				val viewModules = (reactorViewModules(reactorModules, topSeeds, dependents, reactorName = reactorName) + worktreeManifestModules).distinct()
				topSeeds.filter { it !in reactorModules }.forEach {
					println("Reactor view: warning - '$it' has no ${ReactorConfig.FILE_BUILD} in the reactor, skipping")
				}
				if (viewModules.isEmpty()) throw missingViewException(topSeeds, reactorModules.keys)
				val seedLabel = topSeeds.ifEmpty { worktreeManifestModules }.joinToString(", ") { ":$it" }
				val modeLabel = if (dependents) "dependents of" else "dependencies of"
				linkSelectedModules(viewModules, "Reactor view: $modeLabel $seedLabel -> ${viewModules.size} module(s): ${viewModules.csv()}", quiet = false)
			}
		}
	}
}

/// Publishing behavior of the current build root.
enum class ReactorViewKind(val id: String) {
	REACTOR("reactor"),
	SHARED("shared"),
	WORKTREE("worktree"),
	RELEASE_TAG("release-tag");

	companion object {
		fun parseOrNull(raw: String?): ReactorViewKind? {
			val normalized = raw?.trim()?.lowercase()?.replace('_', '-') ?: return null
			return entries.firstOrNull { it.id == normalized }
		}
	}
}

fun Project.reactorViewKind(): ReactorViewKind {
	val config = getReactorConfig()
	val view = config.value(ReactorConfig.KEY_VIEW)
	val qualifier = config.versionQualifier
	val declared = config[ReactorConfig.KEY_VIEW_KIND]
	val kind = when {
		declared != null -> ReactorViewKind.parseOrNull(declared) ?: fail("Unknown ${ReactorConfig.KEY_VIEW_KIND} '$declared' (expected shared, worktree, or release-tag).")
		view.isBlank() -> ReactorViewKind.REACTOR
		qualifier.isBlank() -> ReactorViewKind.SHARED
		else -> ReactorViewKind.WORKTREE
	}
	if (kind == ReactorViewKind.REACTOR) {
		if (view.isNotBlank()) fail("${ReactorConfig.KEY_VIEW_KIND}=reactor cannot be used with ${ReactorConfig.KEY_VIEW}=$view.")
	} else {
		if (view.isBlank()) fail("${ReactorConfig.KEY_VIEW_KIND}=${kind.id} requires ${ReactorConfig.KEY_VIEW} to name the target module(s).")
		if (kind == ReactorViewKind.WORKTREE && qualifier.isBlank()) fail("${ReactorConfig.KEY_VIEW_KIND}=worktree requires a ${ReactorConfig.KEY_VERSION_QUALIFIER}.")
		if (kind != ReactorViewKind.WORKTREE && qualifier.isNotBlank()) fail("${ReactorConfig.KEY_VIEW_KIND}=${kind.id} requires a blank ${ReactorConfig.KEY_VERSION_QUALIFIER}.")
	}
	return kind
}

/// Reactor module selection: links all sibling modules, an explicit `reactor.view`, or an automatic single-module slice.
class ReactorViewSettingsPlugin : Plugin<Settings> {
	override fun apply(settings: Settings) {
		ViewRefreshSync.syncIfNeeded(settings)
		settings.linkReactorView()
	}
}

/// Registers Java toolchain downloads and wires shared `libs` and `release` catalogs from the nearest reactor or modules `gradle/` directory.
class SharedCatalogsSettingsPlugin @javax.inject.Inject constructor(private val objects: ObjectFactory) : Plugin<Settings> {
	override fun apply(settings: Settings) = with(settings) {
		ViewRefreshSync.syncIfNeeded(this)
		pluginManager.apply("org.gradle.toolchains.foojay-resolver-convention")
		propagateStrictTestsSetting()
		val libsFile = resolveLibsCatalogFile()
		val releaseFile = resolveReleaseCatalogFile()
		val defaultLibsFile = rootDir.gradleDir / "libs.versions.toml"
		val overridesDefaultLibs = libsFile.canonicalFile != defaultLibsFile.canonicalFile
		dependencyResolutionManagement {
			if (overridesDefaultLibs && defaultLibsFile.isFile) {
				defaultLibrariesExtensionName.set("reactorDefaultLibs")
			}
			repositories.mavenCentral()
			repositories.gradlePluginPortal()
			versionCatalogs {
				listOfNotNull(
					if (overridesDefaultLibs) ReactorConfig.CATALOG_LIBS to libsFile else null,
					releaseFile?.let { ReactorConfig.CATALOG_RELEASE to it }
				).forEach { (catalogName, catalogFile) ->
					create(catalogName) { from(objects.fileCollection().from(catalogFile)) }
				}
			}
		}
	}
}

/// Marks `isOss = true` as the module default when not explicitly overridden via `reactorModule` or `extra["isOss"]`.
internal fun Project.markDefaultOss() {
	if (!extensions.extraProperties.has("isOss")) extensions.extraProperties["isOss"] = true
	reactorModuleExtension()
}

/// Fails module configuration when `reactor.module.forbid-custom-tasks=true` and `build.gradle.kts` registers unapproved custom tasks.
internal fun Project.enforceModuleCustomTaskGuard() {
	val config = getReactorConfig()
	if (!config.boolean(ReactorConfig.KEY_MODULE_FORBID_CUSTOM_TASKS)) return
	val allowed = config.allowedCustomTasks(name) ?: return
	val declared = BuildScriptInspector.inspectBuild(projectDir).customTasks
	val forbidden = declared.filterNot { it in allowed }
	if (forbidden.isEmpty()) return
	val allowKey = "${ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX}$name"
	val suggested = (allowed + forbidden.filterNot { it.startsWith("<") }).sorted()
	val allowHint = if (suggested.isNotEmpty() && forbidden.none { it.startsWith("<") }) "$allowKey=${suggested.csv(",")} (or $allowKey=true)" else "$allowKey=true"
	fail("Forbidden custom task(s) ${forbidden.csv()} in :$name (${buildFile.name}). Remove custom task registration or allow via $allowHint.")
}

/// Shared standard module conventions applied by both `org.jbax.internal-conventions` and top-level `org.jbax.publishing-conventions`.
internal fun Project.applyStandardModuleConventions(defaultIsOss: Boolean) {
	if (defaultIsOss) markDefaultOss()
	if (extraBoolean(ReactorConfig.EXTRA_STANDARD_CONVENTIONS_APPLIED)) return
	extensions.extraProperties[ReactorConfig.EXTRA_STANDARD_CONVENTIONS_APPLIED] = true
	enforceModuleCustomTaskGuard()
	listOf(
		"org.jbax.java-conventions",
		"maven-publish",
		"signing",
		"org.jbax.shading-conventions",
		"org.jbax.static-analysis-conventions",
		"org.jbax.testing-conventions",
		"org.jbax.versioning-conventions"
	).forEach(pluginManager::apply)
	configureReactorPublishing()
	applyReactorExtensions("modules")
	registerReactorProfiles(isRoot = path == ":")
	configureModuleBinaryMetadata()
}

/// Standard module convention plugin aggregating Java, publishing, shading, static analysis, testing, versioning, extensions, and profiles.
class InternalConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = project.applyStandardModuleConventions(defaultIsOss = false)
}
