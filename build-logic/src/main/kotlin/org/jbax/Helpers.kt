package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.initialization.*
import org.gradle.api.logging.*
import org.gradle.api.plugins.*
import org.gradle.api.provider.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*
import java.time.*
import java.util.*

/// Finds the longest shared package prefix across `packages`.
fun findCommonPackagePrefix(packages: Set<String>): String {
	if (packages.isEmpty()) return ""
	var prefix = packages.first()
	for (pkg in packages) {
		while (!pkg.startsWith(prefix)) {
			prefix = prefix.substringBeforeLast(".", "")
			if (prefix.isEmpty()) break
		}
	}
	return prefix
}

/// Shortest owned packages covering `packages` so unrelated JDK roots are never relocated.
fun relocationRoots(packages: Set<String>): Set<String> {
	val roots = mutableSetOf<String>()
	for (pkg in packages.sortedBy { it.length }) {
		if (roots.none { pkg == it || pkg.startsWith("$it.") }) roots.add(pkg)
	}
	return roots
}

fun jarLibraryName(jar: File): String =
	jar.name.replace(Regex("(?i)-\\d+(?:\\.\\d+)*(?:[.-][A-Za-z0-9]+)*\\.jar$"), "")

private val REACTOR_DURATION_REGEX = Regex("""^(\d+)\s*(ms|s|m|h)$""", RegexOption.IGNORE_CASE)

/// Parses a positive duration such as `500ms`, `15s`, `5m`, or `2h`.
fun parseReactorDuration(raw: String, settingName: String): Duration {
	val trimmed = raw.trim()
	val match = REACTOR_DURATION_REGEX.matchEntire(trimmed)
		?: throw GradleException(
			"Invalid duration '$raw' for '$settingName'; expected a positive value with unit ms, s, m, or h (e.g. 500ms, 15s, 5m, 30m)."
		)
	val amount = match.groupValues[1].toLongOrNull()
		?: throw GradleException("Duration overflow '$raw' for '$settingName'.")
	if (amount <= 0L) {
		throw GradleException("Duration '$raw' for '$settingName' must be greater than zero.")
	}
	return when (match.groupValues[2].lowercase()) {
		"ms" -> Duration.ofMillis(amount)
		"s" -> Duration.ofSeconds(amount)
		"m" -> Duration.ofMinutes(amount)
		"h" -> Duration.ofHours(amount)
		else -> throw GradleException("Unsupported duration unit in '$raw' for '$settingName'.")
	}
}

/// Formats a [Duration] into a concise human-readable string (e.g. `15.2s`, `350ms`).
fun formatReactorDuration(duration: Duration): String {
	val ms = duration.toMillis()
	return when {
		ms < 1000L -> "${ms}ms"
		ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
		else -> {
			val secs = ms / 1000L
			"${secs / 60}m${secs % 60}s"
		}
	}
}

/// Reactor configuration loaded from reactor property layers, overridable with -D / -P.
class ReactorConfig(private val values: Map<String, String>) {
	fun value(key: String, default: String): String = values[key] ?: default

	fun rawValue(key: String): String? = values[key]

	fun hasKey(key: String): Boolean = values.containsKey(key)

	fun allValues(): Map<String, String> = LinkedHashMap(values)

	fun requiredValue(key: String): String =
		values[key]?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException("Missing required setting '$key'. Configure it in gradle/reactor.properties or pass -P$key=...")

	fun strictBoolean(key: String): Boolean? {
		val raw = values[key]?.trim() ?: return null
		if (raw.isEmpty()) return null
		return parseStrictBoolean(raw, key, "expected 'true' or 'false' in gradle/reactor.properties or -P$key=...")
	}

	fun optionalDuration(key: String): Duration? {
		val raw = values[key]?.trim() ?: return null
		if (raw.isEmpty()) return null
		return parseReactorDuration(raw, key)
	}

	fun requiredDuration(key: String): Duration =
		parseReactorDuration(requiredValue(key), key)

	fun optionalInt(key: String): Int? {
		val raw = values[key]?.trim() ?: return null
		if (raw.isEmpty()) return null
		return raw.toIntOrNull()
			?: throw GradleException("Invalid integer for '$key': '$raw' (configure in gradle/reactor.properties or pass -P$key=...).")
	}

	fun requiredInt(key: String): Int {
		val raw = requiredValue(key)
		return raw.toIntOrNull()
			?: throw GradleException("Invalid integer for '$key': '$raw' (configure in gradle/reactor.properties or pass -P$key=...).")
	}

	fun ignoredDirs(): Set<String> = parseCsvSet(value(KEY_IGNORED_DIRS, reactorIgnoredDirectories.joinToString(",")))

