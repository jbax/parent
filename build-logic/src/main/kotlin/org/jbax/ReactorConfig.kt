package org.jbax

import org.gradle.api.*
import org.gradle.api.initialization.*
import org.gradle.api.invocation.*
import org.gradle.api.plugins.*
import java.io.*
import java.time.*
import java.util.*
import java.util.concurrent.*

/// Typed configuration key descriptor binding a property key, default value, and parser onto [ReactorConfig].
class ConfigKey<T>(val key: String, val resolve: (ReactorConfig) -> T) {
	companion object {
		fun text(key: String, default: String = ""): ConfigKey<String> = ConfigKey(key) { it.value(key, default) }
		fun optionalText(key: String): ConfigKey<String?> = ConfigKey(key) { it[key] }
		fun optionalInt(key: String, min: Int = 1): ConfigKey<Int?> = ConfigKey(key) { it.optionalBoundedInt(key, min) }
		fun optionalDuration(key: String): ConfigKey<Duration?> = ConfigKey(key) { it.optionalDuration(key) }
		fun csv(key: String, default: String = ""): ConfigKey<List<String>> = ConfigKey(key) { it.csvList(key, default) }
		fun args(key: String, default: String = ""): ConfigKey<List<String>> = ConfigKey(key) { it.whitespaceArgs(key, default) }
	}
}

/// Grouped typed descriptors for high-traffic reactor settings.
internal object ReactorKeys {
	val BUILD_DIR = ConfigKey.text(ReactorConfig.KEY_BUILD_DIR, ReactorConfig.DEFAULT_BUILD_DIR)
	val BASE_PACKAGE = ConfigKey.text(ReactorConfig.KEY_BASE_PACKAGE, ReactorConfig.DEFAULT_BASE_PACKAGE)
	val MODULES_DIR = ConfigKey.text(ReactorConfig.KEY_MODULES_DIR, "..")
	val MANIFEST_DIR = ConfigKey.text(ReactorConfig.KEY_MANIFEST_DIR, ReactorConfig.DEFAULT_MANIFEST_DIR)
	val DOCS_TEMPLATES_DIR = ConfigKey.text(ReactorConfig.KEY_DOCS_TEMPLATES_DIR, ReactorConfig.DEFAULT_DOCS_TEMPLATES_DIR)
	val DOCS_OUTPUT_DIR = ConfigKey.text(ReactorConfig.KEY_DOCS_OUTPUT_DIR, ReactorConfig.DEFAULT_DOCS_OUTPUT_DIR)
	val DOCS_LINK_MODE = ConfigKey.text(ReactorConfig.KEY_DOCS_LINK_MODE, ReactorConfig.DEFAULT_DOCS_LINK_MODE)
	val DOCS_SCM_BRANCH = ConfigKey.text(ReactorConfig.KEY_DOCS_SCM_BRANCH, ReactorConfig.DEFAULT_DOCS_SCM_BRANCH)
	val SCM_URL = ConfigKey.text(ReactorConfig.KEY_SCM_URL)
	val VERSION_QUALIFIER = ConfigKey.text(ReactorConfig.KEY_VERSION_QUALIFIER)
	val BINARY_DEPS = ConfigKey.optionalText(ReactorConfig.KEY_DEPS_BINARY)
	val GROUP = ConfigKey.optionalText(ReactorConfig.KEY_GROUP)
	val VIEW = ConfigKey.optionalText(ReactorConfig.KEY_VIEW)
	val PROFILE = ConfigKey.optionalText(ReactorConfig.KEY_PROFILE)
	val VIEWS_ROOT = ConfigKey.optionalText(ReactorConfig.KEY_VIEWS_ROOT)
	val RELEASE_TAG_FORMAT = ConfigKey.optionalText(ReactorConfig.KEY_RELEASE_TAG_FORMAT)
	val TEST_SUITE = ConfigKey.text(ReactorConfig.KEY_TEST_SUITE, ReactorConfig.FILE_DEFAULT_TESTNG_SUITE)
	val TEST_TIMEOUT = ConfigKey.optionalDuration(ReactorConfig.KEY_TEST_TIMEOUT)
	val TEST_JVM_ARGS = ConfigKey.args(ReactorConfig.KEY_TEST_JVM_ARGS)
	val TEST_MAX_PARALLEL_FORKS = ConfigKey.optionalInt(ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS, min = 1)
	val TEST_EXCLUDE_GROUPS = ConfigKey.csv(ReactorConfig.KEY_TEST_EXCLUDE_GROUPS)
	val TEST_SUITE_PATTERN = ConfigKey.csv(ReactorConfig.KEY_TEST_SUITE_PATTERN, ReactorConfig.DEFAULT_TEST_SUITE_PATTERN)
	val IGNORED_DIRS = ConfigKey.csv(ReactorConfig.KEY_IGNORED_DIRS, reactorIgnoredDirectories.csv(","))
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

