package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.initialization.*
import org.gradle.api.invocation.*
import org.gradle.api.logging.*
import org.gradle.api.model.*
import org.gradle.api.plugins.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.bundling.*
import org.gradle.api.tasks.testing.*
import org.gradle.api.tasks.testing.testng.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.*
import java.time.format.*
import java.util.*
import java.util.concurrent.*
import java.util.zip.*

private val JAR_LIBRARY_VERSION_REGEX = Regex("(?i)-\\d+(?:\\.\\d+)*(?:[.-][A-Za-z0-9]+)*\\.jar$")
private val WHITESPACE_REGEX = Regex("\\s+")
private val INCLUDE_LINE_REGEX = Regex("(?m)^\\s*include\\s*\\(")
private val INCLUDE_BUILD_LINE_REGEX = Regex("(?m)^\\s*includeBuild\\s*\\(")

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

fun jarLibraryName(jar: File): String = jar.name.replace(JAR_LIBRARY_VERSION_REGEX, "")

/// Package names of all `.class` entries inside `jar` (excluding `module-info`).
fun packagesInJar(jar: File): Set<String> = mutableSetOf<String>().also { packages ->
	ZipFile(jar).use { zip ->
		zip.entries().asSequence()
			.filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.endsWith("module-info.class") && !it.name.startsWith("META-INF/") }
			.forEach { entry ->
				val slash = entry.name.lastIndexOf('/')
				if (slash > 0) packages.add(entry.name.substring(0, slash).replace('/', '.'))
			}
	}
}

private val REACTOR_DURATION_REGEX = Regex("""^(\d+)\s*(ms|s|m|h)$""", RegexOption.IGNORE_CASE)

/// Parses a positive duration such as `500ms`, `15s`, `5m`, or `2h`.
fun parseReactorDuration(raw: String, settingName: String): Duration {
	val trimmed = raw.trim()
	val match = REACTOR_DURATION_REGEX.matchEntire(trimmed) ?: fail("Invalid duration '$raw' for '$settingName'; expected a positive value with unit ms, s, m, or h (e.g. 500ms, 15s, 5m, 30m).")
	val amount = match.groupValues[1].toLongOrNull() ?: fail("Duration overflow '$raw' for '$settingName'.")
	if (amount <= 0L) fail("Duration '$raw' for '$settingName' must be greater than zero.")
	return when (match.groupValues[2].lowercase()) {
		"ms" -> Duration.ofMillis(amount)
		"s" -> Duration.ofSeconds(amount)
		"m" -> Duration.ofMinutes(amount)
		"h" -> Duration.ofHours(amount)
		else -> fail("Unsupported duration unit in '$raw' for '$settingName'.")
	}
}

/// Parses an optional duration (`none` or blank returns `null`).
internal fun parseOptionalReactorDuration(raw: String?, settingName: String): Duration? =
	raw.nonNoneOrNull()?.let { parseReactorDuration(it, settingName) }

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

/// Optional TestNG `<suite>` parallelism attributes (`parallel`, `thread-count`).
internal data class TestNgSuiteParallelism(val parallel: String?, val threadCount: Int?)