	companion object {
		const val KEY_NAME = "reactor.name"
		const val KEY_GROUP = "reactor.group"
		const val KEY_BASE_PACKAGE = "reactor.base.package"
		const val KEY_BUILD_DIR = "reactor.build.dir"
		const val KEY_MODULES_DIR = "reactor.modules.dir"
		const val KEY_VIEWS_ROOT = "reactor.views.root"
		const val KEY_VIEW = "reactor.view"
		const val KEY_VIEW_KIND = "reactor.view.kind"
		const val KEY_VIEW_BRANCH = "reactor.view.branch"
		const val KEY_VIEW_DEPENDENTS = "reactor.view.dependents"
		const val KEY_IGNORED_DIRS = "reactor.ignored.dirs"
		const val KEY_NESTED_BUILDS = "reactor.nested.builds"
		const val KEY_TARGET_JDK = "reactor.target.jdk"
		const val KEY_JAVA_COMPILER_ARGS = "reactor.java.compiler.args"
		const val KEY_VERSION_QUALIFIER = "reactor.version.qualifier"
		const val KEY_VERSION_TAG_BASED = "reactor.version.tag-based"
		const val KEY_VERSION_INITIAL = "reactor.version.initial"
		const val KEY_SCM_URL = "reactor.scm.url"
		const val KEY_MANIFEST_DIR = "reactor.publish.manifest.dir"
		const val KEY_PUBLISH_TASKS = "reactor.publish.tasks"
		const val KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW = "reactor.publish.require-release-tag-view"
		const val KEY_EXPORT_CHECK_DOCS = "reactor.export.check-docs"
		const val KEY_TEST_FRAMEWORK = "reactor.test.framework"
		const val KEY_TEST_SUITE = "reactor.test.suite"
		const val KEY_TEST_REQUIRE_SUITE = "reactor.test.require-suite"
		const val KEY_TEST_USE_BUILD_JDK = "reactor.test.use-build-jdk"
		const val KEY_PRIVATE_TEST_ROOT = "reactor.test.private.root"
		const val KEY_TEST_TIMEOUT = "reactor.test.timeout"
		const val KEY_TEST_REPORTS = "reactor.test.reports"
		const val KEY_TEST_STRICT = "reactor.test.strict"
		const val KEY_TEST_REQUIRE_EXECUTED = "reactor.test.require-executed"
		const val KEY_TEST_FORWARD_PROPERTIES = "reactor.test.forward-properties"
		const val KEY_CPD_MIN_TOKENS = "reactor.cpd.min-tokens"
		const val KEY_COUPLING_UI_PORT = "reactor.coupling.ui.port"
		const val KEY_NOTIFY_TIMEOUT = "reactor.notify.timeout"
		const val KEY_SECRETS_FILE = "reactor.secrets.file"
		const val KEY_SECRETS_ENV = "reactor.secrets.env"
		const val KEY_SECRETS_ALLOW_IN_REPO = "reactor.secrets.allow.in.repo"
		const val KEY_DOCS_TEMPLATES_DIR = "reactor.docs.templates.dir"
		const val KEY_DOCS_OUTPUT_DIR = "reactor.docs.output.dir"
		const val KEY_DOCS_LINK_MODE = "reactor.docs.link.mode"
		const val KEY_DOCS_SCM_BRANCH = "reactor.docs.scm.branch"
		const val KEY_PROFILES_FILE = "reactor.profiles.file"
		const val KEY_PROFILE = "reactor.profile"
		const val KEY_PROFILE_LOCK = "reactor.profile.lock"
		const val KEY_DEPS_BINARY = "reactor.deps.binary"
		const val KEY_DEPS_BINARY_ALLOW_WORKTREE = "reactor.deps.binary.allow-worktree-versions"
		const val KEY_EXTENSIONS_DIR = "reactor.extensions.dir"
		const val KEY_EXTENSIONS_ENABLED = "reactor.extensions.enabled"

		const val DEFAULT_BASE_PACKAGE = "com.example"
		const val DEFAULT_BUILD_DIR = "parent"
		const val DEFAULT_PROFILES_FILE = "gradle/profiles.properties"
		const val DEFAULT_DOCS_TEMPLATES_DIR = "docs/templates"
		const val DEFAULT_DOCS_OUTPUT_DIR = "docs"
		const val DEFAULT_DOCS_LINK_MODE = "relative"
		const val DEFAULT_DOCS_SCM_BRANCH = "main"
		const val DEFAULT_MANIFEST_DIR = "manifests"
		const val CATALOG_LIBS = "libs"
		const val CATALOG_RELEASE = "release"
		const val TASK_RENDER_DOCS = "render-docs"
		const val HEAD = "HEAD"
		const val DIR_GIT = ".git"
		const val DIR_BUILD_LOGIC = "build-logic"
		const val DIR_GRADLE = "gradle"
		const val DIR_MODULES = "modules"
		const val DIR_TESTS = "tests"
		const val DIR_TEST_JAVA = "src/test/java"
		const val DIR_TEST_RESOURCES = "src/test/resources"
		const val DIR_VIEW_REFRESH = ".view-refresh"
		const val FILE_BUILD = "build.gradle.kts"
		const val FILE_SETTINGS = "settings.gradle.kts"
		const val FILE_GRADLE_PROPS = "gradle.properties"
		const val FILE_VIEW_PROPS = "gradle.view.properties"
		const val FILE_VIEW_MANIFEST = ".view.json"
		const val FILE_RELEASE_MANIFEST = "release-dependencies.toml"
		const val FILE_MODULE_INFO = "src/main/java/module-info.java"
		const val FILE_DEFAULT_TESTNG_SUITE = "src/test/resources/testng.xml"
		const val LOCK_MERGE = ".reactor-merge.lock"
		const val NOISE_FILE_DS_STORE = ".DS_Store"
		val GENERATED_DIRS = setOf("build", ".gradle", ".idea", ".kotlin")
	}
}

internal val reactorPropertyFileNames = listOf(
	"gradle/reactor.common.properties",
	"gradle/reactor.properties",
	ReactorConfig.FILE_GRADLE_PROPS,
	ReactorConfig.FILE_VIEW_PROPS
)

/// Machine-local settings files an extension directory may carry next to its `*.gradle.kts` scripts.
internal val localReactorPropertyFileName = "reactor.local.properties"
internal val localReactorProfilesFileName = "profiles.local.properties"

/// Property layers a nested build inherits from `../<reactor.build.dir>/gradle` when its own root has no `build-logic`.
private val inheritedReactorPropertyFileNames = listOf(
	"reactor.common.properties",
	"reactor.properties"
)

fun parseCsvList(raw: String): List<String> =
	raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

fun parseCsvSet(raw: String): Set<String> = parseCsvList(raw).toSet()

fun parseWhitespaceArgs(raw: String): List<String> =
	raw.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+")).orEmpty()

fun expandHomePath(path: String): String =
	if (path == "~" || path.startsWith("~/") || path.startsWith("~\\")) {
		System.getProperty("user.home") + path.removePrefix("~")
	} else {
		path
	}

fun resolvePath(baseDir: File, path: String): File =
	File(expandHomePath(path)).let { if (it.isAbsolute) it else File(baseDir, it.path) }