	operator fun <T> get(spec: ConfigKey<T>): T = spec.resolve(this)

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

	fun configuredReleaseTagFormat(): String? = this[ReactorKeys.RELEASE_TAG_FORMAT]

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
		forModule(moduleName).forTask(taskName)[ReactorKeys.TEST_TIMEOUT]

	/// Resolves effective JVM flags for `(moduleName, taskName)` (`+` appends, bare replaces, `none` or blank clears).
	fun resolveTestJvmArgs(moduleName: String, taskName: String): List<String> =
		forModule(moduleName).forTask(taskName)[ReactorKeys.TEST_JVM_ARGS]

	/// Resolves effective Gradle `maxParallelForks` for `(moduleName, taskName)` (`none` or blank leaves Gradle default).
	fun resolveTestMaxParallelForks(moduleName: String, taskName: String): Int? =
		forModule(moduleName).forTask(taskName)[ReactorKeys.TEST_MAX_PARALLEL_FORKS]

	/// Allowed custom task names for `moduleName` (`null` means all custom tasks are allowed via `true`; empty set means none).
	fun allowedCustomTasks(moduleName: String): Set<String>? {
		val scoped = forModule(moduleName)
		val raw = scoped[KEY_MODULE_ALLOW_CUSTOM_TASKS] ?: return emptySet()
		if (raw.equals("true", ignoreCase = true)) return null
		if (raw.equals("false", ignoreCase = true)) return emptySet()
		return scoped.csvList(KEY_MODULE_ALLOW_CUSTOM_TASKS).toSet()
	}

	/// Excluded TestNG groups or JUnit 5 tags for `:test` on `moduleName` (`+` appends to global, bare replaces, `none`/blank clears).
	fun excludedTestGroups(moduleName: String): List<String> = forModule(moduleName)[ReactorKeys.TEST_EXCLUDE_GROUPS]

	/// Auto-discovery glob pattern(s) for sibling TestNG suites on `moduleName` (`+` appends, bare replaces, blank/`none` disables).
	fun testSuitePatterns(moduleName: String): List<String> = forModule(moduleName)[ReactorKeys.TEST_SUITE_PATTERN]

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

	fun ignoredDirs(): Set<String> = this[ReactorKeys.IGNORED_DIRS].toSet()

