package org.jbax

import org.gradle.api.tasks.testing.testng.*
import org.gradle.testing.jacoco.plugins.*
import java.io.*

plugins {
	`java-library`
	jacoco
}

jacoco { toolVersion = versionStrOrDefault(ReactorConfig.CATALOG_LIBS, "jacoco", ReactorConfig.DEFAULT_JACOCO_VERSION) }

val reactorConfig = getReactorConfig()
val moduleName = project.name
val configuredTestFramework = project.testFrameworkKind()
val reactorTestSuite = reactorConfig.testSuite
val reactorRequireTestSuite = reactorConfig.boolean(ReactorConfig.KEY_TEST_REQUIRE_SUITE)
val useBuildJdkForTests = reactorConfig.boolean(ReactorConfig.KEY_TEST_USE_BUILD_JDK)
val requestedTestGroups = parseCsvList(prop("testGroups") ?: reactorConfig.value(ReactorConfig.KEY_TEST_GROUPS))
val excludedTestGroups = reactorConfig.excludedTestGroups(moduleName)
val testReportsEnabled = reactorConfig.boolean(ReactorConfig.KEY_TEST_REPORTS, true)
val forwardedTestProperties = reactorConfig.csvList(ReactorConfig.KEY_TEST_FORWARD_PROPERTIES)
val jacocoExplicitlyRequested = gradle.startParameter.taskNames.any { it.substringAfterLast(':').startsWith("jacoco", ignoreCase = true) }

val privateTestDir = project.privateTestDirectory()
val privateTestSuite = project.privateTestSuite()
if (privateTestDir != null) {
	sourceSets.named("test") {
		(privateTestDir / ReactorConfig.DIR_TEST_JAVA).ifDir()?.let { java.srcDir(it) }
		(privateTestDir / ReactorConfig.DIR_TEST_RESOURCES).ifDir()?.let { resources.srcDir(it) }
	}
	logger.lifecycle("Private tests for :$moduleName: ${privateTestDir.absolutePath}")
}

val useTargetTestLauncher = project.targetJdk() < project.latestJdk() && !useBuildJdkForTests
tasks.withType<Test>().configureEach {
	if (useTargetTestLauncher) javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(project.targetJdk()) })
	if (configuredTestFramework == TestFramework.JUNIT) useJUnitPlatform()
	reports.html.required.set(testReportsEnabled)
	reports.junitXml.required.set(true)
	val taskConfig = reactorConfig.forTask(name)
	taskConfig.optionalDuration(ReactorConfig.KEY_TEST_TIMEOUT)?.let { timeout.set(it) }
	taskConfig.optionalBoundedInt(ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS, min = 1)?.let { maxParallelForks = it }
	val taskJvmArgs = taskConfig.whitespaceArgs(ReactorConfig.KEY_TEST_JVM_ARGS)
	val extraJvmArgs = mutableListOf<String>()
	var explicitMaxHeap: String? = null
	taskJvmArgs.forEach { arg ->
		when {
			arg.startsWith("-Xmx") && arg.length > 4 && arg[4] != '=' -> explicitMaxHeap = arg.removePrefix("-Xmx")
			arg.startsWith("-Xms") && arg.length > 4 && arg[4] != '=' -> minHeapSize = arg.removePrefix("-Xms")
			else -> extraJvmArgs += arg
		}
	}
	(explicitMaxHeap ?: taskConfig[ReactorConfig.KEY_TEST_MAX_HEAP])?.let { maxHeapSize = it }
	if (extraJvmArgs.isNotEmpty()) jvmArgs(extraJvmArgs)
	forwardedTestProperties.forEach { forwardConfiguredProperty(it) }
}

val defaultSuiteFile = file(reactorTestSuite)
private val defaultTestNgParallelism = if (configuredTestFramework == TestFramework.TESTNG) parseTestNgSuiteParallelism(defaultSuiteFile) else null
val explicitSuiteProp = prop("suiteFile")
val groupsOnly = requestedTestGroups.isNotEmpty() && explicitSuiteProp == null

private fun Test.configureFrameworkTests(
	include: List<String> = emptyList(),
	exclude: List<String> = emptyList(),
	parallelism: TestNgSuiteParallelism? = defaultTestNgParallelism,
	extraTestNg: TestNGOptions.() -> Unit = {}
) {
	when (configuredTestFramework) {
		TestFramework.TESTNG -> configureTestNg(testReportsEnabled, outputSubdir = this.name.takeUnless { it == "test" }, parallelism = parallelism) {
			extraTestNg()
			if (include.isNotEmpty()) includeGroups(*include.toTypedArray())
			if (exclude.isNotEmpty()) excludeGroups(*exclude.toTypedArray())
		}
		TestFramework.JUNIT -> useJUnitPlatform {
			if (include.isNotEmpty()) includeTags(*include.toTypedArray())
			if (exclude.isNotEmpty()) excludeTags(*exclude.toTypedArray())
		}
		TestFramework.NONE -> {}
	}
}