fun parseStrictBoolean(raw: Any?, source: String, hint: String = "expected Boolean or 'true'/'false'"): Boolean = when (raw) {
	is Boolean -> raw
	is String -> when (raw.trim().lowercase()) {
		"true" -> true
		"false" -> false
		else -> throw GradleException("Invalid boolean for '$source': '$raw' ($hint).")
	}
	else -> throw GradleException("Invalid boolean for '$source': '$raw' ($hint).")
}

fun ExtensionAware.extraPropertyOrNull(key: String): Any? =
	extensions.extraProperties.takeIf { it.has(key) }?.get(key)

fun Project.extraString(key: String): String? = extraPropertyOrNull(key)?.toString()

fun Project.extraBoolean(key: String): Boolean = extraPropertyOrNull(key) == true

internal fun readPropertiesFile(file: File): Map<String, String> {
	if (!file.isFile) return emptyMap()
	return Properties().apply { file.reader(Charsets.UTF_8).use { load(it) } }
		.entries.associate { (key, value) -> key.toString() to value.toString() }
}

private fun readReactorPropertyFiles(rootDir: File, buildDir: String? = null): MutableMap<String, String> {
	val values = LinkedHashMap<String, String>()
	inheritedReactorGradleDirectory(rootDir, buildDir)?.let { baseDir ->
		inheritedReactorPropertyFileNames.forEach { name -> values.putAll(readPropertiesFile(File(baseDir, name))) }
	}
	values.putAll(readPropertiesFile(File(rootDir, "gradle/reactor.common.properties")))
	values.putAll(readPropertiesFile(File(rootDir, "gradle/reactor.properties")))
	values.putAll(readPropertiesFile(File(rootDir, "gradle/$localReactorPropertyFileName")))
	val gradleProps = readPropertiesFile(File(rootDir, ReactorConfig.FILE_GRADLE_PROPS))
	val viewProps = readPropertiesFile(File(rootDir, ReactorConfig.FILE_VIEW_PROPS))
	val extDirsLookup = LinkedHashMap(values).apply {
		putAll(gradleProps)
		putAll(viewProps)
	}
	mergeExtensionSettings(extensionLocalSettingsFiles(rootDir, extDirsLookup, localReactorPropertyFileName), values, "reactor")
	values.putAll(gradleProps)
	values.putAll(viewProps)
	return values
}