	val buildDir: String get() = this[ReactorKeys.BUILD_DIR]
	val basePackage: String get() = this[ReactorKeys.BASE_PACKAGE]
	val manifestDir: String get() = this[ReactorKeys.MANIFEST_DIR]
	val docsTemplatesDir: String get() = this[ReactorKeys.DOCS_TEMPLATES_DIR]
	val docsOutputDir: String get() = this[ReactorKeys.DOCS_OUTPUT_DIR]
	val docsLinkMode: String get() = this[ReactorKeys.DOCS_LINK_MODE]
	val docsScmBranch: String get() = this[ReactorKeys.DOCS_SCM_BRANCH]
	val testSuite: String get() = this[ReactorKeys.TEST_SUITE]
	val scmUrl: String get() = this[ReactorKeys.SCM_URL]
	val binaryDeps: String? get() = this[ReactorKeys.BINARY_DEPS]
	val group: String? get() = this[ReactorKeys.GROUP]
	val view: String? get() = this[ReactorKeys.VIEW]
	val profile: String? get() = this[ReactorKeys.PROFILE]
	val viewsRoot: String? get() = this[ReactorKeys.VIEWS_ROOT]
	val modulesDir: String get() = this[ReactorKeys.MODULES_DIR]
	val versionQualifier: String get() = this[ReactorKeys.VERSION_QUALIFIER]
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
		const val KEY_VIEW_PARENT_DIR = "reactor.view.parent.dir"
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
		const val KEY_TEST_TIMEOUT = "reactor.test.timeout"
		const val KEY_TEST_REPORTS = "reactor.test.reports"
		const val KEY_TEST_STRICT = "reactor.test.strict"
		const val KEY_TEST_REQUIRE_EXECUTED = "reactor.test.require-executed"
		const val KEY_TEST_FORWARD_PROPERTIES = "reactor.test.forward-properties"
		const val KEY_TEST_JVM_ARGS = "reactor.test.jvm-args"
		const val KEY_TEST_MAX_PARALLEL_FORKS = "reactor.test.max-parallel-forks"
		const val KEY_TEST_MAX_HEAP = "reactor.test.max-heap"
		const val KEY_TEST_TIMING_ENABLED = "reactor.test.timing.enabled"
		const val KEY_TEST_TIMING_DIR = "reactor.test.timing.dir"
		const val KEY_TEST_TIMING_MAX_INCREASE_PERCENT = "reactor.test.timing.max-increase-percent"
		const val KEY_TEST_TIMING_MIN_GRACE = "reactor.test.timing.min-grace"
		const val KEY_ATTEMPT_LOG_ENABLED = "reactor.attempt-log.enabled"
		const val KEY_ATTEMPT_LOG_DIR = "reactor.attempt-log.dir"
		const val KEY_ATTEMPT_LOG_MAX_FAILURES = "reactor.attempt-log.max-failures"
		const val KEY_API_CATALOG_DIR = "reactor.api-catalog.dir"
		const val KEY_API_CATALOG_INDEX_FILE = "reactor.api-catalog.index.file"
		const val KEY_API_CATALOG_INDEX_START_MARKER = "reactor.api-catalog.index.start-marker"
		const val KEY_API_CATALOG_INDEX_END_MARKER = "reactor.api-catalog.index.end-marker"
		const val KEY_MODULE_FORBID_CUSTOM_TASKS = "reactor.module.forbid-custom-tasks"
		const val KEY_MODULE_ALLOW_CUSTOM_TASKS = "reactor.module.allow-custom-tasks"
		const val KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX = "$KEY_MODULE_ALLOW_CUSTOM_TASKS."
		const val KEY_JMH_ENABLED = "reactor.jmh.enabled"
		const val KEY_JMH_EXTEND_TEST_CLASSPATH = "reactor.jmh.extend-test-classpath"
		const val KEY_CPD_ENABLED = "reactor.cpd.enabled"
		const val KEY_CPD_MIN_TOKENS = "reactor.cpd.min-tokens"
		const val KEY_CPD_IGNORE_LITERALS = "reactor.cpd.ignore-literals"
		const val KEY_CPD_EXCLUDES = "reactor.cpd.excludes"
		const val KEY_SPOTBUGS_ENABLED = "reactor.spotbugs.enabled"
		const val KEY_SPOTBUGS_EXCLUDES = "reactor.spotbugs.excludes"
		const val KEY_JACOCO_ENABLED = "reactor.jacoco.enabled"
		const val KEY_JACOCO_EXCLUDES = "reactor.jacoco.excludes"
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
		const val DEFAULT_TEST_TIMING_MAX_INCREASE_PERCENT = 50
		const val DEFAULT_TEST_TIMING_MIN_GRACE = "5s"
		const val DEFAULT_ATTEMPT_LOG_MAX_FAILURES = 3
		const val DEFAULT_API_CATALOG_START_MARKER = "<!-- GENERATED-API-CATALOGS:START -->"
		const val DEFAULT_API_CATALOG_END_MARKER = "<!-- GENERATED-API-CATALOGS:END -->"
		const val DIR_TEST_TIMING = "test-timing"
		const val DIR_ATTEMPT_LOG = "attempt-log"
		const val DIR_API_CATALOG = "api-catalog"
		const val EXTRA_STANDARD_CONVENTIONS_APPLIED = "org.jbax.standardConventions.applied"
		const val EXTRA_PUBLISHING_CONFIGURED = "org.jbax.reactorPublishing.configured"
		const val TASK_RENDER_DOCS = "render-docs"
		const val HEAD = "HEAD"
		const val DIR_GIT = ".git"
		const val DIR_BUILD_LOGIC = "build-logic"
		const val DIR_GRADLE = "gradle"
		const val DIR_REACTOR_CONFIG = "reactor"
		const val DIR_MODULES = "modules"
		const val DIR_TESTS = "tests"
		const val DIR_TEST_JAVA = "src/test/java"
		const val DIR_TEST_RESOURCES = "src/test/resources"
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

private const val COMMON_REACTOR_PROPERTY_FILE = "reactor.common.properties"
private const val PRIMARY_REACTOR_PROPERTY_FILE = "reactor.properties"

/// Machine-local settings files an extension directory may carry next to its `*.gradle.kts` scripts.
internal val localReactorPropertyFileName = "reactor.local.properties"
internal val localReactorProfilesFileName = "profiles.local.properties"
internal val reactorPropertyFileNames = listOf("gradle/$COMMON_REACTOR_PROPERTY_FILE", "gradle/$PRIMARY_REACTOR_PROPERTY_FILE", "gradle/$localReactorPropertyFileName", ReactorConfig.FILE_GRADLE_PROPS, ReactorConfig.FILE_VIEW_PROPS)

/// Property layers a nested build inherits from `../<reactor.build.dir>/gradle` when its own root has no `build-logic`.
private val inheritedReactorPropertyFileNames = listOf(COMMON_REACTOR_PROPERTY_FILE, PRIMARY_REACTOR_PROPERTY_FILE)

/// Unified immutable build configuration snapshot loaded once per `(Gradle, rootDir)`.
internal data class ReactorBuildState(
	val fileProperties: Map<String, String>,
	val rootConfig: ReactorConfig,
	val profiles: Map<String, ReactorProfile>,
	val activeProfile: ReactorProfile?
)

fun readPropertiesFile(file: File): Map<String, String> {
	if (!file.isFile) return emptyMap()
	return Properties().apply { file.reader(Charsets.UTF_8).use { load(it) } }.entries.associate { (k, v) -> k.toString() to v.toString() }
}

/// Discovers category property files under `<parentDir>/reactor/` (tracked when `local=false`, local when `local=true`, all when `local=null`).
internal fun reactorConfigCategoryFiles(parentDir: File, local: Boolean? = null): List<File> =
	(parentDir / ReactorConfig.DIR_REACTOR_CONFIG).ifDir()?.childFiles {
		it.name.endsWith(".properties") && (local == null || it.name.endsWith(".local.properties") == local)
	}.orEmpty()

private fun loadTrackedReactorGroup(gradleDir: File, target: MutableMap<String, String>) {
	val files = buildList {
		(gradleDir / PRIMARY_REACTOR_PROPERTY_FILE).ifFile()?.let(::add)
		addAll(reactorConfigCategoryFiles(gradleDir, local = false))
	}
	val declared = LinkedHashMap<String, File>()
	files.forEach { file ->
		readPropertiesFile(file).forEach { (key, rawValue) ->
			val previous = declared[key]
			if (previous != null) {
				fail("Duplicate reactor property '$key' declared in both '${previous.path}' and '${file.path}'. Keep each property in one file under gradle/reactor.properties or gradle/reactor/*.properties.")
			}
			declared[key] = file
			putLayeredProperty(target, key, rawValue)
		}
	}
}

private fun loadReactorGradleDir(gradleDir: File, target: MutableMap<String, String>, includeLocal: Boolean) {
	putAllLayeredProperties(target, readPropertiesFile(gradleDir / COMMON_REACTOR_PROPERTY_FILE))
	loadTrackedReactorGroup(gradleDir, target)
	if (includeLocal) {
		reactorConfigCategoryFiles(gradleDir, local = true).forEach { putAllLayeredProperties(target, readPropertiesFile(it)) }
		putAllLayeredProperties(target, readPropertiesFile(gradleDir / localReactorPropertyFileName))
	}
}

internal fun readReactorPropertyLayers(rootDir: File, buildDir: String? = null): Pair<MutableMap<String, String>, Map<String, String>> {
	val values = LinkedHashMap<String, String>()
	inheritedReactorGradleDirectory(rootDir, buildDir)?.let { base -> loadReactorGradleDir(base, values, includeLocal = false) }
	loadReactorGradleDir(rootDir.gradleDir, values, includeLocal = true)
	val gradleProps = readPropertiesFile(rootDir.gradlePropsFile)
	val viewProps = readPropertiesFile(rootDir.viewPropsFile)
	val extDirsLookup = resolvePropertyReferences(
		LinkedHashMap(values).apply { putAllLayeredProperties(this, gradleProps); putAllLayeredProperties(this, viewProps) },
		label = "reactor"
	)
	mergeExtensionSettings(extensionReactorSettingsFiles(rootDir, extDirsLookup), values, "reactor")
	putAllLayeredProperties(values, gradleProps)
	val baseValues = LinkedHashMap(values)
	putAllLayeredProperties(values, viewProps)
	return values to baseValues
}

/// `reactor.extensions.dir` entries resolved against the build root: declaration order, duplicates dropped, paths normalized so log and conflict messages are readable.
internal fun extensionDirectories(rootDir: File, values: Map<String, String>): List<File> =
	parseCsvList(values[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty()).map { resolvePath(rootDir, it).canonicalFile }.distinct()

/// Local settings files of `name` inside the configured extension directories, in declaration order.
internal fun extensionLocalSettingsFiles(rootDir: File, values: Map<String, String>, name: String): List<File> =
	extensionDirectories(rootDir, values).filter { it.isDirectory }.map { it / name }.filter { it.isFile }

/// Reactor property files inside the configured extension directories (`<extDir>/reactor/*.properties` and `<extDir>/reactor.local.properties`).
internal fun extensionReactorSettingsFiles(rootDir: File, values: Map<String, String>): List<File> =
	extensionDirectories(rootDir, values).filter { it.isDirectory }.flatMap { dir ->
		buildList {
			addAll(reactorConfigCategoryFiles(dir))
			(dir / localReactorPropertyFileName).ifFile()?.let(::add)
		}
	}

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
			putLayeredProperty(target, key, value)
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
private val PROFILE_LOCKED_BASE_KEYS = setOf(
	ReactorConfig.KEY_TEST_TIMEOUT,
	ReactorConfig.KEY_TEST_TIMING_ENABLED,
	ReactorConfig.KEY_TEST_TIMING_DIR,
	ReactorConfig.KEY_TEST_TIMING_MAX_INCREASE_PERCENT,
	ReactorConfig.KEY_TEST_TIMING_MIN_GRACE,
	ReactorConfig.KEY_ATTEMPT_LOG_ENABLED,
	ReactorConfig.KEY_ATTEMPT_LOG_DIR,
	ReactorConfig.KEY_ATTEMPT_LOG_MAX_FAILURES,
	ReactorConfig.KEY_MODULE_FORBID_CUSTOM_TASKS,
	ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS
)

private fun forbidCliKeys(cliKeys: Set<String>, forbidden: Set<String>, matchPrefixes: Boolean = false, message: (String) -> String) {
	val tampered = cliKeys.filter { key ->
		if (matchPrefixes) forbidden.any { base -> key == base || key.startsWith("$base.") } else key in forbidden
	}.sorted()
	if (tampered.isNotEmpty()) throw profileLockedException(message(tampered.csv()))
}

/// Iterates CLI system properties matching `predicate` from an explicit CC-safe map or live JVM properties.
internal fun forEachCliSystemProperty(
	systemProperties: Map<String, String>?,
	predicate: (String) -> Boolean,
	action: (String, String) -> Unit
) {
	if (systemProperties != null) {
		systemProperties.forEach { (key, value) -> if (predicate(key)) action(key, value) }
	} else {
		System.getProperties().stringPropertyNames().forEach { key -> if (predicate(key)) action(key, System.getProperty(key)) }
	}
}

private fun applyCliOverrides(
	target: MutableMap<String, String>,
	knownKeys: Set<String>,
	projectProperties: Map<String, String>,
	systemProperties: Map<String, String>? = null
) {
	forEachCliSystemProperty(systemProperties, { it in knownKeys || isReactorConfigKey(it) }) { key, value -> target[key] = value }
	target.putAll(projectProperties)
}

/// Single-pass loader: file layers -> lock validation -> CLI overlay -> interpolation -> profile parsing -> active profile resolution -> ReactorConfig.
private fun loadReactorBuildState(
	rootDir: File,
	projectProperties: Map<String, String>,
	requestedTasks: List<String> = emptyList(),
	systemProperties: Map<String, String>? = null
): ReactorBuildState {
	val (rawValues, rawBaseValues) = readReactorPropertyLayers(rootDir, cliReactorValue(projectProperties, ReactorConfig.KEY_BUILD_DIR))
	val fileValues = resolvePropertyReferences(rawValues, label = "reactor")
	val baseValues = resolvePropertyReferences(rawBaseValues, label = "reactor")
	val fileProfileName = fileValues.trimmed(ReactorConfig.KEY_PROFILE).orEmpty()
	val fileProfileLocked = fileValues.optionalBoolean(ReactorConfig.KEY_PROFILE_LOCK)
	if (fileProfileLocked && fileProfileName.isEmpty()) {
		fail("Invalid configuration: ${ReactorConfig.KEY_PROFILE_LOCK}=true requires ${ReactorConfig.KEY_PROFILE} to be set.")
	}

	val fileRawProfiles = readRawProfileLayer(rootDir, fileValues)
	val fileDeclaredNames = fileRawProfiles.declaredProfileNames
	val defaultProfileLocked = fileProfileLocked || (fileProfileName.isNotEmpty() && fileProfileName in fileRawProfiles.lockedProfileNames)
	val invokedInFile = invokedProfileNames(requestedTasks, fileDeclaredNames)
	val invokedLockedInFile = invokedInFile.firstOrNull { it in fileRawProfiles.lockedProfileNames }
	val fallbackDefaultLocked = fileProfileName.isEmpty() && invokedInFile.isEmpty() && DEFAULT_PROFILE_NAME in fileRawProfiles.lockedProfileNames

	val cliKeys = buildSet {
		addAll(projectProperties.keys)
		val sysKeys = systemProperties?.keys ?: System.getProperties().stringPropertyNames()
		sysKeys.forEach { key ->
			if (isReactorConfigKey(key) || key in fileValues || key.substringBefore('.') in fileDeclaredNames) add(key)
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

	val knownKeys = fileValues.keys.toSet()
	val cliMap = LinkedHashMap<String, String>()
	applyCliOverrides(cliMap, knownKeys, projectProperties, systemProperties)
	val mergedRawValues = LinkedHashMap(rawValues).apply { putAllLayeredProperties(this, cliMap) }
	val values = resolvePropertyReferences(mergedRawValues, label = "reactor")

	val profileSourcesChanged = values[ReactorConfig.KEY_PROFILES_FILE] != fileValues[ReactorConfig.KEY_PROFILES_FILE] ||
		values[ReactorConfig.KEY_EXTENSIONS_DIR] != fileValues[ReactorConfig.KEY_EXTENSIONS_DIR]
	val effectiveRawProfiles = if (profileSourcesChanged) readRawProfileLayer(rootDir, values) else fileRawProfiles
	val profiles = parseProfileLayer(effectiveRawProfiles, values, projectProperties, applyCli = true, systemProperties = systemProperties)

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
				effectiveRawProfiles.lockedReferencedKeys.filterTo(this) { isReactorConfigKey(it) || it in fileValues }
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
	val rootConfig = ReactorConfig(
		values = values,
		fileValues = fileValues,
		baseValues = baseValues,
		profileValues = activeProfile?.propertyOverrides.orEmpty(),
		profileModuleValues = activeProfile?.modulePropertyOverrides().orEmpty(),
		cliKeys = cliMap.keys.toSet()
	)
	return ReactorBuildState(fileValues, rootConfig, profiles, activeProfile)
}

private const val REACTOR_CACHE_KEY = "org.jbax.reactor.cache"

private fun reactorConfigWatchedFiles(rootDir: File, buildDir: String?, configValues: Map<String, String>): List<File> = buildList {
	inheritedReactorGradleDirectory(rootDir, buildDir)?.let { base ->
		inheritedReactorPropertyFileNames.forEach { add(base / it) }
		add(base / ReactorConfig.DIR_REACTOR_CONFIG)
		addAll(reactorConfigCategoryFiles(base, local = false))
	}
	reactorPropertyFileNames.forEach { add(rootDir / it) }
	add(rootDir.gradleDir / ReactorConfig.DIR_REACTOR_CONFIG)
	addAll(reactorConfigCategoryFiles(rootDir.gradleDir))
	extensionDirectories(rootDir, configValues).forEach { dir ->
		add(dir / localReactorPropertyFileName)
		add(dir / localReactorProfilesFileName)
		add(dir / ReactorConfig.DIR_REACTOR_CONFIG)
		addAll(reactorConfigCategoryFiles(dir))
	}
	addAll(baseProfilesFiles(rootDir, configValues))
}.distinct()

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> cachedOnGradle(gradle: Gradle, cacheKey: String, extraKey: (T) -> String, watchedFiles: (T) -> List<File>, compute: () -> T): T {
	val aware = gradle as? ExtensionAware ?: return compute()
	val cache = aware.getOrPutExtra(REACTOR_CACHE_KEY) { ConcurrentHashMap<String, CachedEntry<Any>>() }
	cache[cacheKey]?.let { entry ->
		val value = entry.value as T
		if (extraKey(value) + "|" + fileStatFingerprint(entry.watchedFiles) == entry.fingerprint) return value
	}
	return compute().also { value ->
		val files = watchedFiles(value)
		cache[cacheKey] = CachedEntry(extraKey(value) + "|" + fileStatFingerprint(files), files, value)
	}
}

internal fun cachedReactorBuildState(gradle: Gradle, rootDir: File): ReactorBuildState {
	val start = gradle.startParameter
	val ccActive = isConfigurationCacheRequested(gradle)
	val explicitSysProps = if (ccActive) start.systemPropertiesArgs else null
	val buildDir = cliReactorValue(start.projectProperties, ReactorConfig.KEY_BUILD_DIR)
	val startKey = sortedPropertiesKey(start.projectProperties) + "|" + start.taskNames.csv(",")
	return cachedOnGradle(
		gradle = gradle,
		cacheKey = "state:${rootDir.canonicalPath}",
		extraKey = { state ->
			val known = state.rootConfig.allValues().keys
			val profileNames = state.profiles.keys
			val sysKey = if (explicitSysProps != null) sortedPropertiesKey(explicitSysProps)
			else systemPropertiesKey { it in known || isReactorConfigKey(it) || it.substringBefore('.') in profileNames }
			"$startKey|$sysKey"
		},
		watchedFiles = { state -> reactorConfigWatchedFiles(rootDir, buildDir, state.rootConfig.allValues()) },
		compute = { loadReactorBuildState(rootDir, start.projectProperties, start.taskNames, explicitSysProps) }
	)
}

internal fun cachedReactorConfig(gradle: Gradle, rootDir: File): ReactorConfig = cachedReactorBuildState(gradle, rootDir).rootConfig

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

fun Settings.getGradleProperties(): Map<String, String> = cachedReactorBuildState(gradle, rootDir).fileProperties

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