private const val TEST_SUITE_TASK_PREFIX = "testSuite"
private val SUITE_OPEN_TAG_REGEX = Regex("""<suite\b([^>]*)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val SUITE_PARALLELISM_ATTR_REGEX = Regex("""\b(parallel|thread-count)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val SUITE_EXCLUDE_TAG_REGEX = Regex("""<exclude\b[^>]*\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val SUITE_SLUG_SPLIT_REGEX = Regex("[^A-Za-z0-9]+")

/// Reads optional `parallel` and `thread-count` attributes from a TestNG suite XML header.
internal fun parseTestNgSuiteParallelism(suiteFile: File): TestNgSuiteParallelism? {
	val attrs = SUITE_OPEN_TAG_REGEX.find(readPrefix(suiteFile, 4096))?.groupValues?.get(1) ?: return null
	val values = SUITE_PARALLELISM_ATTR_REGEX.findAll(attrs).associate { it.groupValues[1].lowercase() to it.groupValues[2].trimmedOrNull() }
	val parallel = values["parallel"].nonNoneOrNull()?.takeUnless { it.equals("false", ignoreCase = true) }
	val threadCount = values["thread-count"]?.toIntOrNull()?.takeIf { it > 0 }
	return if (parallel == null && threadCount == null) null else TestNgSuiteParallelism(parallel, threadCount)
}

/// Reads `<exclude name="..."/>` group names from TestNG suite XML files so CLI/DSL exclusions merge instead of replacing XML exclusions.
internal fun parseTestNgSuiteExcludes(suiteFiles: Iterable<File>): List<String> =
	suiteFiles.filter { it.isFile }.flatMap { file ->
		SUITE_EXCLUDE_TAG_REGEX.findAll(file.readUtf8()).mapNotNull { it.groupValues[1].trimmedOrNull() }
	}.distinct()

/// Converts a suite slug (e.g. `timing`, `defaults-gate`, or `testSuiteSlow`) into a `testSuite<PascalSlug>` task name.
internal fun testSuiteTaskNameFromSlug(slug: String): String? {
	val trimmed = slug.trim()
	if (trimmed.isEmpty()) return null
	if (trimmed.startsWith(TEST_SUITE_TASK_PREFIX) && trimmed.length > TEST_SUITE_TASK_PREFIX.length && trimmed[TEST_SUITE_TASK_PREFIX.length].isUpperCase()) return trimmed
	val pascal = trimmed.split(SUITE_SLUG_SPLIT_REGEX).filter { it.isNotEmpty() }.joinToString("") { part ->
		part.replaceFirstChar { it.uppercaseChar() }
	}
	return if (pascal.isEmpty()) null else "$TEST_SUITE_TASK_PREFIX$pascal"
}

private fun isTestNgSuiteFile(file: File): Boolean = SUITE_OPEN_TAG_REGEX.containsMatchIn(readPrefix(file, 4096))

private fun testSuiteTaskNameFromMatchedFile(fileName: String, glob: String): String? {
	val prefix = glob.substringBefore('*', "")
	val suffix = glob.substringAfterLast('*', "")
	return testSuiteTaskNameFromSlug(fileName.removePrefix(prefix).removeSuffix(suffix).removePrefix("testng-"))
}

/// Derives an opt-in Gradle task name (`testSuite<PascalSlug>`) from a suite filename matching `pattern` (e.g. `*.xml` or `testng-*.xml`).
internal fun testSuiteTaskName(fileName: String, pattern: String = ReactorConfig.DEFAULT_TEST_SUITE_PATTERN): String? {
	val glob = pattern.substringAfterLast('/').trim()
	if (glob.isEmpty() || !globToRegex(glob).matches(fileName)) return null
	return testSuiteTaskNameFromMatchedFile(fileName, glob)
}

/// Discovers sibling TestNG suite files matching `patterns` relative to `baseDir` (excluding `defaultSuite` and non-TestNG XML files).
internal fun discoverTestSuiteFiles(baseDir: File, patterns: List<String>, defaultSuite: File?): List<Pair<String, File>> {
	val canonicalDefault = defaultSuite?.canonicalFile
	val discovered = LinkedHashMap<String, File>()
	patterns.forEach { raw ->
		val normalized = raw.trim().replace('\\', '/')
		if (normalized.isEmpty()) return@forEach
		val slash = normalized.lastIndexOf('/')
		val dir = if (slash >= 0) baseDir / normalized.substring(0, slash) else baseDir
		val fileGlob = if (slash >= 0) normalized.substring(slash + 1) else normalized
		if (!dir.isDirectory || fileGlob.isEmpty()) return@forEach
		val regex = globToRegex(fileGlob)
		dir.childFiles { it.canonicalFile != canonicalDefault && regex.matches(it.name) && isTestNgSuiteFile(it) }.forEach { file ->
			val taskName = testSuiteTaskNameFromMatchedFile(file.name, fileGlob) ?: return@forEach
			discovered.putIfAbsent(taskName, file)
		}
	}
	return discovered.toList()
}

/// Registers an opt-in verification `Test` task backed by the module's `test` source set without wiring it into `test` or `check`.
internal fun Project.registerOptInTestTask(taskName: String, taskDescription: String, configure: Test.() -> Unit) {
	if (tasks.findByName(taskName) != null) return
	val testSourceSet = extensions.getByType(SourceSetContainer::class.java).named("test")
	tasks.register(taskName, Test::class.java) {
		group = "verification"
		description = taskDescription
		testClassesDirs = testSourceSet.get().output.classesDirs
		classpath += testSourceSet.get().runtimeClasspath
		configure()
	}
}

/// Configures TestNG listeners, report directory, optional parallelism, and extra options on a `Test` task.
internal fun Test.configureTestNg(
	reportsEnabled: Boolean,
	outputSubdir: String? = name,
	parallelism: TestNgSuiteParallelism? = null,
	extra: TestNGOptions.() -> Unit = {}
) {
	val reportPath = if (outputSubdir == null) "reports/testng" else "reports/testng/$outputSubdir"
	useTestNG {
		useDefaultListeners = reportsEnabled
		outputDirectory = project.layout.buildDirectory.dir(reportPath).file
		parallelism?.parallel?.let { parallel = it }
		parallelism?.threadCount?.let { threadCount = it }
		extra()
	}
}

/// Merges layered list values from most-specific to least-specific: leading `+` appends to the parent layer, bare values replace, and blank/`none` clears.
internal fun mergeScopedList(layers: List<String>, defaultItems: List<String> = emptyList(), parser: (String) -> List<String>): List<String> {
	if (layers.isEmpty()) return defaultItems
	val appended = mutableListOf<List<String>>()
	for (raw in layers) {
		val trimmed = raw.trim()
		if (trimmed.startsWith("+")) {
			appended += parser(trimmed.removePrefix("+"))
		} else {
			val base = trimmed.nonNoneOrNull()?.let(parser).orEmpty()
			return (base + appended.asReversed().flatten()).distinct()
		}
	}
	return (defaultItems + appended.asReversed().flatten()).distinct()
}

/// Reactor configuration loaded from reactor property layers, overridable with -D / -P, with universal `<key>.<module>[.<task>]` scoping.
class ReactorConfig(
	private val values: Map<String, String>,
	private val fileValues: Map<String, String> = values,
	private val baseValues: Map<String, String> = fileValues,
	private val profileValues: Map<String, String> = emptyMap(),
	private val profileModuleValues: Map<String, Map<String, String>> = emptyMap(),
	private val cliKeys: Set<String> = emptySet(),
	private val scopeModule: String? = null,
	private val scopeTask: String? = null
) {
	fun forModule(moduleName: String?): ReactorConfig =
		if (moduleName == scopeModule && scopeTask == null) this
		else ReactorConfig(values, fileValues, baseValues, profileValues, profileModuleValues, cliKeys, moduleName, null)

	fun forTask(taskName: String?): ReactorConfig =
		if (taskName == scopeTask) this
		else ReactorConfig(values, fileValues, baseValues, profileValues, profileModuleValues, cliKeys, scopeModule, taskName)

	/// Ordered candidate `(resolvedKey, rawValue)` layers for `baseKey` using specificity-first precedence:
	/// `(mod, task)` [CLI > profile > file] > `(mod)` [CLI > profile > file] > `(global)` [CLI > profile > file].
	private fun lookupLayers(baseKey: String): List<Pair<String, String>> = buildList {
		fun addScope(key: String, modKey: String?) {
			if (key in cliKeys) values[key]?.let { add(key to it) }
			if (scopeModule != null && modKey != null) profileModuleValues[scopeModule]?.get(modKey)?.let { add(key to it) }
			profileValues[key]?.let { add(key to it) }
			val fileVal = if (key in cliKeys) fileValues[key] else values[key]
			fileVal?.let { add(key to it) }
		}
		if (scopeModule != null && scopeTask != null) addScope("$baseKey.$scopeModule.$scopeTask", "$baseKey.$scopeTask")
		if (scopeModule != null) addScope("$baseKey.$scopeModule", baseKey)
		addScope(baseKey, null)
	}

	private fun resolveEntry(key: String): Pair<String, String>? = lookupLayers(key).firstOrNull()

	fun value(key: String, default: String = ""): String = rawValue(key) ?: default

	fun rawValue(key: String): String? = resolveEntry(key)?.second

	fun fileValue(key: String): String? {
		val candidates = buildList {
			if (scopeModule != null && scopeTask != null) add("$key.$scopeModule.$scopeTask")
			if (scopeModule != null) add("$key.$scopeModule")
			add(key)
		}
		return candidates.firstOrNull { fileValues.containsKey(it) }?.let { fileValues[it].trimmedOrNull() }
	}

	/// Reactor name before any `gradle.view.properties` `<slug>-view` override.
	val baseReactorName: String? get() = baseValues[KEY_NAME].trimmedOrNull() ?: this[KEY_NAME]

	operator fun get(key: String): String? = rawValue(key).trimmedOrNull()

	fun trimmed(key: String, default: String = ""): String = this[key] ?: default

	fun hasKey(key: String): Boolean = resolveEntry(key) != null

	fun allValues(): Map<String, String> = LinkedHashMap<String, String>(values.size + profileValues.size).apply {
		putAll(this@ReactorConfig.values)
		profileValues.forEach { (k, v) -> if (k !in cliKeys) put(k, v) }
		val mod = scopeModule ?: return@apply
		val suffix = ".$mod"
		val baseKeys = buildSet {
			keys.forEach { if (it.endsWith(suffix) && it.length > suffix.length) add(it.removeSuffix(suffix)) }
			profileModuleValues[mod]?.keys?.forEach(::add)
		}
		baseKeys.forEach { baseKey -> rawValue(baseKey)?.let { put(baseKey, it) } }
	}

	private fun scopedList(key: String, default: String, parser: (String) -> List<String>): List<String> =
		mergeScopedList(lookupLayers(key).map { it.second }, if (default.isEmpty()) emptyList() else parser(default), parser)

	fun csvList(key: String, default: String = ""): List<String> = scopedList(key, default, ::parseCsvList)

	fun whitespaceArgs(key: String, default: String = ""): List<String> = scopedList(key, default, ::parseWhitespaceArgs)

	fun configuredReleaseTagFormat(): String? = this[KEY_RELEASE_TAG_FORMAT]

	fun strictBoolean(key: String): Boolean? {
		val (resolvedKey, raw) = resolveEntry(key) ?: return null
		val trimmed = raw.trimmedOrNull() ?: return null
		return parseStrictBoolean(trimmed, resolvedKey, "expected 'true' or 'false' in gradle/reactor.properties or -P$resolvedKey=...")
	}

	fun boolean(key: String, default: Boolean = false): Boolean = strictBoolean(key) ?: default

	fun optionalDuration(key: String): Duration? =
		resolveEntry(key)?.let { (resolvedKey, raw) -> parseOptionalReactorDuration(raw, resolvedKey) }

	fun optionalBoundedInt(key: String, min: Int = 1): Int? =
		resolveEntry(key)?.let { (resolvedKey, raw) -> raw.nonNoneOrNull()?.let { parseBoundedInt(it, resolvedKey, min = min) } }

	/// Resolves the effective timeout for `(moduleName, taskName)` (`none` or blank returns `null`).
	fun resolveTestTimeout(moduleName: String, taskName: String): Duration? =
		forModule(moduleName).forTask(taskName).optionalDuration(KEY_TEST_TIMEOUT)

	/// Resolves effective JVM flags for `(moduleName, taskName)` (`+` appends, bare replaces, `none` or blank clears).
	fun resolveTestJvmArgs(moduleName: String, taskName: String): List<String> =
		forModule(moduleName).forTask(taskName).whitespaceArgs(KEY_TEST_JVM_ARGS)

	/// Resolves effective Gradle `maxParallelForks` for `(moduleName, taskName)` (`none` or blank leaves Gradle default).
	fun resolveTestMaxParallelForks(moduleName: String, taskName: String): Int? =
		forModule(moduleName).forTask(taskName).optionalBoundedInt(KEY_TEST_MAX_PARALLEL_FORKS, min = 1)

	/// Allowed custom task names for `moduleName` (`null` means all custom tasks are allowed via `true`; empty set means none).
	fun allowedCustomTasks(moduleName: String): Set<String>? {
		val scoped = forModule(moduleName)
		val raw = scoped[KEY_MODULE_ALLOW_CUSTOM_TASKS] ?: return emptySet()
		if (raw.equals("true", ignoreCase = true)) return null
		if (raw.equals("false", ignoreCase = true)) return emptySet()
		return scoped.csvList(KEY_MODULE_ALLOW_CUSTOM_TASKS).toSet()
	}

	/// Excluded TestNG groups or JUnit 5 tags for `:test` on `moduleName` (`+` appends to global, bare replaces, `none`/blank clears).
	fun excludedTestGroups(moduleName: String): List<String> = forModule(moduleName).csvList(KEY_TEST_EXCLUDE_GROUPS)

	/// Auto-discovery glob pattern(s) for sibling TestNG suites on `moduleName` (`+` appends, bare replaces, blank/`none` disables).
	fun testSuitePatterns(moduleName: String): List<String> = forModule(moduleName).csvList(KEY_TEST_SUITE_PATTERN, DEFAULT_TEST_SUITE_PATTERN)

	/// Named opt-in suites declared via `reactor.test.suites.<name>=...` or `reactor.test.suites.<module>.<name>=...` (per-module overrides global; blank/`none` disables).
	fun configuredTestSuites(moduleName: String): Map<String, Pair<String, Boolean>> = LinkedHashMap<String, Pair<String, Boolean>>().apply {
		fun applyLayer(source: Map<String, String>, prefix: String, moduleScoped: Boolean) {
			source.forEach { (key, raw) ->
				if (!key.startsWith(prefix)) return@forEach
				val suffix = key.removePrefix(prefix)
				if ('.' in suffix) return@forEach
				val taskName = testSuiteTaskNameFromSlug(suffix) ?: fail("Invalid suite name '$suffix' in property '$key'.")
				val spec = raw.nonNoneOrNull()
				if (spec == null) remove(taskName) else this[taskName] = spec to moduleScoped
			}
		}
		val fileGlobal = this@ReactorConfig.values.filterKeys { it !in cliKeys }
		val cliOnly = this@ReactorConfig.values.filterKeys { it in cliKeys }
		applyLayer(fileGlobal, KEY_TEST_SUITES_PREFIX, false)
		applyLayer(profileValues, KEY_TEST_SUITES_PREFIX, false)
		applyLayer(cliOnly, KEY_TEST_SUITES_PREFIX, false)
		val modPrefix = "$KEY_TEST_SUITES_PREFIX$moduleName."
		applyLayer(fileGlobal, modPrefix, true)
		applyLayer(profileValues, modPrefix, true)
		profileModuleValues[moduleName]?.let { applyLayer(it, KEY_TEST_SUITES_PREFIX, true) }
		applyLayer(cliOnly, modPrefix, true)
	}

	fun ignoredDirs(): Set<String> = csvList(KEY_IGNORED_DIRS, reactorIgnoredDirectories.csv(",")).toSet()

	val buildDir: String get() = value(KEY_BUILD_DIR, DEFAULT_BUILD_DIR)
	val basePackage: String get() = value(KEY_BASE_PACKAGE, DEFAULT_BASE_PACKAGE)
	val manifestDir: String get() = value(KEY_MANIFEST_DIR, DEFAULT_MANIFEST_DIR)
	val docsTemplatesDir: String get() = value(KEY_DOCS_TEMPLATES_DIR, DEFAULT_DOCS_TEMPLATES_DIR)
	val docsOutputDir: String get() = value(KEY_DOCS_OUTPUT_DIR, DEFAULT_DOCS_OUTPUT_DIR)
	val docsLinkMode: String get() = value(KEY_DOCS_LINK_MODE, DEFAULT_DOCS_LINK_MODE)
	val docsScmBranch: String get() = value(KEY_DOCS_SCM_BRANCH, DEFAULT_DOCS_SCM_BRANCH)
	val testSuite: String get() = value(KEY_TEST_SUITE, FILE_DEFAULT_TESTNG_SUITE)
	val scmUrl: String get() = value(KEY_SCM_URL)
	val binaryDeps: String? get() = this[KEY_DEPS_BINARY]
	val group: String? get() = this[KEY_GROUP]
	val view: String? get() = this[KEY_VIEW]
	val profile: String? get() = this[KEY_PROFILE]
	val viewsRoot: String? get() = this[KEY_VIEWS_ROOT]
	val modulesDir: String get() = value(KEY_MODULES_DIR, "..")
	val versionQualifier: String get() = value(KEY_VERSION_QUALIFIER)
	val profileLocked: Boolean get() = parseOptionalBoolean(rawValue(KEY_PROFILE_LOCK), KEY_PROFILE_LOCK)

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
		const val KEY_VIEW_AUTO = "reactor.view.auto"
		const val KEY_IGNORED_DIRS = "reactor.ignored.dirs"
		const val KEY_NESTED_BUILDS = "reactor.nested.builds"
		const val KEY_CATALOG_FILE = "reactor.catalog.file"
		const val KEY_TARGET_JDK = "reactor.target.jdk"
		const val KEY_BASELINE_JDK = "reactor.baseline.jdk"
		const val KEY_JAVA_COMPILER_ARGS = "reactor.java.compiler.args"
		const val KEY_JAVA_AUTOMATIC_MODULE_NAME = "reactor.java.automatic-module-name"
		const val KEY_JAVADOC_STRICT = "reactor.javadoc.strict"
		const val KEY_OSGI_ENABLED = "reactor.osgi.enabled"
		const val KEY_OSGI_EXPORT = "reactor.osgi.export"
		const val KEY_OSGI_IMPORT = "reactor.osgi.import"
		const val KEY_OSGI_DESCRIPTION = "reactor.osgi.description"
		const val KEY_DEPS_API = "reactor.dependencies.api"
		const val KEY_DEPS_IMPLEMENTATION = "reactor.dependencies.implementation"
		const val KEY_DEPS_COMPILE_ONLY = "reactor.dependencies.compile-only"
		const val KEY_DEPS_TEST_IMPLEMENTATION = "reactor.dependencies.test-implementation"
		const val KEY_DEPS_TEST_RUNTIME_ONLY = "reactor.dependencies.test-runtime-only"
		const val KEY_VERSION_QUALIFIER = "reactor.version.qualifier"
		const val KEY_VERSION_TAG_BASED = "reactor.version.tag-based"
		const val KEY_VERSION_INITIAL = "reactor.version.initial"
		const val KEY_VERSION_FORMAT_TAG = "reactor.version.format.tag"
		const val KEY_VERSION_FORMAT_UNTAGGED = "reactor.version.format.untagged"
		const val KEY_VERSION_FORMAT_REVISION = "reactor.version.format.revision"
		const val KEY_VERSION_FORMAT_INTERNAL = "reactor.version.format.internal"
		const val KEY_VERSION_FORMAT_QUALIFIED = "reactor.version.format.qualified"
		const val KEY_RELEASE_TAG_FORMAT = "reactor.release.tag.format"
		const val KEY_RELEASE_PREPARE_TASKS = "reactor.release.prepare.tasks"
		const val KEY_RELEASE_PREPARE_ROOT_TASKS = "reactor.release.prepare.tasks.root"
		const val KEY_RELEASE_REQUIRE_OSS = "reactor.release.require-oss"
		const val KEY_SCM_URL = "reactor.scm.url"
		const val KEY_SCM_CONNECTION = "reactor.scm.connection"
		const val KEY_SCM_DEV_CONNECTION = "reactor.scm.developer.connection"
		const val KEY_SCM_MONOREPO = "reactor.scm.monorepo"
		const val KEY_VENDOR_URL = "reactor.vendor.url"
		const val KEY_VENDOR_NAME = "reactor.vendor.name"
		const val KEY_LICENSE_NAME = "reactor.license.name"
		const val KEY_LICENSE_URL = "reactor.license.url"
		const val KEY_DEVELOPER_ID = "reactor.developer.id"
		const val KEY_DEVELOPER_NAME = "reactor.developer.name"
		const val KEY_DEVELOPERS = "reactor.developers"
		const val KEY_DESCRIPTION_PREFIX = "reactor.description.prefix"
		const val KEY_MANIFEST_DIR = "reactor.publish.manifest.dir"
		const val KEY_PUBLISH_TASKS = "reactor.publish.tasks"
		const val KEY_PUBLISH_REQUIRE_TAG = "reactor.publish.require-tag"
		const val KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW = "reactor.publish.require-release-tag-view"
		const val KEY_PUBLISH_ALLOW_PRERELEASE = "reactor.publish.allow-prerelease"
		const val KEY_PUBLISH_RECORD_MANIFEST = "reactor.publish.record-manifest"
		const val KEY_PUBLISH_SIGN = "reactor.publish.sign"
		const val KEY_PUBLISH_TEST_FIXTURES = "reactor.publish.test-fixtures"
		const val KEY_PUBLISH_INTERNAL_LOCAL = "reactor.publish.internal-local"
		const val KEY_PUBLISH_POM_OPTIONAL = "reactor.publish.pom-optional"
		const val KEY_BOM_AUTO_INCLUDE = "reactor.bom.auto-include"
		const val KEY_EXPORT_CHECK_DOCS = "reactor.export.check-docs"
		const val KEY_TEST_FRAMEWORK = "reactor.test.framework"
		const val KEY_TEST_SUITE = "reactor.test.suite"
		const val KEY_TEST_SUITE_PATTERN = "reactor.test.suite-pattern"
		const val KEY_TEST_SUITES_PREFIX = "reactor.test.suites."
		const val KEY_TEST_GROUPS = "reactor.test.groups"
		const val KEY_TEST_EXCLUDE_GROUPS = "reactor.test.exclude-groups"
		const val KEY_TEST_REQUIRE_SUITE = "reactor.test.require-suite"
		const val KEY_TEST_USE_BUILD_JDK = "reactor.test.use-build-jdk"
		const val KEY_PRIVATE_TEST_ROOT = "reactor.test.private.root"
		const val KEY_PRIVATE_TEST_SUFFIX = "reactor.test.private.suffix"
		const val KEY_PRIVATE_TEST_DIR = "reactor.test.private.dir"
		const val KEY_PRIVATE_TEST_SUITE = "reactor.test.private.suite"
		const val KEY_PRIVATE_TEST_DIR_PREFIX = "$KEY_PRIVATE_TEST_DIR."
		const val KEY_PRIVATE_TEST_SUITE_PREFIX = "$KEY_PRIVATE_TEST_SUITE."
		const val KEY_TEST_TIMEOUT = "reactor.test.timeout"
		const val KEY_TEST_REPORTS = "reactor.test.reports"
		const val KEY_TEST_STRICT = "reactor.test.strict"
		const val KEY_TEST_REQUIRE_EXECUTED = "reactor.test.require-executed"
		const val KEY_TEST_FORWARD_PROPERTIES = "reactor.test.forward-properties"
		const val KEY_TEST_JVM_ARGS = "reactor.test.jvm-args"
		const val KEY_TEST_MAX_PARALLEL_FORKS = "reactor.test.max-parallel-forks"
		const val KEY_TEST_MAX_HEAP = "reactor.test.max-heap"
		const val KEY_MODULE_FORBID_CUSTOM_TASKS = "reactor.module.forbid-custom-tasks"
		const val KEY_MODULE_ALLOW_CUSTOM_TASKS = "reactor.module.allow-custom-tasks"
		const val KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX = "$KEY_MODULE_ALLOW_CUSTOM_TASKS."
		const val KEY_JMH_ENABLED = "reactor.jmh.enabled"
		const val KEY_JMH_EXTEND_TEST_CLASSPATH = "reactor.jmh.extend-test-classpath"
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
		const val DEFAULT_JACOCO_VERSION = "0.8.16"
		const val DEFAULT_PMD_VERSION = "7.24.0"
		const val DEFAULT_JMH_VERSION = "1.37"
		const val DEFAULT_JAVA_VERSION = 27
		const val CATALOG_LIBS = "libs"
		const val CATALOG_RELEASE = "release"
		const val CONFIG_OPTIONAL_IMPLEMENTATION = "reactorOptionalImplementation"
		const val CONFIG_OPTIONAL_API = "reactorOptionalApi"
		const val CONFIG_BOM_PLATFORM = "reactorBomPlatform"
		const val EXTRA_BOM_EXCLUDES = "reactor.bom.excludes"
		const val DEFAULT_TEST_SUITE_PATTERN = "*.xml"
		const val EXTRA_STANDARD_CONVENTIONS_APPLIED = "org.jbax.standardConventions.applied"
		const val EXTRA_PUBLISHING_CONFIGURED = "org.jbax.reactorPublishing.configured"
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

internal operator fun File.div(child: String): File = File(this, child)
internal val File.buildFile: File get() = this / ReactorConfig.FILE_BUILD
internal val File.settingsFile: File get() = this / ReactorConfig.FILE_SETTINGS
internal val File.gradlePropsFile: File get() = this / ReactorConfig.FILE_GRADLE_PROPS
internal val File.viewPropsFile: File get() = this / ReactorConfig.FILE_VIEW_PROPS
internal val File.viewManifestFile: File get() = this / ReactorConfig.FILE_VIEW_MANIFEST
internal val File.releaseManifestFile: File get() = this / ReactorConfig.FILE_RELEASE_MANIFEST
internal val File.moduleInfoFile: File get() = this / ReactorConfig.FILE_MODULE_INFO
internal val File.modulesDir: File get() = this / ReactorConfig.DIR_MODULES
internal val File.testsDir: File get() = this / ReactorConfig.DIR_TESTS
internal val File.buildLogicDir: File get() = this / ReactorConfig.DIR_BUILD_LOGIC
internal val File.gradleDir: File get() = this / ReactorConfig.DIR_GRADLE
internal val File.gitDir: File get() = this / ReactorConfig.DIR_GIT
internal fun File.refreshHookFile(slug: String): File = this / "${ReactorConfig.DIR_VIEW_REFRESH}/$slug.${ReactorConfig.FILE_SETTINGS}"

/// Machine-local settings files an extension directory may carry next to its `*.gradle.kts` scripts.
internal val localReactorPropertyFileName = "reactor.local.properties"
internal val localReactorProfilesFileName = "profiles.local.properties"
internal val reactorPropertyFileNames = listOf("gradle/reactor.common.properties", "gradle/reactor.properties", "gradle/$localReactorPropertyFileName", ReactorConfig.FILE_GRADLE_PROPS, ReactorConfig.FILE_VIEW_PROPS)

/// Property layers a nested build inherits from `../<reactor.build.dir>/gradle` when its own root has no `build-logic`.
private val inheritedReactorPropertyFileNames = listOf("reactor.common.properties", "reactor.properties")

fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/// Trimmed string, or `null` when null, blank, or equal to `none` (case-insensitive).
internal fun String?.nonNoneOrNull(): String? = trimmedOrNull()?.takeUnless { it.equals("none", ignoreCase = true) }

internal val Property<String>.text: String? get() = orNull.trimmedOrNull()
internal fun Property<String>.textOr(default: String): String = text ?: default
internal fun Property<String>.requireText(message: String): String = text ?: fail(message)
internal val Property<Boolean>.isTrue: Boolean get() = getOrElse(false)

@get:JvmName("dirFile") internal val Provider<Directory>.file: File get() = get().asFile
@get:JvmName("dirCanonical") internal val Provider<Directory>.canonical: File get() = get().asFile.canonicalFile
@get:JvmName("regFile") internal val Provider<RegularFile>.file: File get() = get().asFile

internal fun Map<String, String>.trimmed(key: String): String? = this[key].trimmedOrNull()
internal fun Project.prop(name: String): String? = findProperty(name)?.toString().trimmedOrNull()
internal fun fail(message: String): Nothing = throw GradleException(message)
internal fun failMissingSetting(key: String, context: String, example: String, cliHint: String = "-P$key=..."): Nothing = fail("Missing required setting '$key' for $context. Configure it in gradle/reactor.properties (e.g. $example) or pass $cliHint.")
internal fun Iterable<String>.csv(sep: String = ", "): String = joinToString(sep)
internal fun Iterable<File>.names(): List<String> = map { it.name }
internal fun Iterable<File>.namesCsv(): String = names().csv()
internal fun String.utf8Bytes(): ByteArray = toByteArray(Charsets.UTF_8)
internal fun InputStream.readUtf8(): String = bufferedReader(Charsets.UTF_8).use { it.readText() }
internal val File.unixPath: String get() = invariantSeparatorsPath
internal fun File.ifFile(): File? = takeIf { it.isFile }
internal fun File.ifDir(): File? = takeIf { it.isDirectory }
internal fun File.ensureDir(): File = apply { Files.createDirectories(toPath()) }
internal fun File.readUtf8(): String = readText(Charsets.UTF_8)
internal fun File.readUtf8Lines(): List<String> = readLines(Charsets.UTF_8)
internal val File.childFiles: List<File> get() = listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.name }
internal val File.childDirs: List<File> get() = listFiles()?.filter { it.isDirectory }.orEmpty().sortedBy { it.name }
internal fun File.childFiles(predicate: (File) -> Boolean): List<File> = childFiles.filter(predicate)
internal fun File.childDirs(predicate: (File) -> Boolean): List<File> = childDirs.filter(predicate)
internal fun File.copyFileTo(target: File): File = target.also { it.parentFile?.ensureDir(); Files.copy(toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING) }
internal fun sortedPropertiesKey(props: Map<String, String>): String = props.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
internal fun systemPropertiesKey(predicate: (String) -> Boolean): String = System.getProperties().stringPropertyNames().filter(predicate).sorted().joinToString(";") { "$it=${System.getProperty(it)}" }

fun parseCsvList(raw: String): List<String> = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

fun parseCsvSet(raw: String): Set<String> = parseCsvList(raw).toSet()

fun parseWhitespaceArgs(raw: String): List<String> = raw.trimmedOrNull()?.split(WHITESPACE_REGEX).orEmpty()

/// Parses an integer constrained to `[min, max]`, throwing `GradleException` with `label` on error.
internal fun parseBoundedInt(raw: String, label: String, min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): Int {
	val parsed = raw.trim().toIntOrNull() ?: fail("Invalid $label '$raw'; expected an integer.")
	if (parsed < min || parsed > max) {
		val bounds = when {
			min == 1 && max == Int.MAX_VALUE -> "a positive integer"
			max == Int.MAX_VALUE -> ">= $min"
			else -> "in $min..$max"
		}
		fail("Invalid $label '$raw'; expected $bounds.")
	}
	return parsed
}

fun expandHomePath(path: String): String = if (path == "~" || path.startsWith("~/") || path.startsWith("~\\")) System.getProperty("user.home") + path.removePrefix("~") else path

fun resolvePath(baseDir: File, path: String): File = File(expandHomePath(path)).let { if (it.isAbsolute) it else baseDir / it.path }

fun parseStrictBoolean(raw: Any?, source: String, hint: String = "expected Boolean or 'true'/'false'"): Boolean = when (raw) {
	is Boolean -> raw
	is String -> when (raw.trim().lowercase()) {
		"true" -> true
		"false" -> false
		else -> fail("Invalid boolean for '$source': '$raw' ($hint).")
	}
	else -> fail("Invalid boolean for '$source': '$raw' ($hint).")
}

/// Parses an optional boolean setting, defaulting to `false` when null or blank.
internal fun parseOptionalBoolean(raw: String?, source: String): Boolean = raw.trimmedOrNull()?.let { parseStrictBoolean(it, source, "expected true or false") } ?: false
internal fun Map<String, String>.optionalBoolean(key: String): Boolean = parseOptionalBoolean(this[key], key)

/// Strips a trailing `# ...` comment from a property value line.
internal fun stripInlineComment(raw: String): String {
	val trimmed = raw.trim()
	if (trimmed.startsWith("#")) return ""
	for (i in 1 until trimmed.length) {
		if (trimmed[i] == '#' && trimmed[i - 1].isWhitespace()) return trimmed.substring(0, i).trimEnd()
	}
	return trimmed
}

/// Converts a `*`/`?` wildcard glob into an anchored regular expression.
internal fun globToRegex(glob: String): Regex {
	val sb = StringBuilder("^")
	for (ch in glob) {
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

/// Normalizes CRLF and CR line endings to LF.
internal fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace("\r", "\n")

/// Splits LF-normalized `text` into lines, ignoring a single trailing newline and returning empty for blank-newline text.
internal fun splitNormalizedLines(text: String): List<String> {
	if (text.isEmpty()) return emptyList()
	val stripped = text.trimEnd('\n')
	return if (stripped.isEmpty()) emptyList() else stripped.split('\n')
}

/// Splits `text` into trimmed non-empty lines, optionally skipping lines starting with `ignoreCommentPrefix`.
internal fun String.nonBlankLines(ignoreCommentPrefix: String? = null): List<String> =
	lineSequence().map { it.trim() }.filter { it.isNotEmpty() && (ignoreCommentPrefix == null || !it.startsWith(ignoreCommentPrefix)) }.toList()

/// Escapes and double-quotes a TOML/JSON basic string literal.
internal fun quoteStringLiteral(value: String): String = buildString {
	append('"')
	for (ch in value) {
		when (ch) {
			'\\' -> append("\\\\")
			'"' -> append("\\\"")
			'\n' -> append("\\n")
			'\r' -> append("\\r")
			'\t' -> append("\\t")
			else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
		}
	}
	append('"')
}

/// Removes `/* ... */` and `// ...` comments from Java or Kotlin source.
internal fun stripJavaComments(source: String): String = lineCommentPattern.replace(blockCommentPattern.replace(source, ""), "")

/// Reads a UTF-8 file trimmed, or returns `null` if absent, blank, or unreadable.
internal fun readTrimmedOrNull(file: File): String? = file.ifFile()?.let { runCatching { it.readUtf8().trimmedOrNull() }.getOrNull() }

/// Reads up to `maxBytes` of UTF-8 text from `file`, returning `""` on error or when absent.
internal fun readPrefix(file: File, maxBytes: Int): String = runCatching {
	if (!file.isFile) return ""
	FileInputStream(file).use { input ->
		val buf = ByteArray(maxBytes)
		val read = input.read(buf)
		if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
	}
}.getOrDefault("")

/// Reads a UTF-8 classpath resource relative to `owner`, throwing `GradleException` when missing.
internal fun readClasspathResourceText(owner: Class<*>, path: String, missingMessage: String): String = owner.getResourceAsStream(path)?.readUtf8() ?: fail(missingMessage)

/// Reads raw bytes of a classpath resource relative to `owner`, throwing `GradleException` when missing.
internal fun readClasspathResourceBytes(owner: Class<*>, path: String, missingMessage: String): ByteArray =
	(owner.getResourceAsStream(path) ?: owner.classLoader?.getResourceAsStream(path.removePrefix("/")))?.use { it.readBytes() } ?: fail(missingMessage)

/// Parses an ISO-8601 offset timestamp or instant, returning `null` when absent or malformed.
internal fun parseIsoTimestampOrNull(raw: String?): Instant? {
	val text = raw.trimmedOrNull() ?: return null
	return runCatching { OffsetDateTime.parse(text).toInstant() }.recoverCatching { Instant.parse(text) }.getOrNull()
}

/// Formats `bytes` as lowercase hexadecimal.
internal fun toHexString(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/// Returns the lowercase SHA-256 hex digest of UTF-8 `text`.
internal fun sha256Hex(text: String): String = toHexString(java.security.MessageDigest.getInstance("SHA-256").digest(text.utf8Bytes()))

/// Writes UTF-8 `content` to this file, creating parent directories if needed.
internal fun File.writeUtf8(content: String): File = apply { parentFile?.ensureDir(); writeText(content, Charsets.UTF_8) }

/// Fails with `<label> already exists: <path>` when this file or directory already exists.
internal fun File.requireAbsent(label: String, pathText: String = path) {
	if (exists()) fail("$label already exists: $pathText")
}

/// Moves `source` to `target` replacing any existing target, falling back to non-atomic move across filesystems.
internal fun moveFileAtomically(source: Path, target: Path) {
	try {
		Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
	} catch (_: AtomicMoveNotSupportedException) {
		Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
	}
}

/// Writes `bytes` to a sibling temp file and replaces `target` atomically when supported.
internal fun writeFileAtomically(target: File, bytes: ByteArray): File {
	target.parentFile?.ensureDir()
	val tmp = File(target.parentFile, "${target.name}.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
	tmp.writeBytes(bytes)
	moveFileAtomically(tmp.toPath(), target.toPath())
	return target
}

/// Writes UTF-8 `content` atomically to `target`.
internal fun writeFileAtomically(target: File, content: String): File = writeFileAtomically(target, content.utf8Bytes())

/// Returns this file's invariant path relative to `baseDir`, or its canonical path when outside `baseDir`.
internal fun File.invariantRelativePath(baseDir: File): String {
	val canonicalBase = baseDir.canonicalFile
	val canonicalFile = canonicalFile
	return if (canonicalFile.toPath().startsWith(canonicalBase.toPath())) canonicalFile.relativeTo(canonicalBase).unixPath else canonicalFile.unixPath
}

/// Returns the forward-slash relative path from this directory to `target`.
internal fun File.relativeUnixPathTo(target: File): String = canonicalFile.toPath().relativize(target.canonicalFile.toPath()).toString().replace('\\', '/')

/// True when the current JVM runs on Windows.
internal fun isWindowsOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean = osName.startsWith("windows", ignoreCase = true)

/// OS-aware Gradle wrapper executable inside `dir`.
internal fun wrapperFile(dir: File): File = dir / if (isWindowsOs()) "gradlew.bat" else "gradlew"

private fun processBuilder(dir: File?, command: List<String>, gitEnv: Boolean, env: Map<String, String> = emptyMap()): ProcessBuilder =
	ProcessBuilder(command).apply {
		if (dir != null) directory(dir)
		if (gitEnv) { environment()["GIT_TERMINAL_PROMPT"] = "0"; environment()["GIT_EDITOR"] = "true" }
		if (env.isNotEmpty()) environment().putAll(env)
	}

/// Runs `command` in `dir` (optional), returning `(exitCode, combinedOutput)` (empty output when `inheritIo` is true). Fails on timeout when `timeoutSeconds > 0`.
fun runCommand(dir: File? = null, command: List<String>, inheritIo: Boolean = false, timeoutSeconds: Long = 0L, gitEnv: Boolean = false, env: Map<String, String> = emptyMap(), label: String = command.firstOrNull() ?: "command"): Pair<Int, String> {
	val builder = processBuilder(dir, command, gitEnv, env)
	if (inheritIo) {
		val proc = builder.inheritIO().start()
		if (timeoutSeconds > 0L && !proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { proc.destroyForcibly(); fail("${label}_TIMEOUT: process timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}") }
		return (if (timeoutSeconds > 0L) proc.exitValue() else proc.waitFor()) to ""
	}
	val process = builder.redirectErrorStream(true).start()
	val buf = StringBuilder()
	val reader = Thread {
		process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
			val chunk = CharArray(4096)
			while (true) { val n = r.read(chunk); if (n < 0) break; buf.append(chunk, 0, n) }
		}
	}.apply { isDaemon = true; start() }
	if (timeoutSeconds > 0L) {
		if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { process.destroyForcibly(); reader.join(2000L); fail("${label}_TIMEOUT: process timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}") }
		reader.join(5000L)
		return process.exitValue() to buf.toString()
	}
	val code = process.waitFor()
	reader.join()
	return code to buf.toString()
}

/// Runs `command` with separate stdout bytes and trimmed UTF-8 stderr, failing on timeout when `timeoutSeconds > 0`.
fun runCommandBytes(dir: File? = null, command: List<String>, timeoutSeconds: Long = 30L, gitEnv: Boolean = false, label: String = command.firstOrNull() ?: "command"): Triple<Int, ByteArray, String> {
	val proc = processBuilder(dir, command, gitEnv).redirectErrorStream(false).start()
	val stdoutBuf = ByteArrayOutputStream()
	val stderrBuf = ByteArrayOutputStream()
	fun drainAsync(stream: InputStream, buf: ByteArrayOutputStream): Thread = Thread { stream.use { it.copyTo(buf) } }.apply { isDaemon = true; start() }
	val stdoutThread = drainAsync(proc.inputStream, stdoutBuf)
	val stderrThread = drainAsync(proc.errorStream, stderrBuf)
	if (timeoutSeconds > 0L && !proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
		proc.destroyForcibly(); stdoutThread.join(2000L); stderrThread.join(2000L)
		fail("$label timed out after ${timeoutSeconds}s")
	}
	val code = if (timeoutSeconds > 0L) proc.exitValue() else proc.waitFor()
	stdoutThread.join(5000L); stderrThread.join(5000L)
	return Triple(code, stdoutBuf.toByteArray(), stderrBuf.toString(Charsets.UTF_8).trim())
}

/// Runs `command` and fails with `onFailure(exitCode, output)` when the exit code is non-zero.
fun runCommandOrFail(dir: File? = null, command: List<String>, inheritIo: Boolean = false, timeoutSeconds: Long = 0L, gitEnv: Boolean = false, env: Map<String, String> = emptyMap(), label: String = command.firstOrNull() ?: "command", onFailure: (Int, String) -> String = { code, out -> "$label failed with exit code $code${if (out.isBlank()) "" else ":\n$out"}" }): String {
	val (exitCode, output) = runCommand(dir, command, inheritIo, timeoutSeconds, gitEnv, env, label)
	if (exitCode != 0) fail(onFailure(exitCode, output))
	return output
}

/// Thread-safe get-or-compute cache entry stored on `extraProperties`.
@Suppress("UNCHECKED_CAST")
internal fun <T : Any> ExtensionAware.getOrPutExtra(key: String, compute: () -> T): T {
	val extra = extensions.extraProperties
	return synchronized(extra) {
		if (extra.has(key)) extra.get(key) as T
		else compute().also { extra.set(key, it) }
	}
}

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

/// Forwards a configured `sysProp[:ENV_VAR][=default]` entry into the forked test JVM.
fun Test.forwardConfiguredProperty(spec: String) {
	val eq = spec.indexOf('=')
	val left = if (eq >= 0) spec.substring(0, eq).trim() else spec.trim()
	val defaultValue = if (eq >= 0) spec.substring(eq + 1).trim() else null
	val colon = left.indexOf(':')
	val sysProp = (if (colon >= 0) left.substring(0, colon) else left).trim()
	val envVar = if (colon >= 0) left.substring(colon + 1).trimmedOrNull() else null
	if (sysProp.isEmpty()) return
	val value = System.getProperty(sysProp) ?: envVar?.let(System::getenv) ?: defaultValue ?: return
	systemProperty(sysProp, value)
	if (envVar != null) environment(envVar, value)
}

/// True when `keyword` (e.g. `spotbugs`, `cpd`) was requested on the CLI or by the active profile's `run` list.
fun Project.isExplicitStaticAnalysisRequested(keyword: String): Boolean {
	if (gradle.startParameter.taskNames.any { it.contains(keyword, ignoreCase = true) }) return true
	val activeProfile = resolveActiveProfileForProject(project) ?: return false
	return activeProfile.expandedRunTasks().any { it.contains(keyword, ignoreCase = true) }
}

/// Resolves the `libs.versions.toml` file from explicit `reactor.catalog.file`, this build's `gradle/`, `<modulesDir>/gradle/`, or a sibling reactor.
private fun Settings.catalogSearchDirs(): List<File> {
	val reactorBuildDirectory = reactorBuildDirectoryName()
	val modulesDir = getReactorSetting(ReactorConfig.KEY_MODULES_DIR)?.let { resolvePath(rootDir, it) }
	return buildList {
		add(rootDir.gradleDir)
		if (modulesDir != null) add(modulesDir.gradleDir)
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

internal fun readPropertiesFile(file: File): Map<String, String> {
	if (!file.isFile) return emptyMap()
	return Properties().apply { file.reader(Charsets.UTF_8).use { load(it) } }.entries.associate { (k, v) -> k.toString() to v.toString() }
}

private fun readReactorPropertyLayers(rootDir: File, buildDir: String? = null): Pair<MutableMap<String, String>, Map<String, String>> {
	val values = LinkedHashMap<String, String>()
	inheritedReactorGradleDirectory(rootDir, buildDir)?.let { base -> inheritedReactorPropertyFileNames.forEach { values.putAll(readPropertiesFile(base / it)) } }
	reactorPropertyFileNames.take(3).forEach { values.putAll(readPropertiesFile(rootDir / it)) }
	val gradleProps = readPropertiesFile(rootDir.gradlePropsFile)
	val viewProps = readPropertiesFile(rootDir.viewPropsFile)
	val extDirsLookup = LinkedHashMap(values).apply { putAll(gradleProps); putAll(viewProps) }
	mergeExtensionSettings(extensionLocalSettingsFiles(rootDir, extDirsLookup, localReactorPropertyFileName), values, "reactor")
	values.putAll(gradleProps)
	val baseValues = LinkedHashMap(values)
	values.putAll(viewProps)
	return values to baseValues
}

private fun readReactorPropertyFiles(rootDir: File, buildDir: String? = null): MutableMap<String, String> =
	readReactorPropertyLayers(rootDir, buildDir).first

/// `reactor.extensions.dir` entries resolved against the build root: declaration order, duplicates dropped, paths normalized so log and conflict messages are readable.
internal fun extensionDirectories(rootDir: File, values: Map<String, String>): List<File> =
	parseCsvList(values[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty()).map { resolvePath(rootDir, it).canonicalFile }.distinct()

/// Local settings files of `name` inside the configured extension directories, in declaration order.
internal fun extensionLocalSettingsFiles(rootDir: File, values: Map<String, String>, name: String): List<File> =
	extensionDirectories(rootDir, values).filter { it.isDirectory }.map { it / name }.filter { it.isFile }

/// Merges extension settings in declaration order and fails when two folders declare the same key with different values.
internal fun mergeExtensionSettings(files: List<File>, target: MutableMap<String, String>, label: String, valueTransform: (String) -> String = { it }) {
	val declared = LinkedHashMap<String, Pair<String, File>>()
	files.forEach { file ->
		readPropertiesFile(file).forEach { (key, rawValue) ->
			val value = valueTransform(rawValue)
			val previous = declared[key]
			if (previous != null && previous.first.trim() != value.trim()) {
				fail("Conflicting $label property '$key' in reactor.extensions.dir: '${previous.second.path}' sets '${previous.first}' but '${file.path}' sets '$value'. Keep one declaration across extension folders, or pass -P$key=<value> to override it for this run.")
			}
			declared[key] = value to file
			target[key] = value
		}
	}
}

/// Gradle directory of the neighbor reactor, or null when this build carries its own `build-logic`.
private fun inheritedReactorGradleDirectory(rootDir: File, buildDir: String?): File? =
	if (rootDir.buildLogicDir.isDirectory) null else resolvePath(rootDir, "../${buildDir.trimmedOrNull() ?: ReactorConfig.DEFAULT_BUILD_DIR}/gradle").ifDir()

internal fun cliReactorValue(projectProperties: Map<String, String>, key: String): String? = (projectProperties[key] ?: System.getProperty(key)).trimmedOrNull()

private fun isReactorConfigKey(key: String): Boolean = key.startsWith("reactor.") || key == "env" || key == "allow.secrets.in.repo"

private val PROFILE_SOURCE_KEYS = setOf(ReactorConfig.KEY_PROFILES_FILE, ReactorConfig.KEY_EXTENSIONS_DIR, ReactorConfig.KEY_EXTENSIONS_ENABLED)
private val PROFILE_PIN_KEYS = setOf(ReactorConfig.KEY_PROFILE, ReactorConfig.KEY_PROFILE_LOCK)
private val PROFILE_LOCKED_BASE_KEYS = setOf(ReactorConfig.KEY_TEST_TIMEOUT, ReactorConfig.KEY_MODULE_FORBID_CUSTOM_TASKS, ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS)

private fun forbidCliKeys(cliKeys: Set<String>, forbidden: Set<String>, matchPrefixes: Boolean = false, message: (String) -> String) {
	val tampered = cliKeys.filter { key ->
		if (matchPrefixes) forbidden.any { base -> key == base || key.startsWith("$base.") } else key in forbidden
	}.sorted()
	if (tampered.isNotEmpty()) throw profileLockedException(message(tampered.csv()))
}

private fun applyCliOverrides(target: MutableMap<String, String>, knownKeys: Set<String>, projectProperties: Map<String, String>) {
	System.getProperties().stringPropertyNames()
		.filter { it in knownKeys || isReactorConfigKey(it) }
		.forEach { target[it] = System.getProperty(it) }
	target.putAll(projectProperties)
}

private fun loadReactorConfig(
	rootDir: File,
	projectProperties: Map<String, String>,
	requestedTasks: List<String> = emptyList()
): ReactorConfig {
	val (values, baseValues) = readReactorPropertyLayers(rootDir, cliReactorValue(projectProperties, ReactorConfig.KEY_BUILD_DIR))
	val fileProfileName = values.trimmed(ReactorConfig.KEY_PROFILE).orEmpty()
	val fileProfileLocked = values.optionalBoolean(ReactorConfig.KEY_PROFILE_LOCK)
	if (fileProfileLocked && fileProfileName.isEmpty()) {
		fail("Invalid configuration: ${ReactorConfig.KEY_PROFILE_LOCK}=true requires ${ReactorConfig.KEY_PROFILE} to be set.")
	}
	val fileProfiles = loadReactorProfiles(rootDir, values, emptyMap(), applyCli = false)
	val defaultProfileLocked = fileProfileLocked || (fileProfileName.isNotEmpty() && fileProfiles[fileProfileName]?.locked == true)
	val invokedInFile = invokedProfileNames(requestedTasks, fileProfiles)
	val invokedLockedInFile = invokedInFile.firstOrNull { fileProfiles[it]?.locked == true }
	val fallbackDefaultLocked = fileProfileName.isEmpty() && invokedInFile.isEmpty() && fileProfiles[DEFAULT_PROFILE_NAME]?.locked == true

	val cliKeys = buildSet {
		addAll(projectProperties.keys)
		System.getProperties().stringPropertyNames().forEach { key ->
			if (isReactorConfigKey(key) || key in values || key.substringBefore('.') in fileProfiles) add(key)
		}
	}
	when {
		defaultProfileLocked -> forbidCliKeys(cliKeys, PROFILE_SOURCE_KEYS + PROFILE_PIN_KEYS) {
			"CLI override(s) $it are forbidden because this view's default profile '$fileProfileName' is locked."
		}
		invokedLockedInFile != null -> forbidCliKeys(cliKeys, PROFILE_SOURCE_KEYS) {
			"Profile '$invokedLockedInFile' is locked and forbids CLI override(s) $it."
		}
		fallbackDefaultLocked -> forbidCliKeys(cliKeys, PROFILE_SOURCE_KEYS + PROFILE_PIN_KEYS) {
			"Profile '$DEFAULT_PROFILE_NAME' is locked and forbids CLI override(s) $it."
		}
	}

	val fileValues = LinkedHashMap(values)
	val knownKeys = values.keys.toSet()
	val cliMap = LinkedHashMap<String, String>()
	applyCliOverrides(cliMap, knownKeys, projectProperties)
	values.putAll(cliMap)

	val profiles = loadReactorProfiles(rootDir, values, projectProperties)
	val activeProfile = resolveActiveProfile(profiles, values, requestedTasks)
	if (activeProfile != null) {
		val effectiveLocked = activeProfile.locked || defaultProfileLocked
		if (effectiveLocked) {
			val lockedPrefixes = buildSet {
				addAll(PROFILE_LOCKED_BASE_KEYS)
				addAll(activeProfile.propertyOverrides.keys)
				activeProfile.moduleOverrides.forEach { (mod, ov) ->
					ov.propertyOverrides.keys.forEach { add("$it.$mod") }
				}
			}
			forbidCliKeys(cliKeys, lockedPrefixes, matchPrefixes = true) {
				"Profile '${activeProfile.name}' is locked and forbids CLI override(s) $it."
			}
		} else {
			activeProfile.moduleOverrides.forEach { (mod, ov) ->
				if (ov.locked == true) {
					val modLockedPrefixes = (PROFILE_LOCKED_BASE_KEYS + ov.propertyOverrides.keys).mapTo(LinkedHashSet()) { "$it.$mod" }
					forbidCliKeys(cliKeys, modLockedPrefixes, matchPrefixes = true) {
						"Profile '${activeProfile.name}' (module ':$mod') is locked and forbids CLI override(s) $it."
					}
				}
			}
		}
	}
	return ReactorConfig(
		values = values,
		fileValues = fileValues,
		baseValues = baseValues,
		profileValues = activeProfile?.propertyOverrides.orEmpty(),
		profileModuleValues = activeProfile?.modulePropertyOverrides().orEmpty(),
		cliKeys = cliMap.keys.toSet()
	)
}

private const val REACTOR_CACHE_KEY = "org.jbax.reactor.cache"

private data class CachedEntry(val fingerprint: String, val watchedFiles: List<File>, val value: Any)

private fun fileStatFingerprint(files: List<File>): String = files.joinToString(";") { file ->
	if (!file.isFile) "${file.path}=-" else {
		val attrs = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }.getOrNull()
		val stamp = if (attrs != null) "${attrs.lastModifiedTime().toInstant()}:${attrs.size()}" else "${file.lastModified()}:${file.length()}"
		"${file.path}=$stamp"
	}
}

private fun reactorConfigWatchedFiles(rootDir: File, buildDir: String?, configValues: Map<String, String>): List<File> = buildList {
	inheritedReactorGradleDirectory(rootDir, buildDir)?.let { base -> inheritedReactorPropertyFileNames.forEach { add(base / it) } }
	reactorPropertyFileNames.forEach { add(rootDir / it) }
	extensionDirectories(rootDir, configValues).forEach { dir -> add(dir / localReactorPropertyFileName); add(dir / localReactorProfilesFileName) }
	addAll(baseProfilesFiles(rootDir, configValues))
}.distinct()

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> cachedOnGradle(gradle: Gradle, cacheKey: String, extraKey: (T) -> String, watchedFiles: (T) -> List<File>, compute: () -> T): T {
	val aware = gradle as? ExtensionAware ?: return compute()
	val cache = aware.getOrPutExtra(REACTOR_CACHE_KEY) { ConcurrentHashMap<String, CachedEntry>() }
	cache[cacheKey]?.let { entry ->
		val value = entry.value as T
		if (extraKey(value) + "|" + fileStatFingerprint(entry.watchedFiles) == entry.fingerprint) return value
	}
	return compute().also { value ->
		val files = watchedFiles(value)
		cache[cacheKey] = CachedEntry(extraKey(value) + "|" + fileStatFingerprint(files), files, value)
	}
}

internal fun cachedReactorConfig(gradle: Gradle, rootDir: File): ReactorConfig {
	val start = gradle.startParameter
	val buildDir = cliReactorValue(start.projectProperties, ReactorConfig.KEY_BUILD_DIR)
	val startKey = sortedPropertiesKey(start.projectProperties) + "|" + start.taskNames.csv(",")
	return cachedOnGradle(
		gradle = gradle,
		cacheKey = "config:${rootDir.canonicalPath}",
		extraKey = { config -> val known = config.allValues().keys; startKey + "|" + systemPropertiesKey { it in known || isReactorConfigKey(it) } },
		watchedFiles = { reactorConfigWatchedFiles(rootDir, buildDir, it.allValues()) },
		compute = { loadReactorConfig(rootDir, start.projectProperties, start.taskNames) }
	)
}

/// Module name for a subproject, or `null` for the root project (`:`).
internal fun Project.moduleNameOrNull(): String? = if (this == rootProject) null else name

fun Project.getReactorConfig(): ReactorConfig {
	val rootConfig = cachedReactorConfig(gradle, rootDir)
	return moduleNameOrNull()?.let(rootConfig::forModule) ?: rootConfig
}
fun Settings.getReactorConfig(): ReactorConfig = cachedReactorConfig(gradle, rootDir)
fun Project.reactorValue(key: String, default: String = ""): String = getReactorConfig().value(key, default)
fun Settings.reactorValue(key: String, default: String = ""): String = getReactorConfig().value(key, default)
internal fun Project.reactorSetting(key: String): String? = getReactorConfig()[key]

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

/// Private test repository for this module, if configured or matching `<module>-tests`.
fun Project.privateTestDirectory(): File? = privateTestDirectoryFor(rootProject.rootDir, getReactorConfig(), name, projectDir, logger)

internal fun privateTestDirectoryFor(rootDir: File, config: ReactorConfig, moduleName: String, moduleDir: File, logger: Logger): File? {
	val scoped = config.forModule(moduleName)
	scoped[ReactorConfig.KEY_PRIVATE_TEST_DIR]?.let { explicit ->
		val dir = resolvePath(rootDir, explicit)
		if (dir.isDirectory) return dir
		logger.warn("reactor.test.private.dir.{} points to missing directory: {}", moduleName, dir.absolutePath)
		return null
	}
	val root = scoped[ReactorConfig.KEY_PRIVATE_TEST_ROOT]?.let { resolvePath(rootDir, it) } ?: moduleDir.parentFile
	val suffix = scoped.value(ReactorConfig.KEY_PRIVATE_TEST_SUFFIX, "-tests")
	return (root / (moduleName + suffix)).takeIf { c ->
		c.isDirectory && !c.buildFile.isFile && !c.settingsFile.isFile && ((c / ReactorConfig.DIR_TEST_JAVA).isDirectory || (c / ReactorConfig.DIR_TEST_RESOURCES).isDirectory)
	}
}

/// Suite file for the module's private test repository, if present.
fun Project.privateTestSuite(): File? {
	reactorSetting(ReactorConfig.KEY_PRIVATE_TEST_SUITE)?.let { configured ->
		val suite = rootProject.file(configured)
		if (suite.isFile) return suite
		logger.warn("reactor.test.private.suite.{} points to missing file: {}", name, suite.absolutePath)
		return null
	}
	val defaultSuite = getReactorConfig().testSuite
	return privateTestDirectory()?.resolve(defaultSuite)?.ifFile()
}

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

private val OSS_DECLARATION_REGEX = Regex("""(?:org\.jbax\.publishing-conventions|isOss"?]?\s*=\s*true\b)""")

/// True when `dir` is a flat published OSS library module (applies `publishing-conventions` or sets `isOss = true`, excluding BOM modules).
internal fun isPublishedOssModuleDir(dir: File): Boolean {
	if (dir.isNestedBuild()) return false
	val source = dir.strippedBuildSource() ?: return false
	if (source.contains("org.jbax.bom-conventions")) return false
	return OSS_DECLARATION_REGEX.containsMatchIn(source)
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

/// Supported unit test frameworks configured via `reactor.test.framework`.
enum class TestFramework(val id: String) {
	TESTNG("testng"),
	JUNIT("junit"),
	NONE("none");

	companion object {
		fun parse(raw: String): TestFramework {
			val normalized = raw.trim().lowercase()
			return entries.firstOrNull { it.id == normalized }
				?: fail("Invalid ${ReactorConfig.KEY_TEST_FRAMEWORK} '$normalized'; expected testng, junit, or none")
		}
	}
}

/// Typed test framework for this reactor (`testng`, `junit`, or `none`).
fun Project.testFrameworkKind(): TestFramework = TestFramework.parse(reactorValue(ReactorConfig.KEY_TEST_FRAMEWORK, TestFramework.TESTNG.id))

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

fun inspectModuleSettings(dir: File): ModuleSettingsHealth {
	if (dir.isNestedBuild()) return ModuleSettingsHealth.NESTED
	val settingsFile = dir.settingsFile.ifFile() ?: return ModuleSettingsHealth.MISSING_SETTINGS
	return if (settingsFile.readUtf8().contains("rootProject.name")) ModuleSettingsHealth.OK else ModuleSettingsHealth.MISSING_ROOT_NAME
}

private val JPMS_MODULE_REGEX = Regex("""(?m)(?:open\s+)?module\s+([A-Za-z0-9_.-]+)\s*\{""")

/// JPMS module name declared in `src/main/java/module-info.java`, or null when absent.
fun jpmsModuleName(moduleDir: File): String? = moduleDir.moduleInfoFile.ifFile()?.let { JPMS_MODULE_REGEX.find(it.readUtf8())?.groupValues?.get(1) }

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
	val settingsFile = this.settingsFile.ifFile() ?: return false
	val content = stripPluginManagementBlocks(stripJavaComments(settingsFile.readUtf8()))
	return INCLUDE_LINE_REGEX.containsMatchIn(content) || INCLUDE_BUILD_LINE_REGEX.containsMatchIn(content)
}

fun Project.getNestedBuildModules(): List<File> = getReactorModules().filter { it.isNestedBuild() }

fun Settings.getGradleProperties(): Map<String, String> {
	val buildDir = cliReactorValue(gradle.startParameter.projectProperties, ReactorConfig.KEY_BUILD_DIR)
	return cachedOnGradle(
		gradle = gradle,
		cacheKey = "props:${rootDir.canonicalPath}|${buildDir.orEmpty()}",
		extraKey = { "" },
		watchedFiles = { reactorConfigWatchedFiles(rootDir, buildDir, it) },
		compute = { readReactorPropertyFiles(rootDir, buildDir) }
	)
}

fun Settings.getReactorSetting(name: String): String? =
	sequenceOf(gradle.startParameter.projectProperties[name], System.getProperty(name), getGradleProperties()[name]).mapNotNull { it.trimmedOrNull() }.firstOrNull()

/// Directory name of the reactor build (`reactor.build.dir`), used to find `../<dir>/gradle` and `../<dir>/build-logic`.
fun Settings.reactorBuildDirectoryName(): String = getReactorSetting(ReactorConfig.KEY_BUILD_DIR) ?: ReactorConfig.DEFAULT_BUILD_DIR

fun Settings.isReactorFlagSet(name: String): Boolean {
	val props = getGradleProperties()
	val cli = gradle.startParameter.projectProperties
	val present = cli.containsKey(name) || System.getProperty(name) != null || props.containsKey(name)
	if (!present) return false
	val value = cli[name] ?: System.getProperty(name) ?: props[name]
	return value == null || value.trim().lowercase() !in setOf("false", "0", "no")
}

private val projectDependencyPattern = Regex("(?:project|testArtifacts)\\(\\s*(?:path\\s*=\\s*)?[\"'](:[A-Za-z0-9_.-]+)[\"']")
private val moduleHelperCallPattern = Regex("""\b(apiModules|implementationModules|compileOnlyModules|optionalModules|optionalApiModules|testModules|testFixturesModules|jmhModules)\s*\(([^)]*)\)""")
private val quotedStringPattern = Regex("""["']([^"']+)["']""")
private val blockCommentPattern = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
private val lineCommentPattern = Regex("//.*")
private val testConfigPattern = Regex("(testImplementation|testRuntimeOnly|testCompile|testFixtures|testApi|testModules|testFixturesModules|jmhModules)\\s*\\(?")

internal fun File.strippedBuildSource(): String? = buildFile.ifFile()?.let { stripJavaComments(it.readUtf8()) }

/// Parses `*Modules(...)` calls from comment-stripped build script source into `(helperName, rawToken)` pairs.
internal fun parseModuleHelperCalls(strippedSource: String): List<Pair<String, String>> =
	moduleHelperCallPattern.findAll(strippedSource).flatMap { match ->
		val helper = match.groupValues[1]
		quotedStringPattern.findAll(match.groupValues[2]).map { helper to it.groupValues[1] }
	}.toList()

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

private fun File.extractProjectDeps(source: String, knownModules: Collection<String>?, reactorName: String?, includeTestHelpers: Boolean): List<String> {
	val direct = projectDependencyPattern.findAll(source).map { it.groupValues[1].removePrefix(":") }.toList()
	val helperCalls = parseModuleHelperCalls(source)
	if (helperCalls.isEmpty()) return direct
	val effectiveKnown = knownModules ?: parentFile?.childDirs?.map { it.name }.orEmpty()
	val fromHelpers = helperCalls
		.filter { (helper, _) -> includeTestHelpers || helper !in setOf("testModules", "testFixturesModules", "jmhModules") }
		.mapNotNull { (_, token) ->
			val clean = token.trim().removePrefix(":")
			resolveSiblingModuleNameOrNull(clean, effectiveKnown, reactorName, callerName = name) ?: clean.takeIf { it.isNotEmpty() }
		}
	return (direct + fromHelpers).distinct()
}

/// Project dependencies declared in this module's build.gradle.kts (comments ignored), including `*Modules(...)` helpers.
fun File.declaredProjectDependencies(knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
	strippedBuildSource()?.let { extractProjectDeps(it, knownModules, reactorName, includeTestHelpers = true) }.orEmpty()

/// Production project dependencies only (excludes test configurations and test module helpers).
fun File.declaredMainProjectDependencies(knownModules: Collection<String>? = null, reactorName: String? = null): List<String> =
	strippedBuildSource()?.lineSequence()?.filterNot { testConfigPattern.containsMatchIn(it) }?.joinToString("\n")
		?.let { extractProjectDeps(it, knownModules, reactorName, includeTestHelpers = false) }?.distinct().orEmpty()

private val wholeReactorBuildPattern = Regex("""\b(subprojects|allprojects)\b""")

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
	var i = 0
	while (i < taskNames.size) {
		val token = taskNames[i++].trim()
		if (token.isEmpty()) continue
		if (token.startsWith("-")) {
			if (token == "--tests" && i < taskNames.size && !taskNames[i].startsWith("-")) i++
			continue
		}
		val mod = modulePrefixOf(token) ?: return emptyList()
		if (mod !in reactorModules) return emptyList()
		seeds += mod
	}
	if (seeds.isEmpty()) return emptyList()
	if (excludedTaskNames.any { it.trim().startsWith(":") && modulePrefixOf(it.trim()) !in seeds }) return emptyList()
	val closure = reactorViewModules(reactorModules, seeds.toList(), dependents = false, reactorName = reactorName)
	if (closure.any { wholeReactorBuildPattern.containsMatchIn(reactorModules[it]?.strippedBuildSource().orEmpty()) }) return emptyList()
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

	val (nestedBuilds, flatModules) = discoverReactorModules(reactorRoot, ignoredDirectories)
		.filterNot { it.canonicalFile == rootDir.canonicalFile }
		.partition { it.isNestedBuild() }
	val reactorModules = flatModules.associateBy { it.name }

	val viewSeeds = getReactorSetting(ReactorConfig.KEY_VIEW)
		?.let(::parseCsvList)
		?.map { it.removePrefix(":") }
		?.filter { it.isNotEmpty() && it !in ignoredDirectories }
		?.distinct()
		.orEmpty()

	val viewKind = ReactorViewKind.parseOrNull(getReactorSetting(ReactorConfig.KEY_VIEW_KIND))
	val explicitCliView = gradle.startParameter.projectProperties.containsKey(ReactorConfig.KEY_VIEW) || System.getProperty(ReactorConfig.KEY_VIEW) != null
	val worktreeManifestModules = if (viewKind == ReactorViewKind.WORKTREE && !explicitCliView) {
		ViewManifest.readOrNull(rootDir)?.modules?.filter { it in reactorModules }.orEmpty()
	} else {
		emptyList()
	}

	val reactorName = reactorConfig.baseReactorName
	val includeNestedBuilds = reactorConfig.boolean(ReactorConfig.KEY_NESTED_BUILDS, true)
	val autoViewSeeds = if (viewSeeds.isEmpty() && worktreeManifestModules.isEmpty() && gradle.parent == null &&
		!isReactorFlagSet(ReactorConfig.KEY_VIEW_DEPENDENTS) && reactorConfig.boolean(ReactorConfig.KEY_VIEW_AUTO, true)
	) {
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
	override fun apply(settings: Settings) = settings.linkReactorView()
}

/// Registers Java toolchain downloads and wires shared `libs` and `release` catalogs from the nearest reactor or modules `gradle/` directory.
class SharedCatalogsSettingsPlugin @javax.inject.Inject constructor(private val objects: ObjectFactory) : Plugin<Settings> {
	override fun apply(settings: Settings) = with(settings) {
		pluginManager.apply("org.gradle.toolchains.foojay-resolver-convention")
		propagateStrictTestsSetting()
		val libsFile = resolveLibsCatalogFile()
		val releaseFile = resolveReleaseCatalogFile()
		val defaultLibsFile = rootDir.gradleDir / "libs.versions.toml"
		dependencyResolutionManagement {
			repositories.mavenCentral()
			repositories.gradlePluginPortal()
			versionCatalogs {
				listOfNotNull(
					if (libsFile.canonicalFile != defaultLibsFile.canonicalFile) ReactorConfig.CATALOG_LIBS to libsFile else null,
					releaseFile?.let { ReactorConfig.CATALOG_RELEASE to it }
				).forEach { (catalogName, catalogFile) ->
					create(catalogName) { from(objects.fileCollection().from(catalogFile)) }
				}
			}
		}
	}
}

/// Marks `isOss = true` when the module has not explicitly set `extra["isOss"]`.
internal fun Project.markDefaultOss() {
	if (!extensions.extraProperties.has("isOss")) extensions.extraProperties["isOss"] = true
}

private enum class BuildTokenKind { IDENT, STRING, SYMBOL }
private data class BuildToken(val kind: BuildTokenKind, val text: String) {
	fun isSym(s: String): Boolean = kind == BuildTokenKind.SYMBOL && text == s
	fun isIdent(s: String): Boolean = kind == BuildTokenKind.IDENT && text == s
}

private val CUSTOM_TASK_CALL_NAMES = setOf("register", "create", "maybeCreate", "replace")
private val CUSTOM_TASK_DELEGATE_NAMES = setOf("registering", "creating")

/// Tokenizes Kotlin/Groovy build script source into identifiers, string literals, and punctuation while skipping comments.
private fun tokenizeBuildScript(source: String): List<BuildToken> {
	val tokens = mutableListOf<BuildToken>()
	var i = 0
	val n = source.length
	while (i < n) {
		val c = source[i]
		when {
			c.isWhitespace() -> i++
			source.startsWith("//", i) -> i = source.indexOf('\n', i + 2).let { if (it < 0) n else it }
			source.startsWith("/*", i) -> {
				var depth = 1
				i += 2
				while (i < n && depth > 0) {
					when {
						source.startsWith("/*", i) -> { depth++; i += 2 }
						source.startsWith("*/", i) -> { depth--; i += 2 }
						else -> i++
					}
				}
			}
			source.startsWith("\"\"\"", i) -> {
				val start = i + 3
				val end = source.indexOf("\"\"\"", start).let { if (it < 0) n else it }
				tokens += BuildToken(BuildTokenKind.STRING, source.substring(start, end))
				i = (end + 3).coerceAtMost(n)
			}
			c == '"' || c == '\'' -> {
				val buf = StringBuilder()
				i++
				while (i < n && source[i] != c) {
					if (source[i] == '\\' && i + 1 < n) { buf.append(source[i + 1]); i += 2 }
					else { buf.append(source[i]); i++ }
				}
				if (i < n) i++
				tokens += BuildToken(BuildTokenKind.STRING, buf.toString())
			}
			c.isLetter() || c == '_' -> {
				val start = i
				i++
				while (i < n && (source[i].isLetterOrDigit() || source[i] == '_')) i++
				tokens += BuildToken(BuildTokenKind.IDENT, source.substring(start, i))
			}
			else -> {
				tokens += BuildToken(BuildTokenKind.SYMBOL, c.toString())
				i++
			}
		}
	}
	return tokens
}

/// Scans a Gradle build script (and any local `apply(from = ...)` scripts) for custom task registrations.
internal fun findDeclaredCustomTasks(file: File, visited: MutableSet<File> = mutableSetOf()): List<String> {
	val canonical = runCatching { file.canonicalFile }.getOrDefault(file)
	if (!canonical.isFile || !visited.add(canonical)) return emptyList()
	val tokens = tokenizeBuildScript(canonical.readUtf8())
	val found = mutableListOf<String>()
	val tasksBlockDepths = ArrayDeque<Int>()
	var braceDepth = 0

	fun sym(idx: Int, s: String): Boolean = tokens.getOrNull(idx)?.isSym(s) == true
	fun ident(idx: Int, s: String): Boolean = tokens.getOrNull(idx)?.isIdent(s) == true
	fun isDelegateName(idx: Int): Boolean = tokens.getOrNull(idx)?.let { it.kind == BuildTokenKind.IDENT && it.text in CUSTOM_TASK_DELEGATE_NAMES } == true

	fun skipTypeArgs(from: Int): Int {
		if (!sym(from, "<")) return from
		var depth = 0
		for (idx in from until tokens.size) {
			if (sym(idx, "<")) depth++
			else if (sym(idx, ">") && --depth == 0) return idx + 1
		}
		return from
	}

	fun extractCallTaskName(openParenIdx: Int): String {
		val first = tokens.getOrNull(openParenIdx + 1) ?: return "<dynamic>"
		if (first.kind == BuildTokenKind.STRING && first.text.isNotEmpty()) return first.text
		if (first.isIdent("name") && sym(openParenIdx + 2, "=") && tokens.getOrNull(openParenIdx + 3)?.kind == BuildTokenKind.STRING) {
			return tokens[openParenIdx + 3].text.ifEmpty { "<dynamic>" }
		}
		return "<dynamic>"
	}

	fun isTasksReceiver(dotIdx: Int): Boolean =
		ident(dotIdx - 1, "tasks") || (sym(dotIdx - 1, ")") && sym(dotIdx - 2, "(") && ident(dotIdx - 3, "getTasks"))

	for (i in tokens.indices) {
		val tok = tokens[i]
		if (tok.isSym("{")) {
			braceDepth++
			if (ident(i - 1, "tasks")) tasksBlockDepths.addLast(braceDepth)
			continue
		}
		if (tok.isSym("}")) {
			if (tasksBlockDepths.lastOrNull() == braceDepth) tasksBlockDepths.removeLast()
			braceDepth = (braceDepth - 1).coerceAtLeast(0)
			continue
		}
		if (tok.kind != BuildTokenKind.IDENT) continue
		val afterDot = sym(i - 1, ".")
		val inTasksBlock = tasksBlockDepths.isNotEmpty()

		when {
			(tok.text in CUSTOM_TASK_CALL_NAMES && ((afterDot && isTasksReceiver(i - 1)) || (inTasksBlock && !afterDot))) ||
				(tok.text == "task" && !afterDot) -> {
				val parenIdx = skipTypeArgs(i + 1)
				if (sym(parenIdx, "(")) found += extractCallTaskName(parenIdx)
			}
			tok.text == "by" -> {
				val isDelegate = (ident(i + 1, "tasks") && sym(i + 2, ".") && isDelegateName(i + 3)) ||
					(inTasksBlock && isDelegateName(i + 1))
				if (isDelegate) {
					var nameIdx = i - 1
					if (sym(nameIdx, ">")) {
						var d = 0
						while (nameIdx >= 0) {
							if (sym(nameIdx, ">")) d++
							else if (sym(nameIdx, "<") && --d == 0) { nameIdx--; break }
							nameIdx--
						}
					}
					while (nameIdx >= 2 && sym(nameIdx - 1, ".")) nameIdx -= 2
					val colonIdx = if (nameIdx >= 1 && sym(nameIdx - 1, ":")) nameIdx - 2 else nameIdx
					found += tokens.getOrNull(colonIdx)?.takeIf { it.kind == BuildTokenKind.IDENT }?.text ?: "<dynamic>"
				}
			}
			tok.text == "apply" && !afterDot && sym(i + 1, "(") -> {
				var idx = i + 2
				var parenDepth = 1
				while (idx < tokens.size && parenDepth > 0) {
					when {
						sym(idx, "(") -> parenDepth++
						sym(idx, ")") -> parenDepth--
						parenDepth == 1 && ident(idx, "from") && sym(idx + 1, "=") -> {
							val target = tokens.getOrNull(idx + 2)
							if (target?.kind == BuildTokenKind.STRING && target.text.isNotBlank()) {
								val applied = resolvePath(canonical.parentFile, target.text)
								if (applied.isFile) found += findDeclaredCustomTasks(applied, visited) else found += "<apply-from:${target.text}>"
							} else {
								found += "<apply-from>"
							}
						}
					}
					idx++
				}
			}
		}
	}
	return found.distinct()
}

/// Fails module configuration when `reactor.module.forbid-custom-tasks=true` and `build.gradle.kts` registers unapproved custom tasks.
internal fun Project.enforceModuleCustomTaskGuard() {
	val config = getReactorConfig()
	if (!config.boolean(ReactorConfig.KEY_MODULE_FORBID_CUSTOM_TASKS)) return
	val allowed = config.allowedCustomTasks(name) ?: return
	val declared = findDeclaredCustomTasks(buildFile)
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