/// `reactor.extensions.dir` entries resolved against the build root: declaration order, duplicates dropped, paths normalized so log and conflict messages are readable.
internal fun extensionDirectories(rootDir: File, values: Map<String, String>): List<File> =
	parseCsvList(values[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty())
		.map { resolvePath(rootDir, it).canonicalFile }
		.distinct()

/// Local settings files of `name` inside the configured extension directories, in declaration order.
internal fun extensionLocalSettingsFiles(rootDir: File, values: Map<String, String>, name: String): List<File> =
	extensionDirectories(rootDir, values)
		.filter { it.isDirectory }
		.map { File(it, name) }
		.filter { it.isFile }

/// Merges extension settings in declaration order and fails when two folders declare the same key with different values.
internal fun mergeExtensionSettings(files: List<File>, target: MutableMap<String, String>, label: String) {
	val declared = LinkedHashMap<String, Pair<String, File>>()
	files.forEach { file ->
		readPropertiesFile(file).forEach { (key, value) ->
			val previous = declared[key]
			if (previous != null && previous.first.trim() != value.trim()) {
				throw GradleException(
					"Conflicting $label property '$key' in reactor.extensions.dir: '${previous.second.path}' " +
						"sets '${previous.first}' but '${file.path}' sets '$value'. " +
						"Keep one declaration across extension folders, or pass -P$key=<value> to override it for this run."
				)
			}
			declared[key] = value to file
			target[key] = value
		}
	}
}

/// Gradle directory of the neighbor reactor, or null when this build carries its own `build-logic`.
private fun inheritedReactorGradleDirectory(rootDir: File, buildDir: String?): File? {
	if (File(rootDir, ReactorConfig.DIR_BUILD_LOGIC).isDirectory) return null
	val name = buildDir?.trim()?.takeIf { it.isNotEmpty() } ?: ReactorConfig.DEFAULT_BUILD_DIR
	return resolvePath(rootDir, "../$name/gradle").takeIf { it.isDirectory }
}

internal fun cliReactorValue(projectProperties: Map<String, String>, key: String): String? =
	projectProperties[key] ?: System.getProperty(key)

private fun isReactorConfigKey(key: String): Boolean =
	key.startsWith("reactor.") || key == "env" || key == "allow.secrets.in.repo"

private fun loadReactorConfig(
	rootDir: File,
	projectProperties: Map<String, String>,
	requestedTasks: List<String> = emptyList()
): ReactorConfig {
	val values = readReactorPropertyFiles(rootDir, cliReactorValue(projectProperties, ReactorConfig.KEY_BUILD_DIR))
	val fileProfileName = values[ReactorConfig.KEY_PROFILE]?.trim().orEmpty()
	val fileProfileLocked = parseOptionalBoolean(values[ReactorConfig.KEY_PROFILE_LOCK], ReactorConfig.KEY_PROFILE_LOCK)
	if (fileProfileLocked && fileProfileName.isEmpty()) {
		throw GradleException("Invalid configuration: ${ReactorConfig.KEY_PROFILE_LOCK}=true requires ${ReactorConfig.KEY_PROFILE} to be set.")
	}
	val fileProfiles = loadReactorProfiles(rootDir, values, emptyMap(), applyCli = false)
	val filePinnedProfile = fileProfileName.takeIf { it.isNotEmpty() }?.let { fileProfiles[it] }
	val defaultProfileLocked = fileProfileLocked || (filePinnedProfile?.locked == true)
	val invokedInFile = requestedTasks
		.map { it.substringAfterLast(':') }
		.filter { it in fileProfiles }
		.distinct()
	val invokedLockedInFile = invokedInFile.firstOrNull { fileProfiles[it]?.locked == true }
	val fallbackDefaultLocked = fileProfileName.isEmpty() && invokedInFile.isEmpty() && fileProfiles[DEFAULT_PROFILE_NAME]?.locked == true

	val cliKeys = LinkedHashSet<String>().apply {
		addAll(projectProperties.keys)
		System.getProperties().stringPropertyNames().forEach { key ->
			if (isReactorConfigKey(key) || key in values || key.substringBefore('.') in fileProfiles) {
				add(key)
			}
		}
	}
	val profileSourceKeys = setOf(ReactorConfig.KEY_PROFILES_FILE, ReactorConfig.KEY_EXTENSIONS_DIR, ReactorConfig.KEY_EXTENSIONS_ENABLED)
	if (defaultProfileLocked) {
		val forbiddenDefaultKeys = profileSourceKeys + setOf(ReactorConfig.KEY_PROFILE, ReactorConfig.KEY_PROFILE_LOCK)
		val tampered = cliKeys.filter { it in forbiddenDefaultKeys }.sorted()
		if (tampered.isNotEmpty()) {
			throw profileLockedException(
				"CLI override(s) ${tampered.joinToString(", ")} are forbidden because this view's default profile '$fileProfileName' is locked."
			)
		}
	} else if (invokedLockedInFile != null) {
		val tampered = cliKeys.filter { it in profileSourceKeys }.sorted()
		if (tampered.isNotEmpty()) {
			throw profileLockedException(
				"Profile '$invokedLockedInFile' is locked and forbids CLI override(s) ${tampered.joinToString(", ")}."
			)
		}
	} else if (fallbackDefaultLocked) {
		val forbiddenFallbackKeys = profileSourceKeys + setOf(ReactorConfig.KEY_PROFILE, ReactorConfig.KEY_PROFILE_LOCK)
		val tampered = cliKeys.filter { it in forbiddenFallbackKeys }.sorted()
		if (tampered.isNotEmpty()) {
			throw profileLockedException(
				"Profile '$DEFAULT_PROFILE_NAME' is locked and forbids CLI override(s) ${tampered.joinToString(", ")}."
			)
		}
	}

	val knownKeys = values.keys.toSet()

	fun applyCliOverrides(target: MutableMap<String, String>, skipKeys: Set<String> = emptySet()) {
		System.getProperties().stringPropertyNames()
			.filter { (it in knownKeys || isReactorConfigKey(it)) && it !in skipKeys }
			.forEach { target[it] = System.getProperty(it) }
		projectProperties.forEach { (key, value) -> if (key !in skipKeys) target[key] = value }
	}

	applyCliOverrides(values)

	val profiles = loadReactorProfiles(rootDir, values, projectProperties)
	val activeProfile = resolveActiveProfile(profiles, values, requestedTasks)
	if (activeProfile != null) {
		val effectiveLocked = activeProfile.locked || defaultProfileLocked
		if (effectiveLocked) {
			val lockedReactorKeys = buildSet {
				add(ReactorConfig.KEY_TEST_TIMEOUT)
				addAll(activeProfile.propertyOverrides.keys)
			}
			val tampered = cliKeys.filter { it in lockedReactorKeys }.sorted()
			if (tampered.isNotEmpty()) {
				throw profileLockedException(
					"Profile '${activeProfile.name}' is locked and forbids CLI override(s) ${tampered.joinToString(", ")}."
				)
			}
		}
		if (activeProfile.propertyOverrides.isNotEmpty()) {
			activeProfile.propertyOverrides.forEach { (k, v) -> values[k] = v }
			val skipKeys = if (effectiveLocked) activeProfile.propertyOverrides.keys else emptySet()
			applyCliOverrides(values, skipKeys)
		}
	}
	return ReactorConfig(values)
}

fun Project.getReactorConfig(): ReactorConfig =
	loadReactorConfig(rootDir, gradle.startParameter.projectProperties, gradle.startParameter.taskNames)

fun Settings.getReactorConfig(): ReactorConfig =
	loadReactorConfig(rootDir, gradle.startParameter.projectProperties, gradle.startParameter.taskNames)

fun Project.reactorValue(key: String, default: String): String = getReactorConfig().value(key, default)

fun Settings.reactorValue(key: String, default: String): String = getReactorConfig().value(key, default)

fun Project.getCatalog(name: String): VersionCatalog =
	extensions.getByType(VersionCatalogsExtension::class.java).find(name).orElseThrow {
		GradleException("Build Error: Catalog '$name' not found. Check ${ReactorConfig.FILE_SETTINGS}")
	}

fun Project.library(name: String): Provider<MinimalExternalModuleDependency> =
	getCatalog(ReactorConfig.CATALOG_LIBS).findLibrary(name).orElseThrow {
		GradleException("Build Error: Library '$name' is missing from libs.versions.toml")
	}

fun Project.cpdMinimumTokenCountOrNull(): Int? {
	val config = getReactorConfig()
	val raw = findProperty("tokens")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
		?: config.rawValue(ReactorConfig.KEY_CPD_MIN_TOKENS)?.trim()?.takeIf { it.isNotEmpty() }
		?: findProperty("cpdMinimumTokenCount")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
		?: return null
	val parsed = raw.toIntOrNull()
		?: throw GradleException("Invalid CPD minimum token count '$raw'; expected a positive integer via ${ReactorConfig.KEY_CPD_MIN_TOKENS} or -P${ReactorConfig.KEY_CPD_MIN_TOKENS}=...")
	if (parsed < 1) {
		throw GradleException("Invalid CPD minimum token count '$raw'; expected a positive integer.")
	}
	return parsed
}

fun Project.versionStr(catalogName: String, versionName: String): String =
	getCatalog(catalogName).findVersion(versionName).orElseThrow {
		GradleException("Build Error: Version '$versionName' is missing from catalog '$catalogName'")
	}.requiredVersion

/// Private test repository for this module, if configured or matching `<module>-tests`.
fun Project.privateTestDirectory(): File? = privateTestDirectoryFor(name, projectDir)

fun Project.privateTestDirectoryFor(moduleName: String, moduleDir: File): File? =
	privateTestDirectoryFor(rootProject.rootDir, getReactorConfig(), moduleName, moduleDir, logger)

internal fun privateTestDirectoryFor(
	rootDir: File,
	config: ReactorConfig,
	moduleName: String,
	moduleDir: File,
	logger: Logger
): File? {
	val explicit = config.value("reactor.test.private.dir.$moduleName", "")
	if (explicit.isNotBlank()) {
		val dir = resolvePath(rootDir, explicit)
		if (dir.isDirectory) return dir
		logger.warn("reactor.test.private.dir.{} points to missing directory: {}", moduleName, dir.absolutePath)
		return null
	}
	val rootValue = config.value(ReactorConfig.KEY_PRIVATE_TEST_ROOT, "")
	val suffix = config.value("reactor.test.private.suffix", "-tests")
	val root = if (rootValue.isBlank()) moduleDir.parentFile else resolvePath(rootDir, rootValue)
	return File(root, moduleName + suffix).takeIf { candidate ->
		candidate.isDirectory &&
			!File(candidate, ReactorConfig.FILE_BUILD).isFile &&
			!File(candidate, ReactorConfig.FILE_SETTINGS).isFile &&
			(File(candidate, ReactorConfig.DIR_TEST_JAVA).isDirectory || File(candidate, ReactorConfig.DIR_TEST_RESOURCES).isDirectory)
	}
}

/// Suite file for the module's private test repository, if present.
fun Project.privateTestSuite(): File? {
	val configured = reactorValue("reactor.test.private.suite.$name", "")
	if (configured.isNotBlank()) {
		val suite = rootProject.file(configured)
		if (suite.isFile) return suite
		logger.warn("reactor.test.private.suite.{} points to missing file: {}", name, suite.absolutePath)
		return null
	}
	val defaultSuite = reactorValue(ReactorConfig.KEY_TEST_SUITE, ReactorConfig.FILE_DEFAULT_TESTNG_SUITE)
	return privateTestDirectory()?.resolve(defaultSuite)?.takeIf { it.isFile }
}

/// Latest JDK supported by this build.
fun Project.latestJdk(): Int = versionStr(ReactorConfig.CATALOG_LIBS, "java").toInt()

/// Target bytecode/API level (overridable via `-PtargetJdk=<N>` or `reactor.target.jdk`).
fun Project.targetJdk(): Int {
	val raw = findProperty("targetJdk")?.toString()
		?: reactorValue(ReactorConfig.KEY_TARGET_JDK, versionStr(ReactorConfig.CATALOG_LIBS, "java"))
	val parsed = raw.toIntOrNull()
		?: throw GradleException("Invalid targetJdk '$raw'; expected an integer")
	val latest = latestJdk()
	if (parsed < 1) throw GradleException("targetJdk $parsed must be a positive integer")
	if (parsed > latest) throw GradleException("targetJdk $parsed is newer than the build JDK $latest")
	return parsed
}

fun Project.isBackportBuild(): Boolean = targetJdk() < latestJdk()

fun Project.artifactIdSuffix(): String = if (isBackportBuild()) "-jdk${targetJdk()}" else ""

fun Project.publishedArtifactId(): String = name + artifactIdSuffix()

/// Supported unit test frameworks configured via `reactor.test.framework`.
enum class TestFramework(val id: String) {
	TESTNG("testng"),
	JUNIT("junit"),
	NONE("none");

	companion object {
		fun parse(raw: String): TestFramework {
			val normalized = raw.trim().lowercase()
			return entries.firstOrNull { it.id == normalized }
				?: throw GradleException("Invalid ${ReactorConfig.KEY_TEST_FRAMEWORK} '$normalized'; expected testng, junit, or none")
		}
	}
}

/// Typed test framework for this reactor (`testng`, `junit`, or `none`).
fun Project.testFrameworkKind(): TestFramework =
	TestFramework.parse(reactorValue(ReactorConfig.KEY_TEST_FRAMEWORK, TestFramework.TESTNG.id))

/// Test framework id for this reactor: `testng` (default), `junit`, or `none`.
fun Project.testFramework(): String = testFrameworkKind().id

/// Directories next to the reactor root that never contain a module.
val reactorIgnoredDirectories = setOf(ReactorConfig.DEFAULT_BUILD_DIR, "gradle", "build", ".gradle", ReactorConfig.DIR_GIT, ".idea")

/// Retrieves all valid reactor submodules (directories containing build.gradle.kts or nested builds).
fun discoverReactorModules(reactorRoot: File, ignored: Set<String> = reactorIgnoredDirectories): List<File> =
	reactorRoot.listFiles()?.filter { dir ->
		dir.isDirectory && dir.name !in ignored &&
			(dir.isNestedBuild() || (!dir.ownsBuildLogic() && File(dir, ReactorConfig.FILE_BUILD).exists()))
	} ?: emptyList()

/// Sibling folder carrying its own `build-logic`: a separate reactor unless it composes projects of its own.
private fun File.ownsBuildLogic(): Boolean = File(this, ReactorConfig.DIR_BUILD_LOGIC).isDirectory

fun Project.reactorModulesRoot(): File = resolvePath(rootDir, reactorValue(ReactorConfig.KEY_MODULES_DIR, ".."))

fun Project.reactorIgnoredDirs(): Set<String> = getReactorConfig().ignoredDirs()

/// Builds a deterministic [ReactorViewPlan] from discovered module directories.
fun planReactorModules(
	moduleDirs: List<File>,
	view: String,
	targets: List<String>,
	mode: String,
	dependencyExtractor: (File) -> List<String> = { it.declaredProjectDependencies() }
): ReactorViewPlan {
	val sorted = moduleDirs.sortedBy { it.name }
	val names = sorted.map { it.name }.toSet()
	val modules = sorted.map {
		PlanModule(name = it.name, repo = it, nestedBuild = it.isNestedBuild(), hasGit = GitRepo(it).isGitRepo())
	}
	val dependencies = sorted.associate { dir ->
		dir.name to dependencyExtractor(dir).filter { it in names }.toSet()
	}
	return ReactorViewPlanner.plan(view, targets, mode, modules, dependencies)
}

/// Returns missing `project(":...")` references formatted as `:from -> :missing`.
fun missingProjectDependencies(modules: Iterable<File>, known: Set<String>): List<String> =
	modules.flatMap { dir ->
		dir.declaredProjectDependencies()
			.filter { it !in known }
			.map { ":${dir.name} -> :$it" }
	}

/// Health classification for a discovered reactor module's settings file.
enum class ModuleSettingsHealth { NESTED, OK, MISSING_SETTINGS, MISSING_ROOT_NAME }

fun inspectModuleSettings(dir: File): ModuleSettingsHealth {
	if (dir.isNestedBuild()) return ModuleSettingsHealth.NESTED
	val settingsFile = File(dir, ReactorConfig.FILE_SETTINGS)
	if (!settingsFile.exists()) return ModuleSettingsHealth.MISSING_SETTINGS
	val content = settingsFile.readText()
	return if (content.contains("rootProject.name")) {
		ModuleSettingsHealth.OK
	} else {
		ModuleSettingsHealth.MISSING_ROOT_NAME
	}
}

private val JPMS_MODULE_REGEX = Regex("""(?m)(?:open\s+)?module\s+([A-Za-z0-9_.-]+)\s*\{""")

/// JPMS module name declared in `src/main/java/module-info.java`, or null when absent.
fun jpmsModuleName(moduleDir: File): String? {
	val moduleInfo = File(moduleDir, ReactorConfig.FILE_MODULE_INFO).takeIf { it.isFile } ?: return null
	return JPMS_MODULE_REGEX.find(moduleInfo.readText())?.groupValues?.get(1)
}

/// Validates that all configured gate tasks exist and switches `render-docs` to `--check` mode when included.
internal fun Project.validateAndWireGateTasks(contextLabel: String, configKey: String, gateTasks: List<String>) {
	val missingGates = gateTasks.filter { tasks.findByName(it) == null }
	if (missingGates.isNotEmpty()) {
		throw GradleException("$contextLabel requires missing task(s) from $configKey: ${missingGates.joinToString(", ")}")
	}
	if (ReactorConfig.TASK_RENDER_DOCS in gateTasks) {
		tasks.withType(RenderDocsTask::class.java).configureEach {
			checkOnly.set(true)
		}
	}
}

/// Registers the `render-docs` task on any reactor project (parent or module).
fun Project.registerRenderDocsTask() {
	if (tasks.findByName(ReactorConfig.TASK_RENDER_DOCS) != null) return
	val config = getReactorConfig()
	val docProps = collectDocProperties()
	tasks.register(ReactorConfig.TASK_RENDER_DOCS, RenderDocsTask::class.java) {
		group = "documentation"
		description = "Renders Markdown documentation templates with verified links, snippets, and assets."
		projectRootDir.set(project.projectDir)
		reactorRootDir.set(project.reactorModulesRoot())
		buildRootDir.set(project.rootDir)
		ignoredDirs.set(project.reactorIgnoredDirs())
		templatesRelativeDir.set(config.value(ReactorConfig.KEY_DOCS_TEMPLATES_DIR, ReactorConfig.DEFAULT_DOCS_TEMPLATES_DIR))
		outputRelativeDir.set(config.value(ReactorConfig.KEY_DOCS_OUTPUT_DIR, ReactorConfig.DEFAULT_DOCS_OUTPUT_DIR))
		docVersion.set(project.provider { project.version.toString() })
		propertiesMap.set(docProps)
		linkMode.set(config.value(ReactorConfig.KEY_DOCS_LINK_MODE, ReactorConfig.DEFAULT_DOCS_LINK_MODE))
		scmBaseUrl.set(config.value(ReactorConfig.KEY_SCM_URL, ""))
		scmBranch.set(config.value(ReactorConfig.KEY_DOCS_SCM_BRANCH, ReactorConfig.DEFAULT_DOCS_SCM_BRANCH))
		checkOnly.convention(false)
	}
}

internal fun Project.collectDocProperties(): Map<String, String> {
	val docProps = getReactorConfig().allValues().toMutableMap()
	extensions.findByType(VersionCatalogsExtension::class.java)?.find(ReactorConfig.CATALOG_LIBS)?.ifPresent { catalog ->
		catalog.versionAliases.forEach { alias ->
			catalog.findVersion(alias).ifPresent { v -> docProps["libs.versions.$alias"] = v.requiredVersion }
		}
	}
	return docProps
}

/// Registers the `prepareRelease` task wired strictly to configured pre-release tasks (no silent defaults or forced tasks).
fun Project.registerPrepareReleaseTask(isRoot: Boolean) {
	if (tasks.findByName("prepareRelease") != null) return
	registerRenderDocsTask()
	val config = getReactorConfig()
	val gatesKey = if (isRoot) PrepareReleaseTask.KEY_PREPARE_ROOT_TASKS else PrepareReleaseTask.KEY_PREPARE_TASKS
	val gatesDeclared = config.hasKey(gatesKey)
	val gateTasks = if (gatesDeclared) parseCsvList(config.rawValue(gatesKey).orEmpty()) else emptyList()
	val tagFormatRaw = config.rawValue(PrepareReleaseTask.KEY_TAG_FORMAT)?.trim()?.takeIf { it.isNotEmpty() }
	val initialVerRaw = config.rawValue(ReactorConfig.KEY_VERSION_INITIAL)?.trim()?.takeIf { it.isNotEmpty() }
	val resolvedTargetJdk: Int? = if (isRoot) {
		val raw = findProperty("targetJdk")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
			?: config.rawValue(ReactorConfig.KEY_TARGET_JDK)?.trim()?.takeIf { it.isNotEmpty() }
			?: extensions.findByType(VersionCatalogsExtension::class.java)
				?.find("libs")?.orElse(null)?.findVersion("java")?.orElse(null)?.requiredVersion?.trim()?.takeIf { it.isNotEmpty() }
		raw?.let { value ->
			val parsed = value.toIntOrNull()
				?: throw GradleException("Invalid target JDK '$value' from -PtargetJdk / ${ReactorConfig.KEY_TARGET_JDK} / libs.versions.java; expected a positive integer.")
			if (parsed < 1) throw GradleException("Target JDK $parsed must be a positive integer.")
			parsed
		}
	} else {
		targetJdk()
	}
	val viewKindVal = reactorViewKind().id

	val prepareTask = tasks.register("prepareRelease", PrepareReleaseTask::class.java) {
		group = "release"
		description = "Validates configured release gates, increments semantic version, and creates the release Git tag."
		projectRootDir.set(project.projectDir)
		moduleName.set(project.name)
		resolvedTargetJdk?.let { targetJdkValue.set(it) }
		tagFormatRaw?.let { tagFormat.set(it) }
		initialVerRaw?.let { initialVersion.set(it) }
		configuredTasks.set(gateTasks)
		viewKindId.set(viewKindVal)
		doFirst {
			val binaryDeps = config.rawValue(ReactorConfig.KEY_DEPS_BINARY)?.trim().orEmpty()
			if (binaryDeps.isNotEmpty()) {
				throw GradleException(
					"Refusing to run prepareRelease while ${ReactorConfig.KEY_DEPS_BINARY}='$binaryDeps' is active. Clear ${ReactorConfig.KEY_DEPS_BINARY} first."
				)
			}
		}
	}

	val projectPath = project.path
	val prepareTaskPath = if (projectPath == ":") ":prepareRelease" else "$projectPath:prepareRelease"
	afterEvaluate {
		gateTasks.forEach { gateName ->
			if (tasks.findByName(gateName) != null) {
				prepareTask.configure { dependsOn(gateName) }
			}
		}
	}

	gradle.taskGraph.whenReady {
		if (allTasks.any { it.path == prepareTaskPath }) {
			if (!gatesDeclared) {
				throw GradleException(
					"Missing required setting '$gatesKey' for prepareRelease on '$projectPath'. " +
						"Configure it in gradle/reactor.properties (e.g. $gatesKey=render-docs,test,javadoc, or '$gatesKey=' to run no pre-release tasks) or pass -P$gatesKey=..."
				)
			}
			validateAndWireGateTasks("prepareRelease on '$projectPath'", gatesKey, gateTasks)
		}
	}
}

/// Resolves configured external extension directories from `reactor.extensions.dir` (comma-separated).
fun resolvedExtensionsDirs(rootDir: File, config: ReactorConfig): List<File> =
	extensionDirectories(rootDir, config.allValues())

/// Candidate workspace root directories containing sibling modules/docs, ordered by priority:
/// `rootDir.parentFile`, configured `reactor.modules.dir`, and grandparents of `reactor.extensions.dir`.
fun resolveWorkspaceRoots(rootDir: File, config: ReactorConfig): List<File> {
	val roots = linkedSetOf<File>()
	rootDir.parentFile?.let { roots += it.canonicalFile }
	val modulesDirRaw = config.value(ReactorConfig.KEY_MODULES_DIR, "").trim()
	if (modulesDirRaw.isNotEmpty()) {
		roots += resolvePath(rootDir, modulesDirRaw).canonicalFile
	}
	resolvedExtensionsDirs(rootDir, config).forEach { extDir ->
		extDir.parentFile?.parentFile?.let { roots += it }
	}
	return roots.toList()
}

/// Candidate workspace root directories for this project's reactor configuration.
fun Project.reactorWorkspaceRoots(): List<File> = resolveWorkspaceRoots(rootDir, getReactorConfig())

/// Applies external `*.gradle.kts` scripts from `reactor.extensions.dir` (top-level for all, `<scope>/` for root or modules).
fun Project.applyReactorExtensions(scope: String) {
	val config = getReactorConfig()
	if (!config.value(ReactorConfig.KEY_EXTENSIONS_ENABLED, "true").toBoolean()) return
	val explicitCli = gradle.startParameter.projectProperties.containsKey(ReactorConfig.KEY_EXTENSIONS_DIR)
	if (reactorViewKind() == ReactorViewKind.RELEASE_TAG && !explicitCli) return
	val dirs = resolvedExtensionsDirs(rootDir, config)
	if (dirs.isEmpty()) return
	dirs.forEach { dir ->
		if (!dir.isDirectory) {
			throw GradleException("Configured ${ReactorConfig.KEY_EXTENSIONS_DIR} directory does not exist: ${dir.absolutePath}")
		}
		val shared = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".gradle.kts") }.orEmpty().sortedBy { it.name }
		val scoped = File(dir, scope).takeIf { it.isDirectory }
			?.listFiles()?.filter { it.isFile && it.name.endsWith(".gradle.kts") }.orEmpty().sortedBy { it.name }
		(shared + scoped).forEach { script -> apply(mapOf("from" to script)) }
	}
}

