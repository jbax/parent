package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class StrictTestEnforcementTestKitTest {
	@TempDir lateinit var tempDir: File

	companion object {
		private const val JUNIT5_CATALOG = """
			[versions]
			java = "27"
			jacoco = "0.8.16"
			junit5 = "5.10.2"
			junit-platform = "1.10.2"

			[libraries]
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit5" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version.ref = "junit-platform" }
		"""

		private const val DISABLED_JUNIT5_TEST = """
			package demo;
			import org.junit.jupiter.api.*;
			class SampleTest {
				@Disabled("intentionally off") @Test void off() {}
				@Test void active() {}
			}
		"""

		private const val SKIPPED_JUNIT5_TEST = """
			package demo;
			import org.junit.jupiter.api.*;
			class SampleTest {
				@Test void skipped() { Assumptions.assumeTrue(false); }
			}
		"""
	}

	private fun runGradle(projectDir: File, vararg args: String): GradleRunner =
		GradleRunner.create()
			.withProjectDir(projectDir)
			.withPluginClasspath()
			.withArguments(*args, "--stacktrace")

	private fun writeCatalog(root: File, content: String) {
		File(root, "gradle/libs.versions.toml").apply {
			parentFile.mkdirs()
			writeText(content.trimIndent() + "\n")
		}
	}

	private fun writeConventionsBuild(dir: File, extra: String = "") {
		File(dir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.testing-conventions")
			}
			repositories { mavenCentral() }
			""".trimIndent() + "\n" + if (extra.isBlank()) "" else extra.trimIndent() + "\n"
		)
	}

	private fun writeTestFile(root: File, relPath: String, content: String): File =
		File(root, "src/test/java/$relPath").apply {
			parentFile.mkdirs()
			writeText(content.trimIndent() + "\n")
		}

	private fun clearTestSources(root: File) {
		File(root, "src/test/java").deleteRecursively()
	}

	@Test
	fun `TestNG strict enforcement catches SkipException, BeforeMethod failure, dependsOnMethods skip, enabled=false, and Ignore`() {
		val root = File(tempDir, "testng-strict").apply { mkdirs() }
		writeCatalog(
			root,
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			testng = "7.10.2"

			[libraries]
			testng = { module = "org.testng:testng", version.ref = "testng" }
			"""
		)
		File(root, "gradle/reactor.properties").writeText("reactor.test.framework=testng\nreactor.test.require-suite=false\n")
		File(root, "settings.gradle.kts").writeText("rootProject.name = \"testng-mod\"\n")
		writeConventionsBuild(root)

		writeTestFile(
			root,
			"demo/CleanTest.java",
			"""
			package demo;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class CleanTest {
				@Test public void passes() { assertEquals(2 + 2, 4); }
			}
			"""
		)
		assertEquals(TaskOutcome.SUCCESS, runGradle(root, "test").build().task(":test")?.outcome)

		val failureCases = listOf(
			Triple(
				"demo/SkipExceptionTest.java",
				"""
				package demo;
				import org.testng.*;
				import org.testng.annotations.*;
				public class SkipExceptionTest {
					@Test public void dynamicallySkipped() { throw new SkipException("skip me"); }
				}
				""",
				"were skipped"
			),
			Triple(
				"demo/BeforeMethodFailTest.java",
				"""
				package demo;
				import org.testng.annotations.*;
				public class BeforeMethodFailTest {
					@BeforeMethod public void brokenSetup() { throw new RuntimeException("setup boom"); }
					@Test public void neverRuns() {}
				}
				""",
				"were skipped"
			),
			Triple(
				"demo/DependsOnSkipTest.java",
				"""
				package demo;
				import org.testng.annotations.*;
				import static org.testng.Assert.*;
				public class DependsOnSkipTest {
					@Test public void upstream() { fail("upstream failed"); }
					@Test(dependsOnMethods = "upstream") public void downstream() {}
				}
				""",
				"were skipped"
			),
			Triple(
				"demo/DisabledAnnotationTest.java",
				"""
				package demo;
				import org.testng.annotations.*;
				public class DisabledAnnotationTest {
					@Test(enabled = false) public void turnedOff() {}
				}
				""",
				"@org.testng.annotations.Test(enabled = false)"
			),
			Triple(
				"demo/IgnoredMethodTest.java",
				"""
				package demo;
				import org.testng.annotations.*;
				public class IgnoredMethodTest {
					@Ignore @Test public void ignored() {}
				}
				""",
				"@org.testng.annotations.Ignore"
			)
		)

		for ((relPath, source, expectedOutput) in failureCases) {
			clearTestSources(root)
			writeTestFile(root, relPath, source)
			val result = runGradle(root, "test").buildAndFail()
			assertEquals(TaskOutcome.FAILED, result.task(":test")?.outcome, relPath)
			assertTrue(result.output.contains(expectedOutput), result.output)
		}

		clearTestSources(root)
		writeTestFile(root, "demo/pkg/package-info.java", "@org.testng.annotations.Ignore\npackage demo.pkg;")
		writeTestFile(
			root,
			"demo/pkg/PkgIgnoredTest.java",
			"""
			package demo.pkg;
			import org.testng.annotations.*;
			public class PkgIgnoredTest {
				@Test public void ok() {}
			}
			"""
		)
		val pkgIgnoredRun = runGradle(root, "test").buildAndFail()
		assertEquals(TaskOutcome.FAILED, pkgIgnoredRun.task(":test")?.outcome)
		assertTrue(pkgIgnoredRun.output.contains("demo.pkg.package-info"), pkgIgnoredRun.output)
	}

	@Test
	fun `JUnit 5 strict enforcement catches Assumptions abort and Disabled without TestNG on classpath`() {
		val root = File(tempDir, "junit5-strict").apply { mkdirs() }
		writeCatalog(root, JUNIT5_CATALOG)
		File(root, "gradle/reactor.properties").writeText("reactor.test.framework=junit\n")
		File(root, "settings.gradle.kts").writeText("rootProject.name = \"junit5-mod\"\n")
		writeConventionsBuild(root)

		writeTestFile(
			root,
			"demo/CleanJUnit5Test.java",
			"""
			package demo;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class CleanJUnit5Test {
				@Test void ok() { assertEquals(4, 2 + 2); }
			}
			"""
		)
		assertEquals(TaskOutcome.SUCCESS, runGradle(root, "test").build().task(":test")?.outcome)

		val failureCases = listOf(
			Triple("demo/SampleTest.java", SKIPPED_JUNIT5_TEST, "test(s) were skipped"),
			Triple("demo/SampleTest.java", DISABLED_JUNIT5_TEST, "@org.junit.jupiter.api.Disabled"),
			Triple(
				"demo/DisabledClassTest.java",
				"""
				package demo;
				import org.junit.jupiter.api.*;
				@Disabled("class wip")
				class DisabledClassTest {
					@Test void off() {}
				}
				""",
				"demo.DisabledClassTest has forbidden @org.junit.jupiter.api.Disabled"
			)
		)

		for ((relPath, source, expectedOutput) in failureCases) {
			clearTestSources(root)
			writeTestFile(root, relPath, source)
			val result = runGradle(root, "test").buildAndFail()
			assertEquals(TaskOutcome.FAILED, result.task(":test")?.outcome)
			assertTrue(result.output.contains(expectedOutput), result.output)
		}
	}

	@Test
	fun `JUnit 4 strict enforcement catches Assume failure and Ignore without TestNG on classpath`() {
		val root = File(tempDir, "junit4-strict").apply { mkdirs() }
		writeCatalog(
			root,
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			junit4 = "4.13.2"

			[libraries]
			junit4 = { module = "junit:junit", version.ref = "junit4" }
			"""
		)
		File(root, "gradle/reactor.properties").writeText("reactor.test.framework=none\n")
		File(root, "settings.gradle.kts").writeText("rootProject.name = \"junit4-mod\"\n")
		writeConventionsBuild(
			root,
			"""
			dependencies {
				testImplementation(libs.junit4)
			}
			tasks.test {
				useJUnit()
			}
			"""
		)

		writeTestFile(
			root,
			"demo/CleanJUnit4Test.java",
			"""
			package demo;
			import org.junit.*;
			import static org.junit.Assert.*;
			public class CleanJUnit4Test {
				@Test public void ok() { assertEquals(4, 2 + 2); }
			}
			"""
		)
		assertEquals(TaskOutcome.SUCCESS, runGradle(root, "test").build().task(":test")?.outcome)

		clearTestSources(root)
		writeTestFile(
			root,
			"demo/AssumeSkipJUnit4Test.java",
			"""
			package demo;
			import org.junit.*;
			public class AssumeSkipJUnit4Test {
				@Test public void skippedByAssume() { Assume.assumeTrue("skip", false); }
			}
			"""
		)
		val assumeRun = runGradle(root, "test").buildAndFail()
		assertEquals(TaskOutcome.FAILED, assumeRun.task(":test")?.outcome)
		assertTrue(assumeRun.output.contains("test(s) were skipped"), assumeRun.output)

		clearTestSources(root)
		writeTestFile(
			root,
			"demo/IgnoredJUnit4Test.java",
			"""
			package demo;
			import org.junit.*;
			public class IgnoredJUnit4Test {
				@Ignore("later") @Test public void ignored() {}
			}
			"""
		)
		val ignoreRun = runGradle(root, "test").buildAndFail()
		assertEquals(TaskOutcome.FAILED, ignoreRun.task(":test")?.outcome)
		assertTrue(ignoreRun.output.contains("@org.junit.Ignore"), ignoreRun.output)
	}

	@Test
	fun `enforceStrictTests supports reactor properties, per-project ext, settings extra propagation, and CLI overrides`() {
		val root = File(tempDir, "config-precedence").apply { mkdirs() }
		writeCatalog(root, JUNIT5_CATALOG)
		val reactorProps = File(root, "gradle/reactor.properties").apply {
			writeText("reactor.modules.dir=modules\nreactor.test.framework=junit\n")
		}

		fun createModule(name: String, buildExtra: String, testSource: String) {
			val dir = File(root, "modules/$name").apply { mkdirs() }
			writeConventionsBuild(dir, buildExtra)
			writeTestFile(dir, "demo/SampleTest.java", testSource)
		}

		createModule("defaultStrict", "", DISABLED_JUNIT5_TEST)
		createModule("projectOptOut", "ext[\"enforceStrictTests\"] = false", SKIPPED_JUNIT5_TEST)
		createModule("projectStrict", "ext[\"enforceStrictTests\"] = true", DISABLED_JUNIT5_TEST)
		createModule("settingsStrict", "", SKIPPED_JUNIT5_TEST)

		val settingsFile = File(root, "settings.gradle.kts").apply {
			writeText("rootProject.name = \"precedence-lab\"\nplugins { id(\"org.jbax.reactor-view\") }\n")
		}

		// 1. Default enabled: fails with zero configuration.
		val defaultFail = runGradle(root, ":defaultStrict:test").buildAndFail()
		assertTrue(defaultFail.output.contains("@org.junit.jupiter.api.Disabled"), defaultFail.output)

		// 2. Per-project ext["enforceStrictTests"] = false allows skipped/disabled test to pass.
		assertEquals(TaskOutcome.SUCCESS, runGradle(root, ":projectOptOut:test").build().task(":projectOptOut:test")?.outcome)

		// 3. CLI -PenforceStrictTests=true and -Preactor.test.strict=true override per-project opt-out and invalidate UP-TO-DATE cache.
		val cliForceFail = runGradle(root, ":projectOptOut:test", "-PenforceStrictTests=true").buildAndFail()
		assertEquals(TaskOutcome.FAILED, cliForceFail.task(":projectOptOut:test")?.outcome)
		assertTrue(cliForceFail.output.contains("test(s) were skipped"), cliForceFail.output)

		val cliReactorKeyFail = runGradle(root, ":projectOptOut:test", "-Preactor.test.strict=true").buildAndFail()
		assertEquals(TaskOutcome.FAILED, cliReactorKeyFail.task(":projectOptOut:test")?.outcome)
		assertTrue(cliReactorKeyFail.output.contains("test(s) were skipped"), cliReactorKeyFail.output)

		// 4. CLI -PenforceStrictTests=false overrides default and per-project ext["enforceStrictTests"] = true.
		val cliDisablePass = runGradle(root, ":defaultStrict:test", ":projectStrict:test", "-PenforceStrictTests=false").build()
		assertEquals(TaskOutcome.SUCCESS, cliDisablePass.task(":defaultStrict:test")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, cliDisablePass.task(":projectStrict:test")?.outcome)

		// 5. reactor.test.strict=false in gradle/reactor.properties disables globally while per-project ext=true still enforces.
		reactorProps.writeText("reactor.modules.dir=modules\nreactor.test.framework=junit\nreactor.test.strict=false\n")
		assertEquals(TaskOutcome.SUCCESS, runGradle(root, ":defaultStrict:test", "--rerun").build().task(":defaultStrict:test")?.outcome)
		val propOverriddenByProject = runGradle(root, ":projectStrict:test").buildAndFail()
		assertTrue(propOverriddenByProject.output.contains("@org.junit.jupiter.api.Disabled"), propOverriddenByProject.output)
		val propOverriddenByCli = runGradle(root, ":defaultStrict:test", "-Preactor.test.strict=true").buildAndFail()
		assertTrue(propOverriddenByCli.output.contains("@org.junit.jupiter.api.Disabled"), propOverriddenByCli.output)

		// 6. Global settings extra["enforceStrictTests"] = false overrides reactor.test.strict=true, with selective opt-in.
		reactorProps.writeText("reactor.modules.dir=modules\nreactor.test.framework=junit\nreactor.test.strict=true\n")
		settingsFile.writeText(
			"""
			rootProject.name = "precedence-lab"
			plugins { id("org.jbax.reactor-view") }
			extra["enforceStrictTests"] = false
			gradle.beforeProject {
				if (name == "settingsStrict") extra["enforceStrictTests"] = true
			}
			""".trimIndent() + "\n"
		)

		assertEquals(TaskOutcome.SUCCESS, runGradle(root, ":defaultStrict:test", "--rerun").build().task(":defaultStrict:test")?.outcome)
		assertTrue(runGradle(root, ":projectStrict:test").buildAndFail().output.contains("@org.junit.jupiter.api.Disabled"))
		assertTrue(runGradle(root, ":settingsStrict:test").buildAndFail().output.contains("test(s) were skipped"))

		// 7. CLI -PenforceStrictTests=true overrides global settings extra["enforceStrictTests"] = false.
		val cliOverridesSettingsFail = runGradle(root, ":defaultStrict:test", "-PenforceStrictTests=true").buildAndFail()
		assertEquals(TaskOutcome.FAILED, cliOverridesSettingsFail.task(":defaultStrict:test")?.outcome)
		assertTrue(cliOverridesSettingsFail.output.contains("@org.junit.jupiter.api.Disabled"), cliOverridesSettingsFail.output)

		// 8. CLI -PenforceStrictTests=false overrides selective per-project opt-in.
		val cliOverridesSelectivePass = runGradle(root, ":projectStrict:test", "--rerun", ":settingsStrict:test", "--rerun", "-PenforceStrictTests=false").build()
		assertEquals(TaskOutcome.SUCCESS, cliOverridesSelectivePass.task(":projectStrict:test")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, cliOverridesSelectivePass.task(":settingsStrict:test")?.outcome)
	}

	@Test
	fun `standalone build without reactor-view respects gradle extra in settings and CLI override`() {
		val root = File(tempDir, "standalone-settings-extra").apply { mkdirs() }
		writeCatalog(root, JUNIT5_CATALOG)
		File(root, "gradle/reactor.properties").writeText("reactor.test.framework=junit\n")
		File(root, "settings.gradle.kts").writeText("rootProject.name = \"standalone\"\ngradle.extra[\"enforceStrictTests\"] = false\n")
		writeConventionsBuild(root)
		writeTestFile(root, "demo/SampleTest.java", DISABLED_JUNIT5_TEST)

		assertEquals(TaskOutcome.SUCCESS, runGradle(root, "test").build().task(":test")?.outcome)
		val forced = runGradle(root, "test", "-PenforceStrictTests=true").buildAndFail()
		assertEquals(TaskOutcome.FAILED, forced.task(":test")?.outcome)
		assertTrue(forced.output.contains("@org.junit.jupiter.api.Disabled"), forced.output)
	}

	@Test
	fun `require-executed guard catches zero executed tests on both TestNG and JUnit 5 while skipping NO-SOURCE and UP-TO-DATE`() {
		// 1. TestNG: empty suite fails when reactor.test.require-executed=true, passes when false, passes on real test & UP-TO-DATE.
		val testNgRoot = File(tempDir, "require-exec-testng").apply { mkdirs() }
		writeCatalog(
			testNgRoot,
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			testng = "7.10.2"

			[libraries]
			testng = { module = "org.testng:testng", version.ref = "testng" }
			"""
		)
		File(testNgRoot, "gradle/reactor.properties").writeText(
			"reactor.test.framework=testng\nreactor.test.require-suite=false\nreactor.test.require-executed=true\n"
		)
		File(testNgRoot, "settings.gradle.kts").writeText("rootProject.name = \"testng-mod\"\n")
		writeConventionsBuild(testNgRoot, "tasks.withType<Test>().configureEach { failOnNoDiscoveredTests.set(false) }")

		// NO-SOURCE passes cleanly without tripping the guard.
		assertEquals(TaskOutcome.NO_SOURCE, runGradle(testNgRoot, "test").build().task(":test")?.outcome)

		writeTestFile(
			testNgRoot,
			"demo/PassingNgTest.java",
			"""
			package demo;
			import org.testng.annotations.*;
			public class PassingNgTest {
				@Test public void ok() {}
			}
			"""
		)
		val emptySuite = File(testNgRoot, "src/test/resources/empty.xml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
				<suite name="Empty"><test name="None"><classes/></test></suite>
				""".trimIndent() + "\n"
			)
		}
		val testNgZeroFail = runGradle(testNgRoot, "test", "-PsuiteFile=${emptySuite.path}").buildAndFail()
		assertEquals(TaskOutcome.FAILED, testNgZeroFail.task(":test")?.outcome)
		assertTrue(testNgZeroFail.output.contains("0 tests executed"), testNgZeroFail.output)

		val testNgDisabledPass = runGradle(testNgRoot, "test", "-PsuiteFile=${emptySuite.path}", "-Preactor.test.require-executed=false").build()
		assertEquals(TaskOutcome.SUCCESS, testNgDisabledPass.task(":test")?.outcome)

		val validSuite = File(testNgRoot, "src/test/resources/testng.xml").apply {
			writeText(
				"""
				<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
				<suite name="Valid"><test name="All"><classes><class name="demo.PassingNgTest"/></classes></test></suite>
				""".trimIndent() + "\n"
			)
		}
		assertEquals(TaskOutcome.SUCCESS, runGradle(testNgRoot, "test", "-PsuiteFile=${validSuite.path}").build().task(":test")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, runGradle(testNgRoot, "test", "-PsuiteFile=${validSuite.path}").build().task(":test")?.outcome)

		// 2. JUnit 5: test classes with 0 @Test methods fail when reactor.test.require-executed=true, pass when false, pass on real test & UP-TO-DATE.
		val junitRoot = File(tempDir, "require-exec-junit").apply { mkdirs() }
		writeCatalog(junitRoot, JUNIT5_CATALOG)
		File(junitRoot, "gradle/reactor.properties").writeText(
			"reactor.test.framework=junit\nreactor.test.require-executed=true\n"
		)
		File(junitRoot, "settings.gradle.kts").writeText("rootProject.name = \"junit-mod\"\n")
		writeConventionsBuild(junitRoot, "tasks.withType<Test>().configureEach { failOnNoDiscoveredTests.set(false) }")

		// NO-SOURCE passes cleanly without tripping the guard.
		assertEquals(TaskOutcome.NO_SOURCE, runGradle(junitRoot, "test").build().task(":test")?.outcome)

		writeTestFile(
			junitRoot,
			"demo/NotATestHelper.java",
			"""
			package demo;
			class NotATestHelper {
				void helperOnly() {}
			}
			"""
		)
		val junitZeroFail = runGradle(junitRoot, "test").buildAndFail()
		assertEquals(TaskOutcome.FAILED, junitZeroFail.task(":test")?.outcome)
		assertTrue(junitZeroFail.output.contains("0 tests executed"), junitZeroFail.output)

		val junitDisabledPass = runGradle(junitRoot, "test", "-Preactor.test.require-executed=false").build()
		assertEquals(TaskOutcome.SUCCESS, junitDisabledPass.task(":test")?.outcome)

		writeTestFile(
			junitRoot,
			"demo/PassingJunitTest.java",
			"""
			package demo;
			import org.junit.jupiter.api.*;
			class PassingJunitTest {
				@Test void ok() {}
			}
			"""
		)
		assertEquals(TaskOutcome.SUCCESS, runGradle(junitRoot, "test").build().task(":test")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, runGradle(junitRoot, "test").build().task(":test")?.outcome)
	}
}
