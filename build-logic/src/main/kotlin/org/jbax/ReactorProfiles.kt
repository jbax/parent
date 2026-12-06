package org.jbax

import org.gradle.api.*
import org.gradle.api.execution.*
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

/// Parsed profile definition from `gradle/profiles.properties` (plus optional local & CLI overrides).
internal data class ReactorProfile(
	val name: String,
	val run: List<String>,
	val choose: List<ProfileChoice>,
	val reject: List<String>,
	val timeout: Duration?,
	val propertyOverrides: Map<String, String>,
	val locked: Boolean = false
) {
	fun expandedRunTasks(): List<String> = expandProfileTasks(run)

	fun hasTestChoice(): Boolean = choose.any { it is ProfileChoice.FilteredTests || it is ProfileChoice.AllTests }

	fun allowsAllTests(): Boolean = choose.isEmpty() || choose.any { it is ProfileChoice.AllTests }

	fun allowsFilteredTests(): Boolean = choose.isEmpty() || choose.any { it is ProfileChoice.FilteredTests || it is ProfileChoice.AllTests }

	fun rejectsRerunTasks(): Boolean = reject.any { it.equals("--rerun-tasks", ignoreCase = true) }

	fun rejectedTaskPatterns(): List<String> = reject.filterNot { it.startsWith("--") }
}

internal const val PROFILE_LOCKED_PREFIX = "PROFILE_LOCKED"