/// Retrieves all valid reactor submodules, excluding the current build root itself.
fun Project.getReactorModules(): List<File> =
	reactorModules(rootDir, reactorModulesRoot(), reactorIgnoredDirs())

internal fun reactorModules(rootDir: File, modulesRoot: File, ignored: Set<String>): List<File> =
	discoverReactorModules(modulesRoot, ignored)
		.filterNot { it.canonicalFile == rootDir.canonicalFile }

private val pluginManagementBlockPattern = Regex("""\bpluginManagement\s*\{""")

private fun stripPluginManagementBlocks(source: String): String {
	val out = StringBuilder(source.length)
	var i = 0
	val n = source.length
	while (i < n) {
		val match = pluginManagementBlockPattern.find(source, i)
		if (match == null) {
			out.append(source, i, n)
			break
		}
		out.append(source, i, match.range.first)
		var pos = match.range.last + 1
		var depth = 1
		var inQuote = false
		var escaped = false
		while (pos < n && depth > 0) {
			val ch = source[pos]
			if (inQuote) {
				if (escaped) escaped = false
				else if (ch == '\\') escaped = true
				else if (ch == '"') inQuote = false
			} else {
				when (ch) {
					'"' -> inQuote = true
					'{' -> depth++
					'}' -> depth--
				}
			}
			pos++
		}
		i = pos
	}
	return out.toString()
}

