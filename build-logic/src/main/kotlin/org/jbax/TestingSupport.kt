package org.jbax

import org.gradle.api.*
import org.gradle.api.logging.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.testing.*
import org.gradle.api.tasks.testing.testng.*
import java.io.*

/// Optional TestNG `<suite>` parallelism attributes (`parallel`, `thread-count`).
internal data class TestNgSuiteParallelism(val parallel: String?, val threadCount: Int?)

private const val TEST_SUITE_TASK_PREFIX = "testSuite"
private val SUITE_OPEN_TAG_REGEX = Regex("""<suite\b([^>]*)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val SUITE_PARALLELISM_ATTR_REGEX = Regex("""\b(parallel|thread-count)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val SUITE_EXCLUDE_TAG_REGEX = Regex("""<exclude\b[^>]*\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val SUITE_SLUG_SPLIT_REGEX = Regex("[^A-Za-z0-9]+")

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
