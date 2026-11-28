package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.time.*

class ReactorProfilesTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `duration parser handles units and rejects invalid values`() {
		assertEquals(Duration.ofMillis(500), parseReactorDuration("500ms", "test"))
		assertEquals(Duration.ofSeconds(15), parseReactorDuration("15s", "test"))
		assertEquals(Duration.ofMinutes(5), parseReactorDuration("5m", "test"))
		assertEquals(Duration.ofHours(2), parseReactorDuration("2h", "test"))
		assertThrows(Exception::class.java) { parseReactorDuration("15", "test") }
		assertThrows(Exception::class.java) { parseReactorDuration("0s", "test") }
		assertThrows(Exception::class.java) { parseReactorDuration("fast", "test") }
	}

	@Test
	fun `inline comments and unknown profile fields are handled strictly`() {
		assertEquals("test --tests *, test", stripInlineComment("test --tests *, test # comma chooses mode"))
		val root = File(tempDir, "profiles-parse").apply { mkdirs() }
		File(root, "gradle/profiles.properties").apply {
			parentFile.mkdirs()
			writeText(
				"""
				quickcheck.run=compile
				quickcheck.choose=test --tests *, test # inline comment
				quickcheck.reject=javadoc, spotbugs*
				quickcheck.timeout=15s
				quickcheck.reactor.test.reports=false
				""".trimIndent() + "\n"
			)
		}
		val loaded = loadReactorProfiles(root, emptyMap(), mapOf("quickcheck.timeout" to "25s"))
		val qc = loaded["quickcheck"] ?: fail("Expected quickcheck profile")
		assertEquals(listOf("compileJava", "compileTestJava"), qc.expandedRunTasks())
		assertEquals(2, qc.choose.size)
		assertEquals(Duration.ofSeconds(25), qc.timeout)
		assertEquals("false", qc.propertyOverrides["reactor.test.reports"])

		File(root, "gradle/profiles.properties").writeText("quickcheck.timout=15s\n")
		assertThrows(Exception::class.java) { loadReactorProfiles(root, emptyMap(), emptyMap()) }
	}

	private fun createSampleReactor(name: String, includeSlowTest: Boolean = false): File {
		val root = File(tempDir, name).apply { mkdirs() }
		File(root, "gradle/libs.versions.toml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				[versions]
				java = "27"
				pmd = "7.26.0"
				spotbugs = "4.9.8"
				jacoco = "0.8.16"
				junit = "5.11.4"

				[libraries]
				junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit" }
				junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version = "1.11.4" }
				""".trimIndent() + "\n"
			)
		}
		File(root, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(root, "gradle/reactor.properties").writeText(
			"""
			reactor.name=profile-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=junit
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.cpd.min-tokens=15
			reactor.profiles.file=gradle/profiles.properties
			""".trimIndent() + "\n"
		)
		File(root, "gradle/profiles.properties").writeText(
			"""
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test # comma selects filtered or all
			quickcheck.reject=javadoc, jar, shadowJar, spotbugs*, cpd*, jacoco*, check, build, publish*, render-docs, --rerun-tasks
			quickcheck.timeout=30s

			deployall.run=clean compile test render-docs javadoc build
			deployall.timeout=10m
			""".trimIndent() + "\n"
		)
		File(root, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "profile-lab"
			plugins { id("org.jbax.reactor-view") }
			dependencyResolutionManagement {
				repositories { mavenCentral() }
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			""".trimIndent() + "\n"
		)
		File(root, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")

		val appDir = File(root, "modules/app").apply { mkdirs() }
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		File(appDir, "src/main/java/org/example/app/Greeter.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.app;
				/// Simple greeter.
				public final class Greeter {
					/// Returns a greeting.
					public static String hello(String name) { return "hi " + name; }
				}
				""".trimIndent() + "\n"
			)
		}
		val testSrc = File(appDir, "src/test/java/org/example/app").apply { mkdirs() }
		File(testSrc, "AlphaTest.java").writeText(
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class AlphaTest {
				@Test void alphaOne() { assertEquals("hi a", Greeter.hello("a")); }
			}
			""".trimIndent() + "\n"
		)
		File(testSrc, "AlphaExtraTest.java").writeText(
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class AlphaExtraTest {
				@Test void alphaExtra() { assertEquals("hi ae", Greeter.hello("ae")); }
			}
			""".trimIndent() + "\n"
		)
		File(testSrc, "BetaTest.java").writeText(
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class BetaTest {
				@Test void betaOne() { assertEquals("hi b", Greeter.hello("b")); }
			}
			""".trimIndent() + "\n"
		)
		if (includeSlowTest) {
			File(testSrc, "SlowTest.java").writeText(
				"""
				package org.example.app;
				import org.junit.jupiter.api.*;
				class SlowTest {
					@Test void sleeps() throws Exception { Thread.sleep(6000); }
				}
				""".trimIndent() + "\n"
			)
		}
		return root
	}

	private fun runGradle(projectDir: File, vararg args: String): GradleRunner =
		GradleRunner.create()
			.withProjectDir(projectDir)
			.withPluginClasspath()
			.withArguments(*args, "--stacktrace")

	@Test
	fun `jacoco is disabled by default and enabled only when explicitly requested`() {
		val root = createSampleReactor("jacoco-optin")
		val plain = runGradle(root, ":app:test", "-Preactor.test.reports=false").build()
		assertEquals(TaskOutcome.SUCCESS, plain.task(":app:test")?.outcome)
		assertFalse(File(root, "modules/app/build/jacoco/test.exec").exists(), "JaCoCo must NOT run on plain :test")
		assertFalse(File(root, "modules/app/build/reports/tests/test/index.html").exists(), "HTML test reports must respect -Preactor.test.reports=false")

		val withCov = runGradle(root, ":app:test", "--rerun", ":app:jacocoTestReport").build()
		assertEquals(TaskOutcome.SUCCESS, withCov.task(":app:jacocoTestReport")?.outcome)
		assertTrue(File(root, "modules/app/build/jacoco/test.exec").exists(), "JaCoCo must run when :jacocoTestReport is explicitly requested")
		assertTrue(File(root, "modules/app/build/reports/tests/test/index.html").exists(), "HTML test reports default to true")
	}

	@Test
	fun `quickcheck profile supports comma list, glob, star wildcard, and rejects missing or empty tests`() {
		val root = createSampleReactor("quickcheck-modes")

		val missing = runGradle(root, ":app:quickcheck").buildAndFail()
		assertTrue(missing.output.contains("requires selecting a choice"), missing.output)

		val emptyArg = runGradle(root, ":app:quickcheck", "--tests", "").buildAndFail()
		assertTrue(emptyArg.output.contains("empty argument", ignoreCase = true), emptyArg.output)

		val commaOnly = runGradle(root, ":app:quickcheck", "--tests", ",").buildAndFail()
		assertTrue(commaOnly.output.contains("empty pattern found"), commaOnly.output)

		val twoTests = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest, BetaTest", "--warning-mode=all").build()
		assertEquals(TaskOutcome.SUCCESS, twoTests.task(":app:quickcheck")?.outcome)
		assertFalse(twoTests.output.contains("Task.project"), twoTests.output)
		assertFalse(twoTests.output.contains("at execution time has been deprecated"), twoTests.output)
		assertTrue(twoTests.output.contains("Profile 'quickcheck' completed on :app"), twoTests.output)
		val resultsDir = File(root, "modules/app/build/test-results/test")
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.BetaTest.xml").isFile)
		assertFalse(File(resultsDir, "TEST-org.example.app.AlphaExtraTest.xml").exists())

		val globTests = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "Alpha*").build()
		assertEquals(TaskOutcome.SUCCESS, globTests.task(":app:quickcheck")?.outcome)
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaExtraTest.xml").isFile)
		assertFalse(File(resultsDir, "TEST-org.example.app.BetaTest.xml").exists())

		val allTests = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "*").build()
		assertEquals(TaskOutcome.SUCCESS, allTests.task(":app:quickcheck")?.outcome)
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaExtraTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.BetaTest.xml").isFile)
		assertFalse(File(root, "modules/app/build/jacoco/test.exec").exists())
	}

	@Test
	fun `profile guard rejects forbidden tasks and rerun-tasks before execution and enforces timeout`() {
		val root = createSampleReactor("profile-guard", includeSlowTest = true)

		val rejectedTask = runGradle(root, "-Preactor.profile=quickcheck", ":app:javadoc").buildAndFail()
		assertTrue(rejectedTask.output.contains("rejects task ':app:javadoc'"), rejectedTask.output)
		assertNull(rejectedTask.task(":app:compileJava"), "Rejected profile must fail before compiling")

		val rejectedRerun = runGradle(root, "-Preactor.profile=quickcheck", ":app:test", "--tests", "AlphaTest", "--rerun-tasks").buildAndFail()
		assertTrue(rejectedRerun.output.contains("rejects '--rerun-tasks'"), rejectedRerun.output)

		val timedOut = runGradle(root, ":app:quickcheck", "--tests", "SlowTest", "-Pquickcheck.timeout=2s").buildAndFail()
		assertTrue(
			timedOut.output.contains("PROFILE_TIMEOUT_EXCEEDED") || timedOut.output.contains("timed out"),
			timedOut.output
		)
	}

	@Test
	fun `deployall profile runs clean compile test render-docs javadoc build in order`() {
		val root = createSampleReactor("deployall-test")
		val res = runGradle(root, ":app:deployall").build()
		assertEquals(TaskOutcome.SUCCESS, res.task(":app:deployall")?.outcome)
		assertNotNull(res.task(":app:clean"))
		assertNotNull(res.task(":app:compileJava"))
		assertNotNull(res.task(":app:test"))
		assertNotNull(res.task(":app:render-docs"))
		assertNotNull(res.task(":app:javadoc"))
		assertNotNull(res.task(":app:build"))
	}

	@Test
	fun `custom reactor extension scripts compose cleanly with profiles`() {
		val root = createSampleReactor("profiles-with-extensions")
		val extDir = File(root, "custom-ext").apply { mkdirs() }
		val extModulesDir = File(extDir, "modules").apply { mkdirs() }
		File(extDir, "doc-gate.gradle.kts").writeText(
			"""
			tasks.register("custom-doc-review") {
				doLast { println("CUSTOM_DOC_REVIEW_OK:" + project.name) }
			}
			tasks.matching { it.name == "render-docs" }.configureEach {
				dependsOn("custom-doc-review")
			}
			""".trimIndent() + "\n"
		)
		File(extModulesDir, "test-hook.gradle.kts").writeText(
			"""
			import org.gradle.api.tasks.testing.*
			val prep = tasks.register("custom-prep") {
				doLast { println("CUSTOM_PREP_OK:" + project.name) }
			}
			afterEvaluate {
				tasks.register("late-custom-task") {
					doLast { println("LATE_CUSTOM_TASK_OK:" + project.name) }
				}
			}
			tasks.withType<Test>().configureEach {
				mustRunAfter(prep)
				doFirst { println("CUSTOM_TEST_HOOK_OK:" + project.name) }
			}
			""".trimIndent() + "\n"
		)
		File(root, "gradle/profiles.properties").appendText(
			"""

			extcheck.run=compile custom-doc-review late-custom-task
			extcheck.timeout=30s
			""".trimIndent() + "\n"
		)

		val extRun = runGradle(root, ":app:extcheck", "-Preactor.extensions.dir=${extDir.absolutePath}").build()
		assertEquals(TaskOutcome.SUCCESS, extRun.task(":app:extcheck")?.outcome)
		assertTrue(extRun.output.contains("CUSTOM_DOC_REVIEW_OK:app"), extRun.output)
		assertTrue(extRun.output.contains("LATE_CUSTOM_TASK_OK:app"), extRun.output)

		val qcWithHook = runGradle(
			root, ":app:custom-prep", ":app:quickcheck", "--tests", "AlphaTest",
			"-Preactor.extensions.dir=${extDir.absolutePath}"
		).build()
		assertEquals(TaskOutcome.SUCCESS, qcWithHook.task(":app:quickcheck")?.outcome)
		assertTrue(qcWithHook.output.contains("CUSTOM_PREP_OK:app"), qcWithHook.output)
		assertTrue(qcWithHook.output.contains("CUSTOM_TEST_HOOK_OK:app"), qcWithHook.output)
		assertTrue(qcWithHook.output.indexOf("CUSTOM_PREP_OK:app") < qcWithHook.output.indexOf("CUSTOM_TEST_HOOK_OK:app"))

		val deployWithExt = runGradle(root, ":app:deployall", "-Preactor.extensions.dir=${extDir.absolutePath}").build()
		assertEquals(TaskOutcome.SUCCESS, deployWithExt.task(":app:deployall")?.outcome)
		assertTrue(deployWithExt.output.contains("CUSTOM_DOC_REVIEW_OK:app"), deployWithExt.output)
	}

	@Test
	fun `quickcheck profile also works end-to-end with TestNG suite`() {
		val root = File(tempDir, "testng-profile").apply { mkdirs() }
		File(root, "gradle/libs.versions.toml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				[versions]
				java = "27"
				pmd = "7.26.0"
				spotbugs = "4.9.8"
				jacoco = "0.8.16"
				testng = "7.10.2"

				[libraries]
				testng = { module = "org.testng:testng", version.ref = "testng" }
				""".trimIndent() + "\n"
			)
		}
		File(root, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(root, "gradle/reactor.properties").writeText(
			"""
			reactor.name=testng-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=testng
			reactor.test.require-suite=true
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.profiles.file=gradle/profiles.properties
			""".trimIndent() + "\n"
		)
		File(root, "gradle/profiles.properties").writeText(
			"""
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.reject=javadoc, jar, jacoco*, --rerun-tasks
			quickcheck.timeout=30s
			""".trimIndent() + "\n"
		)
		File(root, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "testng-lab"
			plugins { id("org.jbax.reactor-view") }
			dependencyResolutionManagement {
				repositories { mavenCentral() }
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			""".trimIndent() + "\n"
		)
		File(root, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		val appDir = File(root, "modules/app").apply { mkdirs() }
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		File(appDir, "src/test/resources/testng.xml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
				<suite name="AppSuite">
					<test name="All"><packages><package name="org.example.app.*"/></packages></test>
				</suite>
				""".trimIndent() + "\n"
			)
		}
		val testSrc = File(appDir, "src/test/java/org/example/app").apply { mkdirs() }
		File(testSrc, "OneTest.java").writeText(
			"""
			package org.example.app;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class OneTest { @Test public void t1() { assertEquals(2, 1 + 1); } }
			""".trimIndent() + "\n"
		)
		File(testSrc, "TwoTest.java").writeText(
			"""
			package org.example.app;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class TwoTest { @Test public void t2() { assertEquals(4, 2 + 2); } }
			""".trimIndent() + "\n"
		)

		val oneOnly = runGradle(root, ":app:quickcheck", "--tests", "OneTest").build()
		assertEquals(TaskOutcome.SUCCESS, oneOnly.task(":app:quickcheck")?.outcome)
		val xmlDir = File(appDir, "build/test-results/test")
		assertTrue(File(xmlDir, "TEST-org.example.app.OneTest.xml").isFile)
		assertFalse(File(xmlDir, "TEST-org.example.app.TwoTest.xml").exists())

		val allNg = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "*").build()
		assertEquals(TaskOutcome.SUCCESS, allNg.task(":app:quickcheck")?.outcome)
		assertTrue(File(xmlDir, "TEST-org.example.app.OneTest.xml").isFile)
		assertTrue(File(xmlDir, "TEST-org.example.app.TwoTest.xml").isFile)
		assertFalse(File(appDir, "build/jacoco/test.exec").exists())
	}

	@Test
	fun `quickcheck allows upstream JPMS dependency jars while still rejecting direct packaging tasks`() {
		val root = createSampleReactor("jpms-quickcheck")
		val coreDir = File(root, "modules/core").apply { mkdirs() }
		File(coreDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		File(coreDir, "src/main/java/module-info.java").apply {
			parentFile.mkdirs()
			writeText("module org.example.core { exports org.example.core; }\n")
		}
		File(coreDir, "src/main/java/org/example/core/Msg.java").apply {
			parentFile.mkdirs()
			writeText("package org.example.core;\npublic final class Msg { public static String prefix() { return \"hi \"; } }\n")
		}
		val appDir = File(root, "modules/app")
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\ndependencies { api(project(\":core\")) }\n")
		File(appDir, "src/main/java/module-info.java").writeText("module org.example.app { requires org.example.core; exports org.example.app; }\n")
		File(appDir, "src/main/java/org/example/app/Greeter.java").writeText(
			"""
			package org.example.app;
			import org.example.core.*;
			/// Simple greeter.
			public final class Greeter {
				/// Returns a greeting.
				public static String hello(String name) { return Msg.prefix() + name; }
			}
			""".trimIndent() + "\n"
		)

		// Even when a profile explicitly rejects `jar` and packaging tasks, JPMS upstream `:core:jar` must succeed.
		val ok = runGradle(
			root, ":app:quickcheck", "--tests", "AlphaTest",
			"-Pquickcheck.reject=javadoc, jar, sourcesJar, javadocJar, shadowJar, assemble, --rerun-tasks"
		).build()
		assertEquals(TaskOutcome.SUCCESS, ok.task(":app:quickcheck")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, ok.task(":core:jar")?.outcome)

		// Direct packaging tasks on target projects are still rejected before running.
		val rejectDirectJar = runGradle(
			root, "-Preactor.profile=quickcheck", ":core:jar",
			"-Pquickcheck.reject=jar, sourcesJar, assemble"
		).buildAndFail()
		assertTrue(rejectDirectJar.output.contains("rejects task ':core:jar'"), rejectDirectJar.output)

		val rejectAssemble = runGradle(
			root, "-Preactor.profile=quickcheck", ":app:assemble",
			"-Pquickcheck.reject=sourcesJar, javadocJar, assemble"
		).buildAndFail()
		assertTrue(rejectAssemble.output.contains("Profile 'quickcheck' rejects task ':app:"), rejectAssemble.output)
		assertNull(rejectAssemble.task(":app:compileJava"), "Rejected assemble must fail before compiling")
	}
}