/// A nested Gradle build (multi-project build): its settings file includes projects or builds outside `pluginManagement`.
fun File.isNestedBuild(): Boolean {
	val settingsFile = File(this, ReactorConfig.FILE_SETTINGS)
	if (!settingsFile.isFile) return false
	val withoutComments = lineCommentPattern.replace(blockCommentPattern.replace(settingsFile.readText(), ""), "")
	val content = stripPluginManagementBlocks(withoutComments)
	return Regex("(?m)^\\s*include\\s*\\(").containsMatchIn(content) ||
		Regex("(?m)^\\s*includeBuild\\s*\\(").containsMatchIn(content)
}

fun Project.getNestedBuildModules(): List<File> = getReactorModules().filter { it.isNestedBuild() }

fun Project.getSingleModuleRepos(): List<File> = getReactorModules().filterNot { it.isNestedBuild() }

fun Settings.getGradleProperties(): Map<String, String> =
	readReactorPropertyFiles(rootDir, cliReactorValue(gradle.startParameter.projectProperties, ReactorConfig.KEY_BUILD_DIR))

fun Settings.getReactorSetting(name: String): String? =
	sequenceOf(
		gradle.startParameter.projectProperties[name],
		System.getProperty(name),
		getGradleProperties()[name]
	).map { it?.trim() }.firstOrNull { !it.isNullOrEmpty() }

