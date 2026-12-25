package org.jbax

import org.gradle.*
import org.gradle.api.*
import org.gradle.api.execution.*
import org.gradle.api.invocation.*
import org.gradle.api.logging.*
import org.gradle.api.logging.configuration.*
import org.gradle.api.provider.*
import org.gradle.api.services.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.gradle.api.tasks.testing.*
import java.io.*
import java.time.*
import java.util.concurrent.*

/// One parsed entry from `<profile>.choose`.
internal sealed class ProfileChoice {
	abstract val raw: String
	data class FilteredTests(override val raw: String) : ProfileChoice()
	data class AllTests(override val raw: String) : ProfileChoice()
	data class NamedTasks(override val raw: String, val tasks: List<String>) : ProfileChoice()
}

/// Per-module overrides declared via `<profile>.<module>.<field>` in `profiles.properties`.
internal data class ModuleProfileOverride(
	val runRaw: String? = null,
	val chooseRaw: String? = null,
	val rejectRaw: String? = null,
	val requireRaw: String? = null,
	val timeoutRaw: String? = null,
	val locked: Boolean? = null,
	val propertyOverrides: Map<String, String> = emptyMap()
)

/// Parsed profile definition from `gradle/profiles.properties` (plus optional local & CLI overrides).
internal data class ReactorProfile(
	val name: String,
	val run: List<String>,
	val choose: List<ProfileChoice>,
	val reject: List<String>,
	val require: List<String> = emptyList(),
	val timeout: Duration?,
	val propertyOverrides: Map<String, String>,
	val locked: Boolean = false,
	val moduleOverrides: Map<String, ModuleProfileOverride> = emptyMap()
) {
	fun expandedRunTasks(): List<String> = expandProfileTasks(run)
	fun hasTestChoice(): Boolean = choose.any { it is ProfileChoice.FilteredTests || it is ProfileChoice.AllTests }
	fun allowsAllTests(): Boolean = choose.isEmpty() || choose.any { it is ProfileChoice.AllTests }
	fun allowsFilteredTests(): Boolean = choose.isEmpty() || hasTestChoice()
	private fun List<String>.splitFlags(flags: Boolean): List<String> = filter { it.startsWith("--") == flags }
	fun rejectedFlags(): List<String> = reject.splitFlags(true)
	fun rejectedTaskPatterns(): List<String> = reject.splitFlags(false)
	fun requiredFlags(): List<String> = require.splitFlags(true)
	fun requiredTaskPatterns(): List<String> = require.splitFlags(false)
	fun modulePropertyOverrides(): Map<String, Map<String, String>> =
		moduleOverrides.mapValues { it.value.propertyOverrides }.filterValues { it.isNotEmpty() }

	/// Resolves this profile for `project` (applies module overrides for subprojects, leaves root unchanged).
	fun forProject(project: Project): ReactorProfile = project.moduleNameOrNull()?.let(::forModule) ?: this

	/// Resolves this profile with any `<profile>.<moduleName>.<field>` overrides applied (`+` appends lists, bare replaces, `none`/blank clears).
	fun forModule(moduleName: String): ReactorProfile {
		val ov = moduleOverrides[moduleName] ?: return this
		fun mergeList(raw: String?, base: List<String>, parser: (String) -> List<String> = ::parseProfileCsv): List<String> =
			raw?.let { mergeScopedList(listOf(it), base, parser) } ?: base
		return copy(
			run = mergeList(ov.runRaw, run, ::parseProfileRunTokens),
			choose = ov.chooseRaw?.let { mergeList(it, choose.map(ProfileChoice::raw)).map(::parseProfileChoice) } ?: choose,
			reject = mergeList(ov.rejectRaw, reject),
			require = mergeList(ov.requireRaw, require),
			timeout = if (ov.timeoutRaw != null) parseOptionalReactorDuration(ov.timeoutRaw, "$name.$moduleName.timeout") else timeout,
			propertyOverrides = if (ov.propertyOverrides.isEmpty()) propertyOverrides else propertyOverrides + ov.propertyOverrides,
			locked = ov.locked ?: locked,
			moduleOverrides = emptyMap()
		)
	}
}

internal const val PROFILE_LOCKED_PREFIX = "PROFILE_LOCKED"
internal const val DEFAULT_PROFILE_NAME = "default"