private val PROFILE_NAME_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_-]*$""")
private val PROFILE_STANDARD_KEYS = setOf("run", "choose", "reject", "timeout", "lock")

internal fun profileLockedException(detail: String): GradleException =
	GradleException("$PROFILE_LOCKED_PREFIX: $detail")

internal fun parseOptionalBoolean(raw: String?, source: String): Boolean =
	raw?.trim()?.takeIf { it.isNotEmpty() }?.let { parseStrictBoolean(it, source, "expected true or false") } ?: false

/// True when Gradle is running an IntelliJ IDEA project import/sync (`-Didea.sync.active=true` with no build/test
/// tasks requested). Build, packaging, and test tasks always return false so agents cannot abuse the flag.
internal fun isIdeSyncInvocation(
	taskNames: List<String>,
	systemPropertiesArgs: Map<String, String>,
	systemPropertyLookup: (String) -> String? = System::getProperty
): Boolean {
	val syncFlag = systemPropertiesArgs["idea.sync.active"] ?: systemPropertyLookup("idea.sync.active")
	if (!syncFlag?.trim().equals("true", ignoreCase = true)) return false
	return taskNames.all { raw ->
		val simple = raw.substringAfterLast(':')
		simple == "prepareKotlinBuildScriptModel" || simple.startsWith("ij")
	}
}

/// Resolved default profile and lock setting for a generated view or worktree clone.
internal data class ViewProfileSelection(val profile: String?, val locked: Boolean)

/// Resolves and validates `--profile` / `--lock-profile` options layered over any inherited view properties.
internal fun resolveViewProfileSettings(
	rootDir: File,
	configValues: Map<String, String>,
	explicitProfileRaw: String?,
	explicitLock: Boolean?,
	inheritedProps: Map<String, String>
): ViewProfileSelection {
	val explicitProfile = explicitProfileRaw?.trim()?.takeIf { it.isNotEmpty() }
	if (explicitProfile != null) validateProfileName(rootDir, configValues, explicitProfile)
	val resolvedProfile = explicitProfile
		?: inheritedProps[ReactorConfig.KEY_PROFILE]?.trim()?.takeIf { it.isNotEmpty() }
	val inheritedLock = parseOptionalBoolean(inheritedProps[ReactorConfig.KEY_PROFILE_LOCK], ReactorConfig.KEY_PROFILE_LOCK)
	val resolvedLock = explicitLock ?: inheritedLock
	if (resolvedLock && resolvedProfile == null) {
		throw GradleException("--lock-profile requires --profile=<name> (or an existing default profile on the view).")
	}
	return ViewProfileSelection(resolvedProfile, resolvedLock)
}

/// Expands profile task shorthands such as `compile` into concrete Gradle task names.
internal fun expandProfileTasks(tokens: List<String>): List<String> =
	tokens.flatMap { token ->
		when (token) {
			"compile" -> listOf("compileJava", "compileTestJava")
			else -> listOf(token)
		}
	}

/// Strips inline `# comment` suffixes from a property value while keeping values before whitespace+`#`.
internal fun stripInlineComment(raw: String): String {
	val trimmed = raw.trim()
	if (trimmed.startsWith("#")) return ""
	for (i in 1 until trimmed.length) {
		if (trimmed[i] == '#' && trimmed[i - 1].isWhitespace()) {
			return trimmed.substring(0, i).trimEnd()
		}
	}
	return trimmed
}

internal fun parseProfileRunTokens(raw: String): List<String> =
	stripInlineComment(raw).split(Regex("""[\s,]+""")).map { it.trim() }.filter { it.isNotEmpty() }

internal fun parseProfileCsv(raw: String): List<String> =
	stripInlineComment(raw).split(',').map { it.trim() }.filter { it.isNotEmpty() }

internal fun parseProfileChoice(entry: String): ProfileChoice {
	val tokens = entry.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
	return when {
		tokens.size == 1 && tokens[0] == "test" -> ProfileChoice.AllTests(entry)
		tokens.size == 3 && tokens[0] == "test" && tokens[1] == "--tests" && tokens[2] == "*" -> ProfileChoice.FilteredTests(entry)
		else -> ProfileChoice.NamedTasks(entry, expandProfileTasks(tokens))
	}
}

/// Converts a simple `*` glob pattern into a compiled [Regex].
internal fun globToRegex(glob: String): Regex {
	val sb = StringBuilder("^")
	glob.forEach { ch ->
		when (ch) {
			'*' -> sb.append(".*")
			'?' -> sb.append('.')
			'.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> sb.append('\\').append(ch)
			else -> sb.append(ch)
		}
	}
	sb.append('$')
	return Regex(sb.toString())
}

/// Resolves the configured profiles file, its sibling local overlay, and any `profiles.local.properties`
/// carried by `reactor.extensions.dir` folders (in declaration order, so later folders win).
internal fun resolveProfilesFiles(rootDir: File, configValues: Map<String, String>): List<File> {
	val configured = configValues[ReactorConfig.KEY_PROFILES_FILE]?.trim()
		?.takeIf { it.isNotEmpty() } ?: ReactorConfig.DEFAULT_PROFILES_FILE
	val mainFile = resolvePath(rootDir, configured)
	val files = listOf(mainFile, siblingLocalProfilesFile(mainFile)) +
		extensionLocalSettingsFiles(rootDir, configValues, localReactorProfilesFileName)
	return files.filter { it.isFile }
}

/// Sibling overlay next to the configured profiles file (`profiles.properties` -> `profiles.local.properties`).
private fun siblingLocalProfilesFile(mainFile: File): File = if (mainFile.name.endsWith(".properties")) {
	File(mainFile.parentFile, mainFile.name.removeSuffix(".properties") + ".local.properties")
} else {
	File(mainFile.parentFile, mainFile.name + ".local")
}

/// Loads all profiles from `profiles.properties` (plus local overlays and `-D`/`-P` overrides). Profile entries
/// coming from `reactor.extensions.dir` folders merge in declaration order and fail when two folders disagree.
internal fun loadReactorProfiles(
	rootDir: File,
	configValues: Map<String, String>,
	projectProperties: Map<String, String>,
	applyCli: Boolean = true
): Map<String, ReactorProfile> {
	val files = resolveProfilesFiles(rootDir, configValues)
	if (files.isEmpty()) return emptyMap()

	val extensionFiles = extensionLocalSettingsFiles(rootDir, configValues, localReactorProfilesFileName)
		.map { it.canonicalFile }
		.toSet()
	val extensionDeclared = LinkedHashMap<String, Pair<String, File>>()
	val rawEntries = LinkedHashMap<String, String>()
	files.forEach { file ->
		readPropertiesFile(file).forEach { (k, v) ->
			val stripped = stripInlineComment(v)
			if (file.canonicalFile in extensionFiles) {
				val previous = extensionDeclared[k]
				if (previous != null && previous.first.trim() != stripped.trim()) {
					throw GradleException(
						"Conflicting profile property '$k' in reactor.extensions.dir: '${previous.second.path}' " +
							"sets '${previous.first}' but '${file.path}' sets '$stripped'. " +
							"Keep one declaration across extension folders, or pass -P$k=<value> to override it for this run."
					)
				}
				extensionDeclared[k] = stripped to file
			}
			rawEntries[k] = stripped
		}
	}
	val declaredProfileNames = rawEntries.keys.mapNotNull { key ->
		val dot = key.indexOf('.')
		if (dot > 0) key.substring(0, dot) else null
	}.toSet()
	val lockedProfileNames = buildSet {
		declaredProfileNames.forEach { name ->
			if (parseOptionalBoolean(rawEntries["$name.lock"], "$name.lock")) add(name)
		}
		if (parseOptionalBoolean(configValues[ReactorConfig.KEY_PROFILE_LOCK], ReactorConfig.KEY_PROFILE_LOCK)) {
			configValues[ReactorConfig.KEY_PROFILE]?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
		}
	}

	if (applyCli) {
		fun applyProfileOverride(key: String, value: String) {
			val dot = key.indexOf('.')
			if (dot > 0) {
				val profileName = key.substring(0, dot)
				if (profileName in declaredProfileNames) {
					if (profileName in lockedProfileNames) {
						throw profileLockedException("Profile '$profileName' is locked and cannot be overridden via CLI property '$key'.")
					}
					rawEntries[key] = stripInlineComment(value)
				}
			}
		}
		System.getProperties().stringPropertyNames().forEach { key -> applyProfileOverride(key, System.getProperty(key)) }
		projectProperties.forEach(::applyProfileOverride)
	}

	val grouped = LinkedHashMap<String, MutableMap<String, String>>()
	rawEntries.forEach { (fullKey, value) ->
		val dot = fullKey.indexOf('.')
		if (dot <= 0 || dot == fullKey.lastIndex) {
			throw GradleException("Invalid profile property '$fullKey' in ${files.first().path}; expected '<profile>.<field>=<value>'.")
		}
		val profileName = fullKey.substring(0, dot)
		val field = fullKey.substring(dot + 1)
		if (!PROFILE_NAME_REGEX.matches(profileName)) {
			throw GradleException("Invalid profile name '$profileName' in '$fullKey'; expected [A-Za-z][A-Za-z0-9_-]*.")
		}
		if (field !in PROFILE_STANDARD_KEYS && !field.startsWith("reactor.")) {
			throw GradleException("Unknown profile property '$fullKey' in ${files.first().path}. Expected <profile>.{run|choose|reject|timeout|lock} or <profile>.reactor.<property>.")
		}
		grouped.computeIfAbsent(profileName) { LinkedHashMap() }[field] = value
	}

	val profiles = LinkedHashMap<String, ReactorProfile>()
	grouped.forEach { (name, fields) ->
		val run = fields["run"]?.let(::parseProfileRunTokens).orEmpty()
		val choose = fields["choose"]?.let(::parseProfileCsv).orEmpty().map(::parseProfileChoice)
		val reject = fields["reject"]?.let(::parseProfileCsv).orEmpty()
		val timeout = fields["timeout"]?.trim()?.takeIf { it.isNotEmpty() }
			?.let { parseReactorDuration(it, "$name.timeout") }
		val locked = parseOptionalBoolean(fields["lock"], "$name.lock")
		val overrides = LinkedHashMap<String, String>()
		fields.forEach { (k, v) -> if (k.startsWith("reactor.")) overrides[k] = v }
		profiles[name] = ReactorProfile(name, run, choose, reject, timeout, overrides, locked)
	}
	return profiles
}

/// Validates that `profileName` is declared in the reactor's profiles files.
internal fun validateProfileName(rootDir: File, configValues: Map<String, String>, profileName: String) {
	val profiles = loadReactorProfiles(rootDir, configValues, emptyMap(), applyCli = false)
	if (profileName !in profiles) {
		val available = if (profiles.isEmpty()) "(none configured)" else profiles.keys.sorted().joinToString(", ")
		throw GradleException("Unknown profile '$profileName'. Available profiles: $available")
	}
}

/// Identifies the active profile from `reactor.profile` or from invoked shorthand task names.
internal fun resolveActiveProfile(
	profiles: Map<String, ReactorProfile>,
	configValues: Map<String, String>,
	requestedTasks: List<String>
): ReactorProfile? {
	if (profiles.isEmpty()) return null
	val explicit = configValues[ReactorConfig.KEY_PROFILE]?.trim().orEmpty()
	val invokedProfileNames = requestedTasks
		.map { it.substringAfterLast(':') }
		.filter { it in profiles }
		.distinct()

	if (explicit.isNotEmpty()) {
		val profile = profiles[explicit]
			?: throw GradleException(
				"Unknown ${ReactorConfig.KEY_PROFILE} '$explicit'. Available profiles: ${profiles.keys.sorted().joinToString(", ")}"
			)
		if (invokedProfileNames.isNotEmpty() && invokedProfileNames.any { it != explicit }) {
			throw GradleException(
				"Conflicting profiles: ${ReactorConfig.KEY_PROFILE}=$explicit cannot be combined with profile task(s) ${invokedProfileNames.joinToString(", ")}."
			)
		}
		return profile
	}
	if (invokedProfileNames.size > 1) {
		throw GradleException(
			"Cannot combine multiple profile tasks in one build: ${invokedProfileNames.joinToString(", ")}."
		)
	}
	return invokedProfileNames.firstOrNull()?.let { profiles[it] }
}

internal fun resolveActiveProfileForProject(project: Project): ReactorProfile? {
	val config = project.getReactorConfig()
	val profiles = loadReactorProfiles(project.rootDir, config.allValues(), project.gradle.startParameter.projectProperties)
	return resolveActiveProfile(profiles, config.allValues(), project.gradle.startParameter.taskNames)
}

/// Shared wall-clock budget tracker for an active profile with `<profile>.timeout`.
abstract class ProfileBudgetService : BuildService<ProfileBudgetService.Params> {
	interface Params : BuildServiceParameters {
		val profileName: Property<String>
		val timeoutMillis: Property<Long>
		val startNanos: Property<Long>
	}

	private val taskStarts = ConcurrentHashMap<String, Long>()
	private val taskDurationsMs = ConcurrentHashMap<String, Long>()

	fun elapsedMillis(): Long = (System.nanoTime() - parameters.startNanos.get()) / 1_000_000L

	fun remainingMillis(): Long = parameters.timeoutMillis.get() - elapsedMillis()

	fun recordTaskStart(taskPath: String) {
		taskStarts[taskPath] = System.nanoTime()
	}

	fun recordTaskFinish(taskPath: String) {
		val started = taskStarts.remove(taskPath) ?: return
		val elapsed = (System.nanoTime() - started) / 1_000_000L
		taskDurationsMs.merge(taskPath, elapsed) { a, b -> a + b }
	}

	fun checkBeforeTask(taskPath: String) {
		val remaining = remainingMillis()
		if (remaining <= 0L) {
			throw GradleException(formatExceededMessage("before starting $taskPath"))
		}
	}

	fun checkAfterTask(taskPath: String) {
		if (remainingMillis() < 0L) {
			throw GradleException(formatExceededMessage("after finishing $taskPath"))
		}
	}

	fun formatExceededMessage(context: String): String {
		val profile = parameters.profileName.get()
		val elapsed = Duration.ofMillis(elapsedMillis().coerceAtLeast(0L))
		val limit = Duration.ofMillis(parameters.timeoutMillis.get())
		val topTasks = taskDurationsMs.entries
			.sortedByDescending { it.value }
			.take(10)
			.joinToString("\n") { (path, ms) -> "  $path = ${formatReactorDuration(Duration.ofMillis(ms))}" }
		val sb = StringBuilder()
		sb.append("PROFILE_TIMEOUT_EXCEEDED profile=").append(profile)
			.append(" elapsed=").append(formatReactorDuration(elapsed))
			.append(" timeout=").append(formatReactorDuration(limit))
			.append(" (").append(context).append(")")
		if (topTasks.isNotEmpty()) {
			sb.append("\nTOP_TASKS:\n").append(topTasks)
		}
		return sb.toString()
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
	fun setTestsOption(values: List<String>) {
		testsOptionProvided = true
		rawTestsOptions.addAll(values)
	}

	@Option(option = "choose", description = "Selected entry from <profile>.choose when choosing non-test tasks.")
	fun setChooseOption(value: String) {
		selectedChoice = value.trim()
	}

	internal fun parsedTestPatterns(): List<String> {
		if (!testsOptionProvided) return emptyList()
		val result = mutableListOf<String>()
		rawTestsOptions.forEach { raw ->
			if (raw.isBlank()) {
				throw GradleException(
					"Option --tests for profile '$profileName' requires one or more non-blank patterns " +
						"(e.g. --tests FooTest,BarTest, --tests Foo*, or --tests *)."
				)
			}
			val parts = raw.split(',')
			if (parts.any { it.isBlank() }) {
				throw GradleException(
					"Invalid --tests value '$raw' for profile '$profileName': empty pattern found. " +
						"Use comma-separated non-blank patterns (e.g. --tests FooTest,BarTest or --tests \"FooTest, BarTest\")."
				)
			}
			parts.forEach { result += it.trim() }
		}
		if (result.isEmpty()) {
			throw GradleException(
				"Option --tests for profile '$profileName' requires one or more non-blank patterns."
			)
		}
		return result
	}

	@TaskAction
	fun finishProfile() {
		logger.lifecycle("Profile '{}' completed on {}", profileName, targetProjectPath)
	}
}

/// Registers shorthand tasks for all configured profiles and installs guard + timeout enforcement.
fun Project.registerReactorProfiles(isRoot: Boolean) {
	val buildStartNanos = if (rootProject.extensions.extraProperties.has("reactorBuildStartNanos")) {
		rootProject.extensions.extraProperties.get("reactorBuildStartNanos") as Long
	} else {
		val now = System.nanoTime()
		rootProject.extensions.extraProperties.set("reactorBuildStartNanos", now)
		now
	}

	val config = getReactorConfig()
	val profiles = loadReactorProfiles(rootDir, config.allValues(), gradle.startParameter.projectProperties)
	if (profiles.isEmpty()) return

	val targetPath = project.path
	val profileTasksByName = LinkedHashMap<String, TaskProvider<ProfileTask>>()
	profiles.values.forEach { profile ->
		if (tasks.findByName(profile.name) == null) {
			val provider = tasks.register(profile.name, ProfileTask::class.java) {
				group = "profiles"
				description = "Runs configured reactor profile '${profile.name}'."
				profileName = profile.name
				targetProjectPath = targetPath
			}
			profileTasksByName[profile.name] = provider
		}
	}

	afterEvaluate {
		profiles.values.forEach { profile ->
			val provider = profileTasksByName[profile.name] ?: return@forEach
			val orderedSteps = mutableListOf<List<Task>>()
			profile.run.forEach { token ->
				val resolved = expandProfileTasks(listOf(token)).mapNotNull { tasks.findByName(it) }
				if (resolved.isNotEmpty()) orderedSteps += resolved
			}
			if (profile.hasTestChoice()) {
				tasks.findByName("test")?.let { testTask ->
					if (orderedSteps.flatten().none { it.name == "test" }) {
						orderedSteps += listOf(testTask)
					}
				}
			}
			val nonTestChoices = profile.choose.filterIsInstance<ProfileChoice.NamedTasks>()
			val candidateChoiceTasks = nonTestChoices.flatMap { it.tasks }.distinct().mapNotNull { tasks.findByName(it) }

			val hasClean = profile.run.any { it == "clean" }
			val cleanTask = if (hasClean) tasks.findByName("clean") else null
			if (cleanTask != null) {
				tasks.matching { it.name != "clean" && it.name != profile.name }.configureEach {
					mustRunAfter(cleanTask)
				}
			}

			val stepTasks = orderedSteps.flatten()
			for (i in 1 until orderedSteps.size) {
				val previous = orderedSteps[i - 1]
				orderedSteps[i].forEach { current ->
					previous.forEach { prev ->
						if (current != prev) current.mustRunAfter(prev)
					}
				}
			}

			provider.configure {
				stepTasks.forEach { dependsOn(it) }
				candidateChoiceTasks.forEach { dependsOn(it) }
			}
		}
	}

	if (!isRoot) return

	val activeProfile = resolveActiveProfile(profiles, config.allValues(), gradle.startParameter.taskNames) ?: return
	val effectiveLocked = activeProfile.locked || parseOptionalBoolean(config.rawValue(ReactorConfig.KEY_PROFILE_LOCK), ReactorConfig.KEY_PROFILE_LOCK)
	val ideSync = isIdeSyncInvocation(gradle.startParameter.taskNames, gradle.startParameter.systemPropertiesArgs)
	if (effectiveLocked && gradle.startParameter.taskNames.isEmpty() && !ideSync) {
		throw profileLockedException(
			"Profile '${activeProfile.name}' is locked as the default profile; bare './gradlew' is not allowed. " +
				"Run './gradlew :<module>:${activeProfile.name} ...'."
		)
	}

	val budgetServiceProvider = if (ideSync) null else activeProfile.timeout?.let { timeout ->
		gradle.sharedServices.registerIfAbsent("reactorProfileBudget", ProfileBudgetService::class.java) {
			parameters.profileName.set(activeProfile.name)
			parameters.timeoutMillis.set(timeout.toMillis())
			parameters.startNanos.set(buildStartNanos)
		}
	}

	gradle.taskGraph.whenReady {
		if (ideSync && allTasks.none { it is Test }) return@whenReady
		enforceActiveProfile(activeProfile, effectiveLocked, this, allTasks, budgetServiceProvider)
	}
}

private fun applyTestPatterns(testTasks: List<Test>, patterns: List<String>, multiModuleUnqualified: Boolean) {
	testTasks.forEach { testTask ->
		patterns.forEach { pattern -> testTask.filter.includeTestsMatching(pattern) }
		if (multiModuleUnqualified) testTask.filter.isFailOnNoMatchingTests = false
	}
}

private val UPSTREAM_ARTIFACT_TASK_NAMES = setOf("jar", "shadowJar", "testJar")

private fun Project.enforceActiveProfile(
	profile: ReactorProfile,
	locked: Boolean,
	taskGraph: TaskExecutionGraph,
	graphTasks: List<Task>,
	budgetServiceProvider: Provider<ProfileBudgetService>?
) {
	if (profile.rejectsRerunTasks() && gradle.startParameter.isRerunTasks) {
		throw GradleException(
			"Profile '${profile.name}' rejects '--rerun-tasks'. Use Gradle's single-task '--rerun' option instead (e.g. ':module:test --rerun --tests FooTest')."
		)
	}

	val explicitlyRequestedTasks = gradle.startParameter.taskNames.map { it.trim() }.toSet()
	val rejectMatchers = profile.rejectedTaskPatterns().map { it to globToRegex(it) }
	if (rejectMatchers.isNotEmpty()) {
		graphTasks.forEach { task ->
			if (task.name == profile.name) return@forEach
			val matched = rejectMatchers.firstOrNull { (_, regex) -> regex.matches(task.name) }
			if (matched != null) {
				val explicitlyRequested = task.path in explicitlyRequestedTasks ||
					task.path.removePrefix(":") in explicitlyRequestedTasks ||
					task.name in explicitlyRequestedTasks
				val isUpstreamCrossProjectArtifact = !explicitlyRequested &&
					task.name in UPSTREAM_ARTIFACT_TASK_NAMES &&
					graphTasks.any { other ->
						other.project.path != task.project.path && taskGraph.getDependencies(other).contains(task)
					}
				if (!isUpstreamCrossProjectArtifact) {
					throw GradleException(
						"Profile '${profile.name}' rejects task '${task.path}' (matched ${profile.name}.reject pattern '${matched.first}')."
					)
				}
			}
		}
	}

	val invokedProfileTasks = graphTasks.filterIsInstance<ProfileTask>().filter { it.profileName == profile.name }
	val multiModuleUnqualified = invokedProfileTasks.count { it.project.path != ":" } > 1 &&
		gradle.startParameter.taskNames.none { it.contains(':') }

	if (invokedProfileTasks.isNotEmpty()) {
		val testTasksInGraph = graphTasks.filterIsInstance<Test>()
		if (profile.choose.isNotEmpty()) {
			val anyTestsFlag = invokedProfileTasks.any { it.testsOptionProvided }
			val anyChooseFlag = invokedProfileTasks.any { !it.selectedChoice.isNullOrBlank() }

			if (profile.hasTestChoice()) {
				if (!anyTestsFlag && !anyChooseFlag) {
					throw GradleException(
						"Profile '${profile.name}' requires selecting a choice from ${profile.name}.choose (${profile.choose.joinToString(", ") { it.raw }}). " +
							"Pass --tests <pattern[,pattern]> (e.g. --tests FooTest,BarTest, --tests Foo*, or --tests *)."
					)
				}
				if (anyTestsFlag) {
					val patterns = invokedProfileTasks.first { it.testsOptionProvided }.parsedTestPatterns()
					val isAllWildcard = patterns.size == 1 && patterns[0] == "*"
					if (isAllWildcard) {
						if (!profile.allowsAllTests()) {
							throw GradleException(
								"Profile '${profile.name}' does not allow '--tests *' (all tests). Allowed choices: ${profile.choose.joinToString(", ") { it.raw }}."
							)
						}
					} else {
						if (!profile.allowsFilteredTests()) {
							throw GradleException(
								"Profile '${profile.name}' does not allow filtered '--tests'. Allowed choices: ${profile.choose.joinToString(", ") { it.raw }}."
							)
						}
						applyTestPatterns(testTasksInGraph, patterns, multiModuleUnqualified)
					}
				}
			}

			val nonTestChoices = profile.choose.filterIsInstance<ProfileChoice.NamedTasks>()
			if (nonTestChoices.isNotEmpty()) {
				val chosen = invokedProfileTasks.firstNotNullOfOrNull { it.selectedChoice }
				if (!anyTestsFlag) {
					if (chosen.isNullOrBlank()) {
						throw GradleException(
							"Profile '${profile.name}' requires selecting one choice from ${profile.name}.choose: ${profile.choose.joinToString(", ") { it.raw }}. Pass --choose=<entry>."
						)
					}
					val matched = nonTestChoices.firstOrNull { it.raw == chosen }
						?: throw GradleException(
							"Invalid --choose '$chosen' for profile '${profile.name}'. Allowed choices: ${nonTestChoices.joinToString(", ") { it.raw }}."
						)
					val allowedNames = matched.tasks.toSet()
					val allChoiceTaskNames = nonTestChoices.flatMap { it.tasks }.toSet()
					graphTasks.forEach { t ->
						if (t.name in allChoiceTaskNames && t.name !in allowedNames) {
							t.enabled = false
						}
					}
				}
			}
		} else {
			val anyTestsFlag = invokedProfileTasks.any { it.testsOptionProvided }
			if (anyTestsFlag) {
				val patterns = invokedProfileTasks.first { it.testsOptionProvided }.parsedTestPatterns()
				if (!(patterns.size == 1 && patterns[0] == "*")) {
					applyTestPatterns(testTasksInGraph, patterns, multiModuleUnqualified)
				}
			}
		}
	} else if (locked && profile.hasTestChoice()) {
		val directTests = graphTasks.filterIsInstance<Test>()
		if (directTests.isNotEmpty()) {
			val testPatternHint = if (profile.allowsAllTests()) "<pattern|*>" else "<pattern>"
			throw profileLockedException("Profile '${profile.name}' is locked and requires running tests through the '${profile.name}' profile task " +"(e.g. './gradlew :<module>:${profile.name} --tests $testPatternHint'). Direct test task(s) rejected: ${directTests.joinToString(", ") { it.path }}."
			)
		}
	} else if (profile.choose.isNotEmpty() && profile.hasTestChoice() && !profile.allowsAllTests()) {
		val unfilteredTests = graphTasks.filterIsInstance<Test>().filter { t ->
			val cliPatterns = runCatching {
				t.filter.javaClass.methods
					.firstOrNull { it.name == "getCommandLineIncludePatterns" && it.parameterCount == 0 }
					?.invoke(t.filter) as? Collection<*>
			}.getOrNull().orEmpty()
			cliPatterns.isEmpty() && t.filter.includePatterns.isEmpty()
		}
		if (unfilteredTests.isNotEmpty()) {
			throw GradleException("Profile '${profile.name}' requires filtered tests (${profile.name}.choose=${profile.choose.joinToString(", ") { it.raw }}); " +"unfiltered test task(s) rejected: ${unfilteredTests.joinToString(", ") { it.path }}.")
		}
	}

	if (budgetServiceProvider != null) {
		val service = budgetServiceProvider.get()
		graphTasks.forEach { task ->
			task.doFirst {
				service.checkBeforeTask(task.path)
				if (task is Test) {
					val remainingMs = service.remainingMillis().coerceAtLeast(1000L)
					val remainingDuration = Duration.ofMillis(remainingMs)
					val existing = task.timeout.orNull
					if (existing == null || remainingDuration < existing) {
						task.timeout.set(remainingDuration)
					}
				}
				service.recordTaskStart(task.path)
			}
			task.doLast {
				service.recordTaskFinish(task.path)
				service.checkAfterTask(task.path)
			}
		}
	}
}