/// Directory name of the reactor build (`reactor.build.dir`), used to find `../<dir>/gradle` and `../<dir>/build-logic`.
fun Settings.reactorBuildDirectoryName(): String =
	getReactorSetting(ReactorConfig.KEY_BUILD_DIR) ?: ReactorConfig.DEFAULT_BUILD_DIR

fun Settings.isReactorFlagSet(name: String): Boolean {
	val properties = getGradleProperties()
	val projectProperties = gradle.startParameter.projectProperties
	if (!projectProperties.containsKey(name) && System.getProperty(name) == null && !properties.containsKey(name)) return false
	val value = projectProperties[name] ?: System.getProperty(name) ?: properties[name]
	return value == null || value.trim().lowercase() !in setOf("false", "0", "no")
}

private val projectDependencyPattern = Regex("project\\(\\s*(?:path\\s*=\\s*)?[\"'](:[A-Za-z0-9_.-]+)[\"']")
private val blockCommentPattern = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
private val lineCommentPattern = Regex("//.*")
private val testConfigPattern = Regex("(testImplementation|testRuntimeOnly|testCompile|testFixtures|testApi)\\s*\\(?")

internal fun File.strippedBuildSource(): String? {
	val buildFile = File(this, ReactorConfig.FILE_BUILD)
	if (!buildFile.isFile) return null
	return lineCommentPattern.replace(blockCommentPattern.replace(buildFile.readText(), ""), "")
}

