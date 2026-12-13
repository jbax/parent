package org.jbax

import org.gradle.testing.jacoco.plugins.*

plugins {
	`java-library`
	jacoco
}

jacoco { toolVersion = versionStrOrDefault(ReactorConfig.CATALOG_LIBS, "jacoco", ReactorConfig.DEFAULT_JACOCO_VERSION) }

val reactorConfig = getReactorConfig()
val configuredTestFramework = project.testFrameworkKind()
val reactorTestSuite = reactorConfig.testSuite
val reactorRequireTestSuite = reactorConfig.boolean(ReactorConfig.KEY_TEST_REQUIRE_SUITE)
val useBuildJdkForTests = reactorConfig.boolean(ReactorConfig.KEY_TEST_USE_BUILD_JDK)
val configuredTestTimeout = reactorConfig.optionalDuration(ReactorConfig.KEY_TEST_TIMEOUT)
val testReportsEnabled = reactorConfig.boolean(ReactorConfig.KEY_TEST_REPORTS, true)
val forwardedTestProperties = reactorConfig.csvList(ReactorConfig.KEY_TEST_FORWARD_PROPERTIES)
val configuredTestJvmArgs = parseWhitespaceArgs(reactorConfig.value(ReactorConfig.KEY_TEST_JVM_ARGS))
val configuredTestMaxHeap = reactorConfig[ReactorConfig.KEY_TEST_MAX_HEAP]
val jacocoExplicitlyRequested = gradle.startParameter.taskNames.any { it.substringAfterLast(':').startsWith("jacoco", ignoreCase = true) }

val privateTestDir = project.privateTestDirectory()
val privateTestSuite = project.privateTestSuite()
if (privateTestDir != null) {
	sourceSets.named("test") {
		(privateTestDir / ReactorConfig.DIR_TEST_JAVA).ifDir()?.let { java.srcDir(it) }
		(privateTestDir / ReactorConfig.DIR_TEST_RESOURCES).ifDir()?.let { resources.srcDir(it) }
	}
	logger.lifecycle("Private tests for :${project.name}: ${privateTestDir.absolutePath}")
}

val useTargetTestLauncher = project.targetJdk() < project.latestJdk() && !useBuildJdkForTests
tasks.withType<Test>().configureEach {
	if (useTargetTestLauncher) javaLauncher.set(javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(project.targetJdk()) })
	reports.html.required.set(testReportsEnabled)
	reports.junitXml.required.set(true)
	when (configuredTestFramework) {
		TestFramework.TESTNG -> {
			val publicSuite = file(prop("suiteFile") ?: reactorTestSuite)
			val suiteFiles = buildList {
				if (publicSuite.isFile) add(publicSuite)
				if (privateTestSuite != null && privateTestSuite.isFile && privateTestSuite != publicSuite) add(privateTestSuite)
			}
			val moduleName = project.name
			doFirst {
				if (reactorRequireTestSuite && suiteFiles.isEmpty()) fail("BUILD FAILURE: Project '$moduleName' has no TestNG suite. Expected ${publicSuite.path} or a private test repository suite.")
			}
			useTestNG {
				suiteFiles.forEach { suites(it) }
				useDefaultListeners = testReportsEnabled
				outputDirectory = layout.buildDirectory.dir("reports/testng").file
			}
		}
		TestFramework.JUNIT -> useJUnitPlatform()
		TestFramework.NONE -> {}
	}
	configuredTestTimeout?.let { timeout.set(it) }
	configuredTestMaxHeap?.let { maxHeapSize = it }
	if (configuredTestJvmArgs.isNotEmpty()) jvmArgs(configuredTestJvmArgs)
	forwardedTestProperties.forEach { forwardConfiguredProperty(it) }
}

configureStrictTestEnforcement()

gradle.taskGraph.whenReady {
	val jacocoInGraph = jacocoExplicitlyRequested || allTasks.any { it.name.startsWith("jacoco", ignoreCase = true) }
	tasks.withType<Test>().configureEach { extensions.findByType(JacocoTaskExtension::class.java)?.isEnabled = jacocoInGraph }
}

tasks.withType<JacocoReport>().configureEach {
	reports { html.required.set(true); csv.required.set(true); xml.required.set(true) }
}