private val PROFILE_NAME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_-]*$""")
private val PROFILE_MODULE_REGEX = Regex("""^[A-Za-z0-9][A-Za-z0-9_-]*$""")
private val PROFILE_RUN_SPLIT_REGEX = Regex("""[\s,]+""")
private val PROFILE_STANDARD_KEYS = setOf("run", "choose", "reject", "require", "timeout", "lock")

private fun isProfileFieldKey(key: String): Boolean =
	key in PROFILE_STANDARD_KEYS || (key.startsWith("reactor.") && key.length > "reactor.".length)

private fun explicitlyTargetedModules(taskNames: List<String>): Set<String> =
	taskNames.mapNotNull { raw -> raw.trim().takeIf { ':' in it }?.substringBeforeLast(':')?.substringAfterLast(':')?.takeIf { it.isNotEmpty() } }.toSet()

internal fun invokedProfileNames(requestedTasks: List<String>, profileNames: Set<String>): List<String> =
	requestedTasks.map { it.substringAfterLast(':') }.filter { it in profileNames }.distinct()

private val START_PARAM_FLAG_CHECKS: Map<String, (StartParameter) -> Boolean> = mapOf(
	"--rerun-tasks" to StartParameter::isRerunTasks,
	"--dry-run" to StartParameter::isDryRun,
	"--continue" to StartParameter::isContinueOnFailure,
	"--continuous" to StartParameter::isContinuous,
	"--parallel" to StartParameter::isParallelProjectExecutionEnabled,
	"--no-parallel" to { !it.isParallelProjectExecutionEnabled },
	"--configure-on-demand" to StartParameter::isConfigureOnDemand,
	"--no-configure-on-demand" to { !it.isConfigureOnDemand },
	"--no-rebuild" to { !it.isBuildProjectDependencies },
	"--build-cache" to StartParameter::isBuildCacheEnabled,
	"--no-build-cache" to { !it.isBuildCacheEnabled },
	"--offline" to StartParameter::isOffline,
	"--refresh-dependencies" to StartParameter::isRefreshDependencies,
	"--profile" to StartParameter::isProfile,
	"--scan" to StartParameter::isBuildScan,
	"--no-scan" to StartParameter::isNoBuildScan,
	"--write-locks" to StartParameter::isWriteDependencyLocks,
	"--refresh-keys" to StartParameter::isRefreshKeys,
	"--export-keys" to StartParameter::isExportKeys,
	"--init-script" to { it.initScripts.isNotEmpty() },
	"--quiet" to { it.logLevel == LogLevel.QUIET },
	"--warn" to { it.logLevel == LogLevel.WARN },
	"--info" to { it.logLevel == LogLevel.INFO },
	"--debug" to { it.logLevel == LogLevel.DEBUG },
	"--stacktrace" to { it.showStacktrace == ShowStacktrace.ALWAYS || it.showStacktrace == ShowStacktrace.ALWAYS_FULL },
	"--full-stacktrace" to { it.showStacktrace == ShowStacktrace.ALWAYS_FULL },
	"--exclude-task" to { it.excludedTaskNames.isNotEmpty() }
)

private fun hasTaskRequestFlag(gradle: Gradle, flag: String): Boolean {
	val matchPrefix = if ('=' in flag) null else "$flag="
	return gradle.startParameter.taskRequests.any { req -> req.args.any { it == flag || (matchPrefix != null && it.startsWith(matchPrefix)) } }
}

/// Evaluates whether a CLI flag (global Gradle flag or arbitrary task option) is active for this build.
internal fun isCliFlagActive(gradle: Gradle, rawFlag: String, systemPropertyLookup: (String) -> String? = System::getProperty): Boolean {
	val flag = rawFlag.trimmedOrNull() ?: return false
	val lower = flag.lowercase()
	val sp = gradle.startParameter
	START_PARAM_FLAG_CHECKS[lower]?.let { return it(sp) }
	return when {
		lower == "--no-daemon" -> isSingleUseDaemon(gradle, systemPropertyLookup)
		lower == "--daemon" -> !isSingleUseDaemon(gradle, systemPropertyLookup)
		lower == "--configuration-cache" -> startParameterOptionBoolean(gradle, "getConfigurationCache") == true
		lower == "--no-configuration-cache" -> startParameterOptionBoolean(gradle, "getConfigurationCache") == false
		lower.startsWith("--console=") -> sp.consoleOutput.name.equals(lower.removePrefix("--console="), ignoreCase = true)
		lower.startsWith("--warning-mode=") -> sp.warningMode.name.equals(lower.removePrefix("--warning-mode="), ignoreCase = true)
		else -> hasTaskRequestFlag(gradle, flag)
	}
}

internal fun profileLockedException(detail: String): GradleException = GradleException("$PROFILE_LOCKED_PREFIX: $detail")

private val INTELLIJ_INIT_SCRIPT_MARKERS = listOf(
	"com.intellij.gradle.toolingExtension",
	"org.jetbrains.plugins.gradle",
	"JetBrains s.r.o."
)

/// True when `initScripts` includes an IntelliJ IDEA-generated `ij*.gradle` tooling init script.
internal fun hasIntellijInitScript(initScripts: Collection<File>): Boolean =
	initScripts.any { f ->
		f.name.startsWith("ij") && f.name.endsWith(".gradle") && f.isFile &&
			readPrefix(f, 4096).let { head -> INTELLIJ_INIT_SCRIPT_MARKERS.any(head::contains) }
	}

/// True when Gradle was launched from IntelliJ IDEA strictly to run or debug tests or a `main()` class.
fun isIdeRunOrTestInvocation(startParameter: StartParameter): Boolean =
	isIdeRunOrTestInvocation(startParameter.taskNames, startParameter.initScripts)

internal fun isIdeRunOrTestInvocation(taskNames: List<String>, initScripts: Collection<File>): Boolean {
	if (taskNames.isEmpty() || !hasIntellijInitScript(initScripts)) return false
	val tokens = nonOptionTaskTokens(taskNames, ::consumesTestsFlagValue)
	return tokens.isNotEmpty() && tokens.all { token ->
		val simple = token.substringAfterLast(':')
		simple.endsWith(".main()") || simple == "test" || simple == "cleanTest" || simple == "allTests" || simple.startsWith("testSuite")
	}
}

/// True when Gradle is running an IntelliJ IDEA project import/sync (`-Didea.sync.active=true` with no build/test
/// tasks requested). Build, packaging, and test tasks always return false so agents cannot abuse the flag.
internal fun isIdeSyncInvocation(taskNames: List<String>, systemPropertiesArgs: Map<String, String>, systemPropertyLookup: (String) -> String? = System::getProperty): Boolean {
	val syncFlag = systemPropertiesArgs["idea.sync.active"] ?: systemPropertyLookup("idea.sync.active")
	if (!syncFlag?.trim().equals("true", ignoreCase = true)) return false
	return taskNames.all { raw -> val simple = raw.substringAfterLast(':'); simple == "prepareKotlinBuildScriptModel" || simple.startsWith("ij") }
}

/// Resolved default profile and lock setting for a generated view or worktree clone.
internal data class ViewProfileSelection(val profile: String?, val locked: Boolean)

/// Resolves and validates `--profile` / `--lock-profile` options layered over any inherited view properties.
internal fun resolveViewProfileSettings(rootDir: File, configValues: Map<String, String>, explicitProfileRaw: String?, explicitLock: Boolean?, inheritedProps: Map<String, String>): ViewProfileSelection {
	val explicitProfile = explicitProfileRaw.trimmedOrNull()
	if (explicitProfile != null) validateProfileName(rootDir, configValues, explicitProfile)
	val resolvedProfile = explicitProfile ?: inheritedProps.trimmed(ReactorConfig.KEY_PROFILE)
	val resolvedLock = explicitLock ?: inheritedProps.optionalBoolean(ReactorConfig.KEY_PROFILE_LOCK)
	if (resolvedLock && resolvedProfile == null) fail("--lock-profile requires --profile=<name> (or an existing default profile on the view).")
	return ViewProfileSelection(resolvedProfile, resolvedLock)
}

/// Expands profile task shorthands such as `compile` into concrete Gradle task names.
internal fun expandProfileTasks(tokens: List<String>): List<String> = tokens.flatMap { if (it == "compile") listOf("compileJava", "compileTestJava") else listOf(it) }

internal fun parseProfileRunTokens(raw: String): List<String> = stripInlineComment(raw).split(PROFILE_RUN_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }

internal fun parseProfileCsv(raw: String): List<String> {
	val result = LinkedHashSet<String>()
	parseCsvList(stripInlineComment(raw)).forEach { token ->
		if (token.startsWith("!")) result.remove(token.removePrefix("!").trim())
		else result.add(token)
	}
	return result.toList()
}

internal fun parseProfileChoice(entry: String): ProfileChoice {
	val tokens = parseWhitespaceArgs(entry)
	return when {
		tokens.size == 1 && tokens[0] == "test" -> ProfileChoice.AllTests(entry)
		tokens.size == 3 && tokens[0] == "test" && tokens[1] == "--tests" && tokens[2] == "*" -> ProfileChoice.FilteredTests(entry)
		else -> ProfileChoice.NamedTasks(entry, expandProfileTasks(tokens))
	}
}

/// Configured profiles file and its sibling local overlay (`profiles.properties` and `profiles.local.properties`).
internal fun baseProfilesFiles(rootDir: File, configValues: Map<String, String>): List<File> {
	val mainFile = resolvePath(rootDir, configValues.trimmed(ReactorConfig.KEY_PROFILES_FILE) ?: ReactorConfig.DEFAULT_PROFILES_FILE)
	return listOf(mainFile, siblingLocalProfilesFile(mainFile))
}

private fun resolveBaseAndExtensionProfilesFiles(rootDir: File, configValues: Map<String, String>): Pair<List<File>, List<File>> =
	baseProfilesFiles(rootDir, configValues).filter { it.isFile } to extensionLocalSettingsFiles(rootDir, configValues, localReactorProfilesFileName)

/// Sibling overlay next to the configured profiles file (`profiles.properties` -> `profiles.local.properties`).
private fun siblingLocalProfilesFile(mainFile: File): File =
	mainFile.parentFile / if (mainFile.name.endsWith(".properties")) mainFile.name.removeSuffix(".properties") + ".local.properties" else mainFile.name + ".local"

/// Raw profile property entries loaded from disk before CLI overrides or parsing.
internal data class RawProfileLayer(
	val rawEntries: Map<String, String>,
	val primaryPath: String?,
	val declaredProfileNames: Set<String>,
	val lockedProfileNames: Set<String>,
	val lockedModulePairs: Set<Pair<String, String>>,
	val lockedReferencedKeys: Set<String> = emptySet()
)

private fun splitProfileModuleKey(key: String): Pair<String, String>? {
	val dot = key.indexOf('.')
	if (dot <= 0) return null
	val rest = key.substring(dot + 1)
	val modDot = rest.indexOf('.')
	return if (modDot > 0) key.substring(0, dot) to rest.substring(0, modDot) else null
}

internal fun readRawProfileLayer(rootDir: File, configValues: Map<String, String>): RawProfileLayer {
	val (baseFiles, extFiles) = resolveBaseAndExtensionProfilesFiles(rootDir, configValues)
	val allFiles = baseFiles + extFiles
	if (allFiles.isEmpty()) return RawProfileLayer(emptyMap(), null, emptySet(), emptySet(), emptySet())

	val rawEntries = LinkedHashMap<String, String>()
	baseFiles.forEach { file -> readPropertiesFile(file).forEach { (k, v) -> putLayeredProperty(rawEntries, k, stripInlineComment(v)) } }
	mergeExtensionSettings(extFiles, rawEntries, "profile", ::stripInlineComment)

	val resolvedEntries = resolvePropertyReferences(rawEntries, fallback = configValues, label = "profile")
	val declaredProfileNames = rawEntries.keys.mapNotNull { key -> key.indexOf('.').takeIf { it > 0 }?.let { key.substring(0, it) } }.toSet()
	val lockedProfileNames = buildSet {
		declaredProfileNames.forEach { name -> if (resolvedEntries.optionalBoolean("$name.lock")) add(name) }
		if (configValues.optionalBoolean(ReactorConfig.KEY_PROFILE_LOCK)) configValues.trimmed(ReactorConfig.KEY_PROFILE)?.let(::add)
	}
	val lockedModulePairs = buildSet {
		resolvedEntries.forEach { (key, value) ->
			if (!key.endsWith(".lock")) return@forEach
			val stem = key.removeSuffix(".lock")
			val dot = stem.indexOf('.')
			if (dot > 0 && dot < stem.lastIndex && '.' !in stem.substring(dot + 1) && parseOptionalBoolean(value, key)) {
				add(stem.substring(0, dot) to stem.substring(dot + 1))
			}
		}
	}
	val lockedRoots = rawEntries.keys.filter { key ->
		val dot = key.indexOf('.')
		dot > 0 && (key.substring(0, dot) in lockedProfileNames || splitProfileModuleKey(key) in lockedModulePairs)
	}
	val lockedReferencedKeys = transitiveReferencedKeys(lockedRoots, rawEntries)
	return RawProfileLayer(rawEntries, allFiles.first().path, declaredProfileNames, lockedProfileNames, lockedModulePairs, lockedReferencedKeys)
}

internal fun parseProfileLayer(
	layer: RawProfileLayer,
	configValues: Map<String, String>,
	projectProperties: Map<String, String> = emptyMap(),
	applyCli: Boolean = true,
	systemProperties: Map<String, String>? = null
): Map<String, ReactorProfile> {
	val primaryPath = layer.primaryPath ?: return emptyMap()
	val rawEntries = LinkedHashMap(layer.rawEntries)
	val lockedProfileNames = buildSet {
		addAll(layer.lockedProfileNames)
		if (configValues.optionalBoolean(ReactorConfig.KEY_PROFILE_LOCK)) configValues.trimmed(ReactorConfig.KEY_PROFILE)?.let(::add)
	}

	if (applyCli) {
		fun applyProfileOverride(key: String, value: String) {
			val dot = key.indexOf('.')
			if (dot <= 0) return
			val profileName = key.substring(0, dot)
			if (profileName !in layer.declaredProfileNames) return
			if (profileName in lockedProfileNames) throw profileLockedException("Profile '$profileName' is locked and cannot be overridden via CLI property '$key'.")
			if (key in layer.lockedReferencedKeys) throw profileLockedException("Property '$key' is referenced by a locked profile and cannot be overridden via CLI.")
			val modPair = splitProfileModuleKey(key)
			if (modPair != null && modPair in layer.lockedModulePairs) {
				throw profileLockedException("Profile '${modPair.first}' (module ':${modPair.second}') is locked and cannot be overridden via CLI property '$key'.")
			}
			putLayeredProperty(rawEntries, key, stripInlineComment(value))
		}
		forEachCliSystemProperty(
			systemProperties,
			{ key -> val dot = key.indexOf('.'); dot > 0 && key.substring(0, dot) in layer.declaredProfileNames },
			::applyProfileOverride
		)
		projectProperties.forEach(::applyProfileOverride)
	}

	val resolvedEntries = resolvePropertyReferences(rawEntries, fallback = configValues, label = "profile")
	val grouped = LinkedHashMap<String, MutableMap<String, String>>()
	val moduleGrouped = LinkedHashMap<String, MutableMap<String, MutableMap<String, String>>>()
	resolvedEntries.forEach { (fullKey, value) ->
		val dot = fullKey.indexOf('.')
		if (dot <= 0 || dot == fullKey.lastIndex) fail("Invalid profile property '$fullKey' in $primaryPath; expected '<profile>[.<module>].<field>=<value>'.")
		val profileName = fullKey.substring(0, dot)
		val rest = fullKey.substring(dot + 1)
		if (!PROFILE_NAME_REGEX.matches(profileName)) fail("Invalid profile name '$profileName' in '$fullKey'; expected [A-Za-z][A-Za-z0-9_-]*.")
		if (isProfileFieldKey(rest)) {
			grouped.computeIfAbsent(profileName) { LinkedHashMap() }[rest] = value
		} else {
			val subDot = rest.indexOf('.')
			val modName = if (subDot > 0) rest.substring(0, subDot) else ""
			val subField = if (subDot > 0 && subDot < rest.lastIndex) rest.substring(subDot + 1) else ""
			val validModField = PROFILE_MODULE_REGEX.matches(modName) && modName !in PROFILE_STANDARD_KEYS && modName != "reactor" && isProfileFieldKey(subField)
			if (!validModField) {
				fail("Unknown profile property '$fullKey' in $primaryPath. Expected <profile>[.<module>].{run|choose|reject|require|timeout|lock} or <profile>[.<module>].reactor.<property>.")
			}
			grouped.computeIfAbsent(profileName) { LinkedHashMap() }
			moduleGrouped.computeIfAbsent(profileName) { LinkedHashMap() }.computeIfAbsent(modName) { LinkedHashMap() }[subField] = value
		}
	}

	return grouped.mapValues { (name, fields) ->
		val modOverrides = moduleGrouped[name].orEmpty().mapValues { (mod, modFields) ->
			modFields["timeout"]?.let { parseOptionalReactorDuration(it, "$name.$mod.timeout") }
			val modLocked = modFields["lock"]?.trimmedOrNull()?.let { parseStrictBoolean(it, "$name.$mod.lock", "expected 'true' or 'false'") }
			ModuleProfileOverride(
				runRaw = modFields["run"],
				chooseRaw = modFields["choose"],
				rejectRaw = modFields["reject"],
				requireRaw = modFields["require"],
				timeoutRaw = modFields["timeout"],
				locked = modLocked,
				propertyOverrides = modFields.filterKeys { it.startsWith("reactor.") }
			)
		}
		ReactorProfile(
			name = name,
			run = fields["run"]?.let(::parseProfileRunTokens).orEmpty(),
			choose = fields["choose"]?.let(::parseProfileCsv).orEmpty().map(::parseProfileChoice),
			reject = fields["reject"]?.let(::parseProfileCsv).orEmpty(),
			require = fields["require"]?.let(::parseProfileCsv).orEmpty(),
			timeout = fields["timeout"]?.let { parseOptionalReactorDuration(it, "$name.timeout") },
			propertyOverrides = fields.filterKeys { it.startsWith("reactor.") },
			locked = parseOptionalBoolean(fields["lock"], "$name.lock"),
			moduleOverrides = modOverrides
		)
	}
}

/// Loads all profiles from `profiles.properties` (plus local overlays and `-D`/`-P` overrides). Profile entries
/// coming from `reactor.extensions.dir` folders merge in declaration order and fail when two folders disagree.
internal fun loadReactorProfiles(rootDir: File, configValues: Map<String, String> = emptyMap(), projectProperties: Map<String, String> = emptyMap(), applyCli: Boolean = true): Map<String, ReactorProfile> =
	parseProfileLayer(readRawProfileLayer(rootDir, configValues), configValues, projectProperties, applyCli)

/// Validates that `profileName` is declared in the reactor's profiles files.
internal fun validateProfileName(rootDir: File, configValues: Map<String, String>, profileName: String) {
	val profiles = loadReactorProfiles(rootDir, configValues, emptyMap(), applyCli = false)
	if (profileName !in profiles) fail("Unknown profile '$profileName'. Available profiles: ${if (profiles.isEmpty()) "(none configured)" else profiles.keys.sorted().csv()}")
}

/// Identifies the active profile from `reactor.profile` or from invoked shorthand task names.
internal fun resolveActiveProfile(profiles: Map<String, ReactorProfile>, configValues: Map<String, String>, requestedTasks: List<String>): ReactorProfile? {
	if (profiles.isEmpty()) return null
	val explicit = configValues.trimmed(ReactorConfig.KEY_PROFILE)
	val invokedNames = invokedProfileNames(requestedTasks, profiles.keys)
	if (explicit != null) {
		val profile = profiles[explicit] ?: fail("Unknown ${ReactorConfig.KEY_PROFILE} '$explicit'. Available profiles: ${profiles.keys.sorted().csv()}")
		if (invokedNames.any { it != explicit }) fail("Conflicting profiles: ${ReactorConfig.KEY_PROFILE}=$explicit cannot be combined with profile task(s) ${invokedNames.csv()}.")
		return profile
	}
	if (invokedNames.size > 1) fail("Cannot combine multiple profile tasks in one build: ${invokedNames.csv()}.")
	return invokedNames.firstOrNull()?.let { profiles[it] } ?: profiles[DEFAULT_PROFILE_NAME]
}

internal fun resolveActiveProfileForProject(project: Project): ReactorProfile? = cachedReactorBuildState(project.gradle, project.rootDir).activeProfile

/// Shared wall-clock budget tracker for an active profile with `<profile>.timeout`.
abstract class ProfileBudgetService : BuildService<ProfileBudgetService.Params> {
	interface Params : BuildServiceParameters {
		val profileName: Property<String>
		val timeoutMillis: Property<Long>
	}

	private val startedNanos = System.nanoTime()
	private val taskStarts = ConcurrentHashMap<String, Long>()
	private val taskDurationsMs = ConcurrentHashMap<String, Long>()

	fun elapsedMillis(): Long = (System.nanoTime() - startedNanos) / 1_000_000L
	fun remainingMillis(): Long = parameters.timeoutMillis.get() - elapsedMillis()
	fun recordTaskStart(taskPath: String) { taskStarts[taskPath] = System.nanoTime() }

	fun recordTaskFinish(taskPath: String) {
		val started = taskStarts.remove(taskPath) ?: return
		taskDurationsMs.merge(taskPath, (System.nanoTime() - started) / 1_000_000L) { a, b -> a + b }
	}

	fun checkBeforeTask(taskPath: String) { if (remainingMillis() <= 0L) fail(formatExceededMessage("before starting $taskPath")) }
	fun checkAfterTask(taskPath: String) { if (remainingMillis() < 0L) fail(formatExceededMessage("after finishing $taskPath")) }

	fun formatExceededMessage(context: String): String {
		val elapsed = Duration.ofMillis(elapsedMillis().coerceAtLeast(0L))
		val limit = Duration.ofMillis(parameters.timeoutMillis.get())
		val topTasks = taskDurationsMs.entries.sortedByDescending { it.value }.take(10).joinToString("\n") { (path, ms) -> "  $path = ${formatReactorDuration(Duration.ofMillis(ms))}" }
		val header = "PROFILE_TIMEOUT_EXCEEDED profile=${parameters.profileName.get()} elapsed=${formatReactorDuration(elapsed)} timeout=${formatReactorDuration(limit)} ($context)"
		return if (topTasks.isEmpty()) header else "$header\nTOP_TASKS:\n$topTasks"
	}
}

/// Shorthand task generated for each profile declared in `gradle/profiles.properties`.
abstract class ProfileTask : DefaultTask() {
	@get:Internal var profileName: String = ""
	@get:Internal var targetProjectPath: String = ""
	@get:Internal var testsOptionProvided: Boolean = false
	@get:Internal val rawTestsOptions: MutableList<String> = mutableListOf()
	@get:Internal var selectedChoice: String? = null

	@Option(option = "tests", description = "Comma-separated test patterns (e.g. FooTest,BarTest, Foo*, or * for all tests).")
	fun setTestsOption(values: List<String>) { testsOptionProvided = true; rawTestsOptions.addAll(values) }

	@Option(option = "choose", description = "Selected entry from <profile>.choose when choosing non-test tasks.")
	fun setChooseOption(value: String) { selectedChoice = value.trim() }

	internal fun parsedTestPatterns(): List<String> {
		if (!testsOptionProvided) return emptyList()
		val result = mutableListOf<String>()
		rawTestsOptions.forEach { raw ->
			if (raw.isBlank()) fail("Option --tests for profile '$profileName' requires one or more non-blank patterns (e.g. --tests FooTest,BarTest, --tests Foo*, or --tests *).")
			val parts = raw.split(',')
			if (parts.any { it.isBlank() }) fail("Invalid --tests value '$raw' for profile '$profileName': empty pattern found. Use comma-separated non-blank patterns (e.g. --tests FooTest,BarTest or --tests \"FooTest, BarTest\").")
			parts.forEach { result += it.trim() }
		}
		if (result.isEmpty()) fail("Option --tests for profile '$profileName' requires one or more non-blank patterns.")
		return result
	}

	@TaskAction
	fun finishProfile() { logger.lifecycle("Profile '{}' completed on {}", profileName, targetProjectPath) }
}

/// Registers shorthand tasks for all configured profiles and installs guard + timeout enforcement.
fun Project.registerReactorProfiles(isRoot: Boolean) {
	val state = cachedReactorBuildState(gradle, rootDir)
	val config = state.rootConfig
	val profiles = state.profiles
	if (profiles.isEmpty()) return

	val targetPath = project.path
	val effectiveProfiles = profiles.values.map { if (isRoot) it else it.forModule(name) }
	val profileTasksByName = LinkedHashMap<String, TaskProvider<ProfileTask>>()
	effectiveProfiles.forEach { profile ->
		if (profile.name == DEFAULT_PROFILE_NAME && profile.run.isEmpty() && profile.choose.isEmpty()) return@forEach
		if (tasks.findByName(profile.name) == null) {
			profileTasksByName[profile.name] = tasks.register(profile.name, ProfileTask::class.java) {
				group = "profiles"
				description = "Runs configured reactor profile '${profile.name}'."
				profileName = profile.name
				targetProjectPath = targetPath
			}
		}
	}

	afterEvaluate {
		effectiveProfiles.forEach { profile ->
			val provider = profileTasksByName[profile.name] ?: return@forEach
			val orderedSteps = mutableListOf<List<Task>>()
			profile.run.forEach { token ->
				val resolved = expandProfileTasks(listOf(token)).mapNotNull { tasks.findByName(it) }
				if (resolved.isNotEmpty()) orderedSteps += resolved
			}
			if (profile.hasTestChoice()) {
				tasks.findByName("test")?.let { testTask -> if (orderedSteps.flatten().none { it.name == "test" }) orderedSteps += listOf(testTask) }
			}
			val candidateChoiceTasks = profile.choose.filterIsInstance<ProfileChoice.NamedTasks>().flatMap { it.tasks }.distinct().mapNotNull { tasks.findByName(it) }
			if ("clean" in profile.run) {
				tasks.findByName("clean")?.let { cleanTask ->
					tasks.matching { it.name != "clean" && it.name != profile.name }.configureEach { mustRunAfter(cleanTask) }
				}
			}
			for (i in 1 until orderedSteps.size) {
				val previous = orderedSteps[i - 1]
				orderedSteps[i].forEach { current -> previous.forEach { prev -> if (current != prev) current.mustRunAfter(prev) } }
			}
			provider.configure {
				orderedSteps.flatten().forEach { dependsOn(it) }
				candidateChoiceTasks.forEach { dependsOn(it) }
			}
		}
	}

	if (!isRoot) return
	val activeProfile = state.activeProfile ?: return
	val pinnedProfile = config.profile != null
	val pinnedLock = pinnedProfile && config.profileLocked
	val effectiveLocked = activeProfile.locked || pinnedLock
	val ideSync = isIdeSyncInvocation(gradle.startParameter.taskNames, gradle.startParameter.systemPropertiesArgs)
	val ideRunOrTest = isIdeRunOrTestInvocation(gradle.startParameter)
	if (effectiveLocked && gradle.startParameter.taskNames.isEmpty() && !ideSync && (pinnedProfile || activeProfile.run.isNotEmpty() || activeProfile.choose.isNotEmpty())) {
		throw profileLockedException("Profile '${activeProfile.name}' is locked as the default profile; bare './gradlew' is not allowed. Run './gradlew :<module>:${activeProfile.name} ...'.")
	}
	val explicitMods = explicitlyTargetedModules(gradle.startParameter.taskNames)
	val effectiveTimeout = if (explicitMods.isEmpty()) activeProfile.timeout else explicitMods.mapNotNull { activeProfile.forModule(it).timeout }.maxOrNull()
	val budgetServiceProvider = if (ideSync || ideRunOrTest) null else effectiveTimeout?.let { timeout ->
		gradle.sharedServices.registerIfAbsent("reactorProfileBudget", ProfileBudgetService::class.java) {
			parameters.profileName.set(activeProfile.name)
			parameters.timeoutMillis.set(timeout.toMillis())
		}
	}
	budgetServiceProvider?.let { budget ->
		gradle.projectsEvaluated {
			allprojects.forEach { proj -> proj.configureTestTimeouts(budget) }
		}
	}

	gradle.taskGraph.whenReady {
		if (ideSync && allTasks.none { it is Test }) return@whenReady
		if (ideRunOrTest) return@whenReady
		enforceActiveProfile(activeProfile, pinnedLock, this, allTasks, budgetServiceProvider)
	}
}

private val REJECT_FLAG_HINTS = mapOf(
	"--rerun-tasks" to " Use Gradle's single-task '--rerun' option instead (e.g. ':module:test --rerun --tests FooTest').",
	"--no-daemon" to " Reuse the Gradle daemon instead of spawning a single-use JVM.",
	"--no-build-cache" to " Keep the Gradle build cache enabled; use single-task '--rerun' only when forcing a test task to re-execute.",
	"--exclude-task" to " Do not bypass task dependencies or verification gates with '-x' / '--exclude-task'."
)

private val UPSTREAM_ARTIFACT_TASK_NAMES = setOf("jar", "shadowJar", "testJar")

private fun Project.enforceFlags(flags: List<String>, requireActive: Boolean, sourceLabel: String) {
	flags.forEach { flag ->
		val active = isCliFlagActive(gradle, flag)
		if (requireActive && !active) fail("$sourceLabel requires '$flag'.")
		if (!requireActive && active) fail("$sourceLabel rejects '$flag'.${REJECT_FLAG_HINTS[flag.lowercase()].orEmpty()}")
	}
}

private fun enforceRequiredTasks(taskPatterns: List<String>, sourceLabel: String, patternSource: String, graphTasks: List<Task>) {
	taskPatterns.forEach { pattern ->
		val regex = globToRegex(pattern)
		if (graphTasks.none { regex.matches(it.name) }) fail("$sourceLabel requires a task matching '$pattern' (from $patternSource).")
	}
}

private fun Project.enforceRejectedTasks(taskPatterns: List<String>, sourceLabel: String, patternSource: String, exemptTaskName: String?, taskGraph: TaskExecutionGraph, candidateTasks: List<Task>, allGraphTasks: List<Task> = candidateTasks) {
	val rejectMatchers = taskPatterns.map { it to globToRegex(it) }
	if (rejectMatchers.isEmpty()) return
	val explicitlyRequestedTasks = gradle.startParameter.taskNames.map { it.trim() }.toSet()
	candidateTasks.forEach { task ->
		if (exemptTaskName != null && task.name == exemptTaskName) return@forEach
		val matched = rejectMatchers.firstOrNull { (_, regex) -> regex.matches(task.name) } ?: return@forEach
		val explicitlyRequested = task.path in explicitlyRequestedTasks || task.path.removePrefix(":") in explicitlyRequestedTasks || task.name in explicitlyRequestedTasks
		val isUpstreamArtifact = !explicitlyRequested && task.name in UPSTREAM_ARTIFACT_TASK_NAMES &&
			allGraphTasks.any { other -> other.project.path != task.project.path && taskGraph.getDependencies(other).contains(task) }
		if (!isUpstreamArtifact) fail("$sourceLabel rejects task '${task.path}' (matched $patternSource pattern '${matched.first}').")
	}
}

private fun applyTestPatterns(testTasks: List<Test>, patterns: List<String>, multiModuleUnqualified: Boolean) {
	testTasks.forEach { testTask ->
		patterns.forEach { testTask.filter.includeTestsMatching(it) }
		if (multiModuleUnqualified) testTask.filter.isFailOnNoMatchingTests = false
	}
}

private fun Project.enforceActiveProfile(profile: ReactorProfile, pinnedLock: Boolean, taskGraph: TaskExecutionGraph, graphTasks: List<Task>, budgetServiceProvider: Provider<ProfileBudgetService>?) {
	val label = "Profile '${profile.name}'"
	val explicitMods = explicitlyTargetedModules(gradle.startParameter.taskNames)
	val flagTargetModules = explicitMods.ifEmpty { graphTasks.mapNotNull { it.project.moduleNameOrNull() }.toSet() }
	val flagTargets = if (flagTargetModules.isEmpty()) listOf(null) else flagTargetModules.map { it.takeIf { mod -> mod in profile.moduleOverrides } }.distinct()
	flagTargets.forEach { mod ->
		val effective = if (mod != null) profile.forModule(mod) else profile
		val modLabel = if (mod != null) "$label (module ':$mod')" else label
		enforceFlags(effective.rejectedFlags(), requireActive = false, sourceLabel = modLabel)
		enforceFlags(effective.requiredFlags(), requireActive = true, sourceLabel = modLabel)
	}

	graphTasks.groupBy { it.project }.forEach { (proj, projTasks) ->
		val mod = proj.moduleNameOrNull()
		val rejectSrc = if (mod != null && profile.moduleOverrides[mod]?.rejectRaw != null) "${profile.name}.$mod.reject" else "${profile.name}.reject"
		enforceRejectedTasks(profile.forProject(proj).rejectedTaskPatterns(), label, rejectSrc, profile.name, taskGraph, projTasks, graphTasks)
	}

	if (flagTargetModules.isEmpty() || flagTargetModules.any { profile.moduleOverrides[it]?.requireRaw == null }) {
		enforceRequiredTasks(profile.requiredTaskPatterns(), label, "${profile.name}.require", graphTasks)
	}
	flagTargetModules.filter { profile.moduleOverrides[it]?.requireRaw != null }.forEach { mod ->
		enforceRequiredTasks(profile.forModule(mod).requiredTaskPatterns(), "$label (module ':$mod')", "${profile.name}.$mod.require", graphTasks.filter { it.project.name == mod })
	}

	val invokedProfileTasks = graphTasks.filterIsInstance<ProfileTask>().filter { it.profileName == profile.name }
	val multiModuleUnqualified = invokedProfileTasks.count { it.project.moduleNameOrNull() != null } > 1 && gradle.startParameter.taskNames.none { it.contains(':') }

	if (invokedProfileTasks.isNotEmpty()) {
		if (invokedProfileTasks.none { it.project.moduleNameOrNull()?.let { mod -> profile.moduleOverrides[mod]?.chooseRaw } != null }) {
			applyInvokedProfileChoices(profile, invokedProfileTasks, graphTasks, multiModuleUnqualified)
		} else {
			invokedProfileTasks.groupBy { it.project }.forEach { (proj, projProfileTasks) ->
				applyInvokedProfileChoices(profile.forProject(proj), projProfileTasks, graphTasks.filter { it.project == proj }, multiModuleUnqualified = false)
			}
		}
	} else {
		graphTasks.filterIsInstance<Test>().groupBy { it.project }.forEach { (proj, projTests) ->
			val effective = profile.forProject(proj)
			enforceDirectTestRules(effective, effective.locked || pinnedLock, projTests)
		}
	}
	budgetServiceProvider?.let { attachBudgetHooks(it, graphTasks) }
}

private fun applyInvokedProfileChoices(profile: ReactorProfile, invokedProfileTasks: List<ProfileTask>, graphTasks: List<Task>, multiModuleUnqualified: Boolean) {
	val testTasksInGraph = graphTasks.filterIsInstance<Test>()
	val anyTestsFlag = invokedProfileTasks.any { it.testsOptionProvided }
	val anyChooseFlag = invokedProfileTasks.any { !it.selectedChoice.isNullOrBlank() }

	if (profile.choose.isEmpty()) {
		if (anyTestsFlag) {
			val patterns = invokedProfileTasks.first { it.testsOptionProvided }.parsedTestPatterns()
			if (patterns != listOf("*")) applyTestPatterns(testTasksInGraph, patterns, multiModuleUnqualified)
		}
		return
	}

	val allowedChoicesText = profile.choose.map { it.raw }.csv()
	if (profile.hasTestChoice()) {
		if (!anyTestsFlag && !anyChooseFlag) fail("Profile '${profile.name}' requires selecting a choice from ${profile.name}.choose ($allowedChoicesText). Pass --tests <pattern[,pattern]> (e.g. --tests FooTest,BarTest, --tests Foo*, or --tests *).")
		if (anyTestsFlag) {
			val patterns = invokedProfileTasks.first { it.testsOptionProvided }.parsedTestPatterns()
			if (patterns == listOf("*")) {
				if (!profile.allowsAllTests()) fail("Profile '${profile.name}' does not allow '--tests *' (all tests). Allowed choices: $allowedChoicesText.")
			} else {
				if (!profile.allowsFilteredTests()) fail("Profile '${profile.name}' does not allow filtered '--tests'. Allowed choices: $allowedChoicesText.")
				applyTestPatterns(testTasksInGraph, patterns, multiModuleUnqualified)
			}
		}
	}

	val nonTestChoices = profile.choose.filterIsInstance<ProfileChoice.NamedTasks>()
	if (nonTestChoices.isEmpty() || anyTestsFlag) return
	val chosen = invokedProfileTasks.firstNotNullOfOrNull { it.selectedChoice }
	if (chosen.isNullOrBlank()) fail("Profile '${profile.name}' requires selecting one choice from ${profile.name}.choose: $allowedChoicesText. Pass --choose=<entry>.")
	val matched = nonTestChoices.firstOrNull { it.raw == chosen } ?: fail("Invalid --choose '$chosen' for profile '${profile.name}'. Allowed choices: ${nonTestChoices.map { it.raw }.csv()}.")
	val allowedNames = matched.tasks.toSet()
	val allChoiceTaskNames = nonTestChoices.flatMap { it.tasks }.toSet()
	graphTasks.forEach { task -> if (task.name in allChoiceTaskNames && task.name !in allowedNames) task.enabled = false }
}

private fun enforceDirectTestRules(profile: ReactorProfile, locked: Boolean, directTests: List<Test>) {
	if (directTests.isEmpty() || !profile.hasTestChoice()) return
	if (locked) {
		val hint = if (profile.allowsAllTests()) "<pattern|*>" else "<pattern>"
		throw profileLockedException("Profile '${profile.name}' is locked and requires running tests through the '${profile.name}' profile task (e.g. './gradlew :<module>:${profile.name} --tests $hint'). Direct test task(s) rejected: ${directTests.map { it.path }.csv()}.")
	}
	if (profile.allowsAllTests()) return
	val unfilteredTests = directTests.filter { t ->
		commandLineTestIncludePatterns(t.filter).isEmpty() && t.filter.includePatterns.isEmpty()
	}
	if (unfilteredTests.isNotEmpty()) fail("Profile '${profile.name}' requires filtered tests (${profile.name}.choose=${profile.choose.map { it.raw }.csv()}); unfiltered test task(s) rejected: ${unfilteredTests.map { it.path }.csv()}.")
}

private fun Project.configureTestTimeouts(budgetServiceProvider: Provider<ProfileBudgetService>) {
	tasks.withType(Test::class.java).configureEach {
		val existingTimeout = timeout.orNull
		usesService(budgetServiceProvider)
		timeout.set(budgetServiceProvider.map { service ->
			val remainingDuration = Duration.ofMillis(service.remainingMillis().coerceAtLeast(1000L))
			if (existingTimeout == null || remainingDuration < existingTimeout) remainingDuration else existingTimeout
		})
	}
}

private fun attachBudgetHooks(budgetServiceProvider: Provider<ProfileBudgetService>, graphTasks: List<Task>) {
	graphTasks.forEach { task ->
		val taskPath = task.path
		task.usesService(budgetServiceProvider)
		task.doFirst {
			val service = budgetServiceProvider.get()
			service.checkBeforeTask(taskPath)
			service.recordTaskStart(taskPath)
		}
		task.doLast {
			val service = budgetServiceProvider.get()
			service.recordTaskFinish(taskPath)
			service.checkAfterTask(taskPath)
		}
	}
}