/// Project dependencies declared in this module's build.gradle.kts (comments ignored).
fun File.declaredProjectDependencies(): List<String> {
	val source = strippedBuildSource() ?: return emptyList()
	return projectDependencyPattern.findAll(source).map { it.groupValues[1].removePrefix(":") }.toList()
}

/// Production project dependencies only (excludes test configurations).
fun File.declaredMainProjectDependencies(): List<String> {
	val source = strippedBuildSource() ?: return emptyList()
	val mainSource = source.lineSequence().filterNot { testConfigPattern.containsMatchIn(it) }.joinToString("\n")
	return projectDependencyPattern.findAll(mainSource).map { it.groupValues[1].removePrefix(":") }.distinct().toList()
}

/// Modules of a focused reactor view, delegated to [ReactorViewPlanner].
fun reactorViewModules(
	allModules: Map<String, File>,
	seeds: List<String>,
	dependents: Boolean = false
): List<String> {
	val validSeeds = seeds.filter { it in allModules }
	if (validSeeds.isEmpty()) return emptyList()
	val mode = if (dependents) ReactorViewPlanner.MODE_DEPENDENTS else ReactorViewPlanner.MODE_DEPENDENCIES
	return planReactorModules(allModules.values.toList(), "view", validSeeds, mode).modules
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
	val view = reactorValue(ReactorConfig.KEY_VIEW, "")
	val qualifier = reactorValue(ReactorConfig.KEY_VERSION_QUALIFIER, "")
	val declared = reactorValue(ReactorConfig.KEY_VIEW_KIND, "").trim()
	val kind = when {
		declared.isNotEmpty() -> ReactorViewKind.parseOrNull(declared)
			?: throw GradleException("Unknown ${ReactorConfig.KEY_VIEW_KIND} '$declared' (expected shared, worktree, or release-tag).")
		view.isBlank() -> ReactorViewKind.REACTOR
		qualifier.isBlank() -> ReactorViewKind.SHARED
		else -> ReactorViewKind.WORKTREE
	}
	if (kind != ReactorViewKind.REACTOR && view.isBlank()) {
		throw GradleException("${ReactorConfig.KEY_VIEW_KIND}=${kind.id} requires ${ReactorConfig.KEY_VIEW} to name the target module(s).")
	}
	if (kind == ReactorViewKind.SHARED && qualifier.isNotBlank()) {
		throw GradleException("${ReactorConfig.KEY_VIEW_KIND}=shared requires a blank ${ReactorConfig.KEY_VERSION_QUALIFIER}.")
	}
	if (kind == ReactorViewKind.WORKTREE && qualifier.isBlank()) {
		throw GradleException("${ReactorConfig.KEY_VIEW_KIND}=worktree requires a ${ReactorConfig.KEY_VERSION_QUALIFIER}.")
	}
	if (kind == ReactorViewKind.RELEASE_TAG && qualifier.isNotBlank()) {
		throw GradleException("${ReactorConfig.KEY_VIEW_KIND}=release-tag requires a blank ${ReactorConfig.KEY_VERSION_QUALIFIER}.")
	}
	if (kind == ReactorViewKind.REACTOR && view.isNotBlank()) {
		throw GradleException("${ReactorConfig.KEY_VIEW_KIND}=reactor cannot be used with ${ReactorConfig.KEY_VIEW}=$view.")
	}
	return kind
}
