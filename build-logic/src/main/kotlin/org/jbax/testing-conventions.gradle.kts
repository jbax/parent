package org.jbax

import org.gradle.testing.jacoco.plugins.*
import java.time.*

plugins {
	`java-library`
	jacoco
}

jacoco {
	toolVersion = versionStr(ReactorConfig.CATALOG_LIBS, "jacoco")
}

val reactorConfig = getReactorConfig()
val configuredTestFramework = project.testFrameworkKind()
val reactorTestSuite = reactorConfig.value(ReactorConfig.KEY_TEST_SUITE, ReactorConfig.FILE_DEFAULT_TESTNG_SUITE)
val reactorRequireTestSuite = reactorConfig.value(ReactorConfig.KEY_TEST_REQUIRE_SUITE, "false").toBoolean()
val useBuildJdkForTests = reactorConfig.value(ReactorConfig.KEY_TEST_USE_BUILD_JDK, "false").toBoolean()
val configuredTestTimeout = reactorConfig.optionalDuration(ReactorConfig.KEY_TEST_TIMEOUT)
val testReportsEnabled = reactorConfig.strictBoolean(ReactorConfig.KEY_TEST_REPORTS) ?: true
val forwardedTestProperties = parseCsvList(reactorConfig.rawValue(ReactorConfig.KEY_TEST_FORWARD_PROPERTIES).orEmpty())
val jacocoExplicitlyRequested = gradle.startParameter.taskNames.any {
	it.substringAfterLast(':').startsWith("jacoco", ignoreCase = true)
}

if (project.isBackportBuild() && !useBuildJdkForTests) {
	tasks.withType<Test>().configureEach {
		javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(project.targetJdk()) })
	}
}

val privateTestDir = project.privateTestDirectory()
val privateTestSuite = project.privateTestSuite()
if (privateTestDir != null) {
	sourceSets.named("test") {
		privateTestDir.resolve(ReactorConfig.DIR_TEST_JAVA).takeIf { it.isDirectory }?.let { java.srcDir(it) }
		privateTestDir.resolve(ReactorConfig.DIR_TEST_RESOURCES).takeIf { it.isDirectory }?.let { resources.srcDir(it) }
	}
	logger.lifecycle("Private tests for :${project.name}: ${privateTestDir.absolutePath}")
}

/// Forwards a configured `sysProp[:ENV_VAR][=default]` entry into the forked test JVM.
fun Test.forwardConfiguredProperty(spec: String) {
	val eq = spec.indexOf('=')
	val left = if (eq >= 0) spec.substring(0, eq).trim() else spec.trim()
	val defaultValue = if (eq >= 0) spec.substring(eq + 1).trim() else null
	val colon = left.indexOf(':')
	val sysProp = (if (colon >= 0) left.substring(0, colon) else left).trim()
	val envVar = if (colon >= 0) left.substring(colon + 1).trim().takeIf { it.isNotEmpty() } else null
	if (sysProp.isEmpty()) return
	val value = System.getProperty(sysProp) ?: envVar?.let(System::getenv) ?: defaultValue ?: return
	systemProperty(sysProp, value)
	if (envVar != null) environment(envVar, value)
}

tasks.withType<Test>().configureEach {
	extensions.findByType(JacocoTaskExtension::class.java)?.isEnabled = jacocoExplicitlyRequested
	reports.html.required.set(testReportsEnabled)
	reports.junitXml.required.set(true)
	when (configuredTestFramework) {
		TestFramework.TESTNG -> {
			val suiteOverride = findProperty("suiteFile")?.toString()
			val publicSuite = file(if (suiteOverride.isNullOrEmpty()) reactorTestSuite else suiteOverride)
			val suiteFiles = buildList {
				if (publicSuite.isFile) add(publicSuite)
				if (privateTestSuite != null && privateTestSuite.isFile && privateTestSuite != publicSuite) add(privateTestSuite)
			}
			val moduleName = project.name
			doFirst {
				if (reactorRequireTestSuite && suiteFiles.isEmpty()) {
					throw GradleException(
						"BUILD FAILURE: Project '$moduleName' has no TestNG suite. " +
							"Expected ${publicSuite.path} or a private test repository suite."
					)
				}
			}
			useTestNG {
				suiteFiles.forEach { suites(it) }
				useDefaultListeners = testReportsEnabled
				outputDirectory = layout.buildDirectory.dir("reports/testng").get().asFile
			}
		}
		TestFramework.JUNIT -> useJUnitPlatform()
		TestFramework.NONE -> {}
	}
	configuredTestTimeout?.let { timeout.set(it) }
	forwardedTestProperties.forEach { forwardConfiguredProperty(it) }
}

configureStrictTestEnforcement()

gradle.taskGraph.whenReady {
	val jacocoInGraph = jacocoExplicitlyRequested || allTasks.any {
		it.name.startsWith("jacoco", ignoreCase = true)
	}
	tasks.withType<Test>().configureEach {
		extensions.findByType(JacocoTaskExtension::class.java)?.isEnabled = jacocoInGraph
	}
}

tasks.withType<JacocoReport>().configureEach {
	reports {
		html.required.set(true)
		csv.required.set(true)
		xml.required.set(true)
	}
}