private fun registerTestNgSuiteTask(taskName: String, suiteXml: File, verifyExists: Boolean = false) {
	registerOptInTestTask(taskName, "Runs TestNG suite ${suiteXml.name}.") {
		if (verifyExists) doFirst { if (!suiteXml.isFile) fail("BUILD FAILURE: TestNG suite '${suiteXml.path}' not found for task '$taskName'.") }
		configureTestNg(testReportsEnabled) { suites(suiteXml) }
	}
}

tasks.named<Test>("test").configure {
	inputs.property("testGroups", requestedTestGroups.csv(","))
	when (configuredTestFramework) {
		TestFramework.TESTNG -> {
			val publicSuite = file(explicitSuiteProp ?: reactorTestSuite)
			val suiteFiles = if (groupsOnly) emptyList() else listOfNotNull(publicSuite.ifFile(), privateTestSuite?.takeIf { it != publicSuite }?.ifFile())
			val mergedExcludes = if (requestedTestGroups.isEmpty() && excludedTestGroups.isNotEmpty()) (excludedTestGroups + parseTestNgSuiteExcludes(suiteFiles)).distinct() else emptyList()
			inputs.property("excludedTestGroups", mergedExcludes.csv(","))
			doFirst {
				if (!groupsOnly && reactorRequireTestSuite && suiteFiles.isEmpty()) fail("BUILD FAILURE: Project '$moduleName' has no TestNG suite. Expected ${publicSuite.path} or a private test repository suite.")
			}
			configureFrameworkTests(include = requestedTestGroups, exclude = mergedExcludes, parallelism = if (groupsOnly) defaultTestNgParallelism else null) { suiteFiles.forEach { suites(it) } }
		}
		TestFramework.JUNIT -> {
			val activeExcludes = if (requestedTestGroups.isEmpty()) excludedTestGroups else emptyList()
			inputs.property("excludedTestGroups", activeExcludes.csv(","))
			configureFrameworkTests(include = requestedTestGroups, exclude = activeExcludes)
		}
		TestFramework.NONE -> {}
	}
}

if (configuredTestFramework != TestFramework.NONE) {
	registerOptInTestTask("allTests", "Runs all tests in this module with no group or tag exclusions.") { configureFrameworkTests() }

	reactorConfig.configuredTestSuites(moduleName).forEach { (taskName, entry) ->
		val (spec, moduleScoped) = entry
		if (spec.endsWith(".xml", ignoreCase = true)) {
			if (configuredTestFramework != TestFramework.TESTNG) return@forEach
			val suiteXml = file(spec)
			if (!moduleScoped && !suiteXml.isFile) return@forEach
			registerTestNgSuiteTask(taskName, suiteXml, verifyExists = true)
		} else {
			val groups = parseCsvList(spec)
			if (groups.isEmpty()) return@forEach
			registerOptInTestTask(taskName, "Runs tests in group(s)/tag(s): ${groups.csv()}.") { configureFrameworkTests(include = groups) }
		}
	}

	if (configuredTestFramework == TestFramework.TESTNG) {
		val suitePatterns = reactorConfig.testSuitePatterns(moduleName)
		val suiteBaseDir = defaultSuiteFile.parentFile ?: file(ReactorConfig.DIR_TEST_RESOURCES)
		if (suitePatterns.isNotEmpty() && suiteBaseDir.isDirectory) {
			discoverTestSuiteFiles(suiteBaseDir, suitePatterns, defaultSuiteFile).forEach { (taskName, suiteXml) -> registerTestNgSuiteTask(taskName, suiteXml) }
		}
	}
}

configureStrictTestEnforcement()

gradle.taskGraph.whenReady {
	val jacocoInGraph = jacocoExplicitlyRequested || allTasks.any { it.name.startsWith("jacoco", ignoreCase = true) }
	tasks.withType<Test>().configureEach { extensions.findByType(JacocoTaskExtension::class.java)?.isEnabled = jacocoInGraph }
}

tasks.withType<JacocoReport>().configureEach {
	reports { html.required.set(true); csv.required.set(true); xml.required.set(true) }
}
