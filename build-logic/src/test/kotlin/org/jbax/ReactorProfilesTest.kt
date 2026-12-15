package org.jbax

import org.gradle.*
import org.gradle.api.*
import org.gradle.api.invocation.*
import org.gradle.testkit.runner.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.lang.reflect.*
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
		val root = tempDir.dir("profiles-parse")
		root.writeFile(
			"gradle/profiles.properties",
				"""
				quickcheck.run=compile
				quickcheck.choose=test --tests *, test # inline comment
				quickcheck.reject=javadoc, spotbugs*
				quickcheck.timeout=15s
				quickcheck.reactor.test.reports=false
				""".trimIndent() + "\n"
		)
		val loaded = loadReactorProfiles(root, emptyMap(), mapOf("quickcheck.timeout" to "25s"))
		val qc = loaded["quickcheck"] ?: fail("Expected quickcheck profile")
		assertEquals(listOf("compileJava", "compileTestJava"), qc.expandedRunTasks())
		assertEquals(2, qc.choose.size)
		assertEquals(Duration.ofSeconds(25), qc.timeout)
		assertEquals("false", qc.propertyOverrides["reactor.test.reports"])

		File(root, "gradle/profiles.properties").writeText("quickcheck.timout=15s\n")
		assertThrows(Exception::class.java) { loadReactorProfiles(root) }
	}

	private fun createSampleReactor(name: String, includeSlowTest: Boolean = false): File {
		val root = tempDir.dir(name).writeTestReactor(
			reactorName = "profile-lab",
			extraProps = """
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.cpd.min-tokens=15
			""",
			profiles = """
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test # comma selects filtered or all
			quickcheck.reject=javadoc, jar, shadowJar, spotbugs*, cpd*, jacoco*, check, build, publish*, render-docs, --rerun-tasks
			quickcheck.timeout=30s

			deployall.run=clean compile test render-docs javadoc build
			deployall.timeout=10m
			"""
		)

		val appDir = root.dir("modules/app")
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		appDir.writeFile(
			"src/main/java/org/example/app/Greeter.java",
				"""
				package org.example.app;
				/// Simple greeter.
				public final class Greeter {
					/// Returns a greeting.
					public static String hello(String name) { return "hi " + name; }
				}
				""".trimIndent() + "\n"
		)
		val testSrc = appDir.dir("src/test/java/org/example/app")
		testSrc.writeLines(
			"AlphaTest.java",
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class AlphaTest {
				@Test void alphaOne() { assertEquals("hi a", Greeter.hello("a")); }
			}
			"""
		)
		testSrc.writeLines(
			"AlphaExtraTest.java",
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class AlphaExtraTest {
				@Test void alphaExtra() { assertEquals("hi ae", Greeter.hello("ae")); }
			}
			"""
		)
		testSrc.writeLines(
			"BetaTest.java",
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class BetaTest {
				@Test void betaOne() { assertEquals("hi b", Greeter.hello("b")); }
			}
			"""
		)
		if (includeSlowTest) {
			testSrc.writeLines(
			"SlowTest.java",
			"""
				package org.example.app;
				import org.junit.jupiter.api.*;
				class SlowTest {
					@Test void sleeps() throws Exception { Thread.sleep(6000); }
				}
				"""
		)
		}
		return root
	}

	@Test
	fun `jacoco is disabled by default and enabled only when explicitly requested`() {
		val root = createSampleReactor("jacoco-optin")
		val plain = runGradle(root, ":app:test", "-Preactor.test.reports=false").build()
		plain.assertSucceeded(":app:test")
		assertFalse(File(root, "modules/app/build/jacoco/test.exec").exists(), "JaCoCo must NOT run on plain :test")
		assertFalse(File(root, "modules/app/build/reports/tests/test/index.html").exists(), "HTML test reports must respect -Preactor.test.reports=false")

		val withCov = runGradle(root, ":app:test", "--rerun", ":app:jacocoTestReport").build()
		withCov.assertSucceeded(":app:jacocoTestReport")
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
		twoTests.assertSucceeded(":app:quickcheck")
		assertFalse(twoTests.output.contains("Task.project"), twoTests.output)
		assertFalse(twoTests.output.contains("at execution time has been deprecated"), twoTests.output)
		assertTrue(twoTests.output.contains("Profile 'quickcheck' completed on :app"), twoTests.output)
		val resultsDir = File(root, "modules/app/build/test-results/test")
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.BetaTest.xml").isFile)
		assertFalse(File(resultsDir, "TEST-org.example.app.AlphaExtraTest.xml").exists())

		val globTests = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "Alpha*").build()
		globTests.assertSucceeded(":app:quickcheck")
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaTest.xml").isFile)
		assertTrue(File(resultsDir, "TEST-org.example.app.AlphaExtraTest.xml").isFile)
		assertFalse(File(resultsDir, "TEST-org.example.app.BetaTest.xml").exists())

		val allTests = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "*").build()
		allTests.assertSucceeded(":app:quickcheck")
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
		res.assertSucceeded(":app:deployall")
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
		val extDir = root.dir("custom-ext")
		val extModulesDir = extDir.dir("modules")
		extDir.writeLines(
			"doc-gate.gradle.kts",
			"""
			tasks.register("custom-doc-review") {
				doLast { println("CUSTOM_DOC_REVIEW_OK:" + project.name) }
			}
			tasks.matching { it.name == "render-docs" }.configureEach {
				dependsOn("custom-doc-review")
			}
			"""
		)
		extModulesDir.writeLines(
			"test-hook.gradle.kts",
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
			"""
		)
		File(root, "gradle/profiles.properties").appendText(
			"""

			extcheck.run=compile custom-doc-review late-custom-task
			extcheck.timeout=30s
			""".trimIndent() + "\n"
		)

		val extRun = runGradle(root, ":app:extcheck", "-Preactor.extensions.dir=${extDir.absolutePath}").build()
		extRun.assertSucceeded(":app:extcheck")
		assertTrue(extRun.output.contains("CUSTOM_DOC_REVIEW_OK:app"), extRun.output)
		assertTrue(extRun.output.contains("LATE_CUSTOM_TASK_OK:app"), extRun.output)

		val qcWithHook = runGradle(
			root, ":app:custom-prep", ":app:quickcheck", "--tests", "AlphaTest",
			"-Preactor.extensions.dir=${extDir.absolutePath}"
		).build()
		qcWithHook.assertSucceeded(":app:quickcheck")
		assertTrue(qcWithHook.output.contains("CUSTOM_PREP_OK:app"), qcWithHook.output)
		assertTrue(qcWithHook.output.contains("CUSTOM_TEST_HOOK_OK:app"), qcWithHook.output)
		assertTrue(qcWithHook.output.indexOf("CUSTOM_PREP_OK:app") < qcWithHook.output.indexOf("CUSTOM_TEST_HOOK_OK:app"))

		val deployWithExt = runGradle(root, ":app:deployall", "-Preactor.extensions.dir=${extDir.absolutePath}").build()
		deployWithExt.assertSucceeded(":app:deployall")
		assertTrue(deployWithExt.output.contains("CUSTOM_DOC_REVIEW_OK:app"), deployWithExt.output)
	}

	@Test
	fun `quickcheck profile also works end-to-end with TestNG suite`() {
		val root = tempDir.dir("testng-profile").writeTestReactor(
			reactorName = "testng-lab",
			framework = "testng",
			extraProps = """
			reactor.test.require-suite=true
			reactor.test.timeout=5m
			reactor.test.reports=true
			""",
			profiles = """
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.reject=javadoc, jar, jacoco*, --rerun-tasks
			quickcheck.timeout=30s
			"""
		)
		val appDir = root.dir("modules/app")
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		appDir.writeFile(
			"src/test/resources/testng.xml",
				"""
				<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
				<suite name="AppSuite">
					<test name="All"><packages><package name="org.example.app.*"/></packages></test>
				</suite>
				""".trimIndent() + "\n"
		)
		val testSrc = appDir.dir("src/test/java/org/example/app")
		testSrc.writeLines(
			"OneTest.java",
			"""
			package org.example.app;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class OneTest { @Test public void t1() { assertEquals(2, 1 + 1); } }
			"""
		)
		testSrc.writeLines(
			"TwoTest.java",
			"""
			package org.example.app;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class TwoTest { @Test public void t2() { assertEquals(4, 2 + 2); } }
			"""
		)

		val oneOnly = runGradle(root, ":app:quickcheck", "--tests", "OneTest").build()
		oneOnly.assertSucceeded(":app:quickcheck")
		val xmlDir = File(appDir, "build/test-results/test")
		assertTrue(File(xmlDir, "TEST-org.example.app.OneTest.xml").isFile)
		assertFalse(File(xmlDir, "TEST-org.example.app.TwoTest.xml").exists())

		val allNg = runGradle(root, ":app:cleanTest", ":app:quickcheck", "--tests", "*").build()
		allNg.assertSucceeded(":app:quickcheck")
		assertTrue(File(xmlDir, "TEST-org.example.app.OneTest.xml").isFile)
		assertTrue(File(xmlDir, "TEST-org.example.app.TwoTest.xml").isFile)
		assertFalse(File(appDir, "build/jacoco/test.exec").exists())
	}

	@Test
	fun `quickcheck allows upstream JPMS dependency jars while still rejecting direct packaging tasks`() {
		val root = createSampleReactor("jpms-quickcheck")
		val coreDir = root.dir("modules/core")
		File(coreDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		coreDir.writeFile("src/main/java/module-info.java", "module org.example.core { exports org.example.core; }\n")
		File(coreDir, "src/main/java/org/example/core/Msg.java").apply {
			parentFile.mkdirs()
			writeText("package org.example.core;\npublic final class Msg { public static String prefix() { return \"hi \"; } }\n")
		}
		val appDir = File(root, "modules/app")
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\ndependencies { api(project(\":core\")) }\n")
		File(appDir, "src/main/java/module-info.java").writeText("module org.example.app { requires org.example.core; exports org.example.app; }\n")
		appDir.writeLines(
			"src/main/java/org/example/app/Greeter.java",
			"""
			package org.example.app;
			import org.example.core.*;
			/// Simple greeter.
			public final class Greeter {
				/// Returns a greeting.
				public static String hello(String name) { return Msg.prefix() + name; }
			}
			"""
		)

		// Even when a profile explicitly rejects `jar` and packaging tasks, JPMS upstream `:core:jar` must succeed.
		val ok = runGradle(
			root, ":app:quickcheck", "--tests", "AlphaTest",
			"-Pquickcheck.reject=javadoc, jar, sourcesJar, javadocJar, shadowJar, assemble, --rerun-tasks"
		).build()
		ok.assertSucceeded(":app:quickcheck")
		ok.assertSucceeded(":core:jar")
		assertFalse(ok.output.contains("LifecycleBasePlugin"), ok.output)
		assertFalse(ok.output.contains("could not be added to task graph"), ok.output)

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

	@Test
	fun `locked per-view default profile blocks CLI overrides, bare gradlew, and direct test bypasses`() {
		val root = createSampleReactor("locked-view-profile")
		File(root, "gradle/profiles.properties").appendText(
			"""
			strictloop.run=compile
			strictloop.choose=test --tests *, test
			strictloop.reject=javadoc, jar, check, build, --rerun-tasks
			strictloop.timeout=60s
			strictloop.lock=true
			strictloop.reactor.test.timeout=60s
			""".trimIndent() + "\n"
		)
		root.viewPropsFile.writeText("reactor.profile=strictloop\nreactor.profile.lock=true\n")

		// 1. Bare `./gradlew` rejected immediately.
		val bare = runGradle(root).buildAndFail()
		bare.assertOutputContains(PROFILE_LOCKED_PREFIX)

		// 2. CLI tampering with profile timeout, reactor.test.timeout, or reactor.profile rejected.
		val tamperTimeout = runGradle(root, ":app:strictloop", "--tests", "AlphaTest", "-Pstrictloop.timeout=10m").buildAndFail()
		tamperTimeout.assertOutputContains(PROFILE_LOCKED_PREFIX)

		val tamperTestTimeout = runGradle(root, ":app:strictloop", "--tests", "AlphaTest", "-Preactor.test.timeout=10m").buildAndFail()
		tamperTestTimeout.assertOutputContains(PROFILE_LOCKED_PREFIX)

		val tamperDefaultProfile = runGradle(root, ":app:test", "-Preactor.profile=").buildAndFail()
		tamperDefaultProfile.assertOutputContains(PROFILE_LOCKED_PREFIX)

		// 3. Direct `:app:test` bypass rejected.
		val directTest = runGradle(root, ":app:test").buildAndFail()
		directTest.assertOutputContains(PROFILE_LOCKED_PREFIX)
		assertTrue(directTest.output.contains(":app:test"), directTest.output)

		// 4. Direct compileJava still works under the default profile, and shorthand `:app:strictloop --tests AlphaTest` succeeds.
		val compileOnly = runGradle(root, ":app:compileJava").build()
		compileOnly.assertSucceeded(":app:compileJava")

		val ok = runGradle(root, ":app:strictloop", "--tests", "AlphaTest").build()
		ok.assertSucceeded(":app:strictloop")
		ok.assertSucceeded(":app:test")
	}

	@Test
	fun `profile lock parsing, validation, view selection, and CLI override guard work strictly`() {
		val root = tempDir.dir("profile-lock-unit")
		root.writeFile(
			"gradle/profiles.properties",
			"""
			quickcheck.run=compile
			quickcheck.timeout=30s
			strict.run=compile
			strict.timeout=15s
			strict.lock=true
			""".trimIndent() + "\n"
		)

		validateProfileName(root, emptyMap(), "quickcheck")
		validateProfileName(root, emptyMap(), "strict")
		val unknownErr = assertThrows(GradleException::class.java) { validateProfileName(root, emptyMap(), "nope") }
		assertTrue(unknownErr.message!!.contains("Available profiles: quickcheck, strict"), unknownErr.message)

		// Profile locked via <name>.lock=true rejects CLI overrides, while unlocked profiles still accept CLI overrides.
		val unlockedOverride = loadReactorProfiles(root, emptyMap(), mapOf("quickcheck.timeout" to "45s"))
		assertEquals(Duration.ofSeconds(45), unlockedOverride["quickcheck"]?.timeout)
		assertTrue(unlockedOverride["strict"]?.locked == true)
		val lockedFieldErr = assertThrows(GradleException::class.java) {
			loadReactorProfiles(root, emptyMap(), mapOf("strict.timeout" to "10m"))
		}
		assertTrue(lockedFieldErr.message!!.contains(PROFILE_LOCKED_PREFIX), lockedFieldErr.message)

		// Profile locked solely via reactor.profile.lock=true also blocks -P<profile>.* overrides.
		val viewLockedConfig = mapOf(
			ReactorConfig.KEY_PROFILE to "quickcheck",
			ReactorConfig.KEY_PROFILE_LOCK to "true"
		)
		val viewLockedFieldErr = assertThrows(GradleException::class.java) {
			loadReactorProfiles(root, viewLockedConfig, mapOf("quickcheck.timeout" to "10m"))
		}
		assertTrue(viewLockedFieldErr.message!!.contains(PROFILE_LOCKED_PREFIX), viewLockedFieldErr.message)

		// resolveViewProfileSettings handles explicit, inherited, unlock (--no-lock-profile), and invalid combinations.
		assertEquals(
			ViewProfileSelection("quickcheck", true),
			resolveViewProfileSettings(root, emptyMap(), "quickcheck", true, emptyMap())
		)
		assertEquals(
			ViewProfileSelection("quickcheck", true),
			resolveViewProfileSettings(root, emptyMap(), null, null, viewLockedConfig)
		)
		assertEquals(
			ViewProfileSelection("quickcheck", false),
			resolveViewProfileSettings(root, emptyMap(), null, false, viewLockedConfig)
		)
		assertEquals(
			ViewProfileSelection("strict", true),
			resolveViewProfileSettings(root, emptyMap(), "strict", null, viewLockedConfig)
		)
		val lockWithoutProfile = assertThrows(GradleException::class.java) {
			resolveViewProfileSettings(root, emptyMap(), null, true, emptyMap())
		}
		assertTrue(lockWithoutProfile.message!!.contains("--lock-profile requires --profile"), lockWithoutProfile.message)

		assertThrows(GradleException::class.java) {
			resolveViewProfileSettings(root, emptyMap(), null, null, mapOf(ReactorConfig.KEY_PROFILE_LOCK to "yes"))
		}

		// Invalid boolean in <name>.lock fails strictly.
		File(root, "gradle/profiles.properties").writeText("quickcheck.run=compile\nquickcheck.lock=yes\n")
		assertThrows(GradleException::class.java) { loadReactorProfiles(root) }
	}

	@Test
	fun `view-level profile lock blocks profile-field tampering, source-file swaps, direct filtered tests, and misconfiguration`() {
		val root = createSampleReactor("view-lock-bypasses")
		File(root, "gradle/profiles.properties").appendText(
			"""

			filteredonly.run=compile
			filteredonly.choose=test --tests *
			filteredonly.timeout=30s
			filteredonly.lock=true
			""".trimIndent() + "\n"
		)

		// 1. Invoking a <name>.lock=true profile directly cannot swap profiles.properties via CLI.
		val swapProfilesOnDirect = runGradle(
			root, ":app:filteredonly", "--tests", "AlphaTest",
			"-Preactor.profiles.file=nonexistent.properties"
		).buildAndFail()
		swapProfilesOnDirect.assertOutputContains(PROFILE_LOCKED_PREFIX)

		// 2. Misconfigured reactor.profile.lock=true without reactor.profile fails loudly.
		root.viewPropsFile.writeText("reactor.profile.lock=true\n")
		val missingProfile = runGradle(root, ":app:compileJava").buildAndFail()
		assertTrue(missingProfile.output.contains("requires reactor.profile to be set"), missingProfile.output)

		// 3. Invalid boolean for reactor.profile.lock fails loudly.
		root.viewPropsFile.writeText("reactor.profile=quickcheck\nreactor.profile.lock=yes\n")
		val badBool = runGradle(root, ":app:compileJava").buildAndFail()
		assertTrue(badBool.output.contains("Invalid boolean"), badBool.output)

		// 4. Locking an otherwise-unlocked profile (quickcheck) via reactor.profile.lock=true closes all CLI bypasses.
		root.viewPropsFile.writeText("reactor.profile=quickcheck\nreactor.profile.lock=true\n")
		listOf(
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Pquickcheck.timeout=10m"),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Pquickcheck.reject="),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Preactor.profiles.file=other.properties"),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Preactor.extensions.dir=/tmp"),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Preactor.extensions.enabled=false"),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Preactor.profile.lock=false"),
			arrayOf(":app:quickcheck", "--tests", "AlphaTest", "-Preactor.test.timeout=10m"),
			arrayOf(":app:test", "--tests", "AlphaTest")
		).forEach { args ->
			val res = runGradle(root, *args).buildAndFail()
			assertTrue(res.output.contains(PROFILE_LOCKED_PREFIX), "Expected PROFILE_LOCKED for ${args.joinToString(" ")}:\n${res.output}")
		}
		val unlockedProfileRun = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest").build()
		unlockedProfileRun.assertSucceeded(":app:quickcheck")

		// 5. Filtered-only locked profile hints `<pattern>` (not `<pattern|*>`) when rejecting direct :test.
		root.viewPropsFile.writeText("reactor.profile=filteredonly\n")
		val directOnFiltered = runGradle(root, ":app:test").buildAndFail()
		directOnFiltered.assertOutputContains(PROFILE_LOCKED_PREFIX)
		assertTrue(directOnFiltered.output.contains("--tests <pattern>"), directOnFiltered.output)
		assertFalse(directOnFiltered.output.contains("<pattern|*>"), directOnFiltered.output)

		// 6. IntelliJ Gradle sync (-Didea.sync.active=true with no build/test tasks) succeeds on locked views,
		// while passing -Didea.sync.active=true on :test, rejected tasks, or timeout overrides still fails with PROFILE_LOCKED.
		assertTrue(isIdeSyncInvocation(emptyList(), mapOf("idea.sync.active" to "true")) { null })
		assertTrue(isIdeSyncInvocation(listOf(":prepareKotlinBuildScriptModel", "ijDownloadSources1"), mapOf("idea.sync.active" to "true")) { null })
		assertFalse(isIdeSyncInvocation(emptyList(), emptyMap()) { null })
		assertFalse(isIdeSyncInvocation(listOf(":app:test"), mapOf("idea.sync.active" to "true")) { null })
		assertFalse(isIdeSyncInvocation(listOf(":app:build"), mapOf("idea.sync.active" to "true")) { null })

		root.viewPropsFile.writeText("reactor.profile=quickcheck\nreactor.profile.lock=true\n")
		val ideSyncOk = runGradle(root, "-Didea.sync.active=true").build()
		ideSyncOk.assertSucceeded(":help")

		val spoofedTest = runGradle(root, ":app:test", "-Didea.sync.active=true").buildAndFail()
		spoofedTest.assertOutputContains(PROFILE_LOCKED_PREFIX)

		val spoofedTimeout = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest", "-Pquickcheck.timeout=10m", "-Didea.sync.active=true").buildAndFail()
		spoofedTimeout.assertOutputContains(PROFILE_LOCKED_PREFIX)

		val spoofedBuild = runGradle(root, ":app:build", "-Didea.sync.active=true").buildAndFail()
		assertTrue(spoofedBuild.output.contains("rejects task"), spoofedBuild.output)
	}

	@Test
	fun `createView and viewClone validate, persist, inherit, and unlock default view profiles`() {
		val parent = tempDir.dir("view-profile-parent")
		File(parent, "settings.gradle.kts").writeText("rootProject.name = \"view-profile-lab\"\n")
		File(parent, "build.gradle.kts").writeText("// parent\n")
		parent.writeFakeWrapper()
		File(parent, "gradle.properties").writeText("")
		File(parent, "build-logic").mkdirs()
		parent.writeFile(
			"gradle/reactor.properties",
				"""
				reactor.name=view-profile-lab
				reactor.modules.dir=modules
				reactor.ignored.dirs=parent,gradle,build,.gradle,.git
				reactor.profiles.file=gradle/profiles.properties
				""".trimIndent() + "\n"
		)
		parent.writeLines(
			"gradle/profiles.properties",
			"""
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.timeout=30s
			deployall.run=clean compile test
			"""
		)
		val appDir = parent.dir("modules/app")
		File(appDir, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		appDir.gitInitAndCommit("init app")
		val viewsDir = tempDir.dir("views")

		fun newCreateView(name: String): CreateViewTask {
			val proj = parent.testProject()
			return proj.tasks.register("createView_$name", CreateViewTask::class.java).get()
		}

		fun newViewClone(name: String): ViewCloneTask {
			val proj = parent.testProject()
			return proj.tasks.register("viewClone_$name", ViewCloneTask::class.java).get()
		}

		// 1. Unknown --profile and --lock-profile without --profile fail before creating the view directory.
		val badProfile = newCreateView("badProfile").apply {
			module.set("app"); viewName.set("bad-profile"); viewsRoot.set(viewsDir.path); profile.set("unknown")
		}
		assertThrows(GradleException::class.java) { badProfile.createView() }
		assertFalse(File(viewsDir, "bad-profile").exists())

		val badLock = newCreateView("badLock").apply {
			module.set("app"); viewName.set("bad-lock"); viewsRoot.set(viewsDir.path); lockProfile.set(true)
		}
		assertThrows(GradleException::class.java) { badLock.createView() }
		assertFalse(File(viewsDir, "bad-lock").exists())

		// 2. createView with --profile and --lock-profile writes both to gradle.view.properties.
		newCreateView("locked").apply {
			module.set("app"); viewName.set("locked-app"); viewsRoot.set(viewsDir.path)
			profile.set("quickcheck"); lockProfile.set(true)
		}.createView()
		val lockedViewProps = readPropertiesFile(File(viewsDir, "locked-app/${ReactorConfig.FILE_VIEW_PROPS}"))
		assertEquals("quickcheck", lockedViewProps[ReactorConfig.KEY_PROFILE])
		assertEquals("true", lockedViewProps[ReactorConfig.KEY_PROFILE_LOCK])

		// 3. Refreshing createView without flags preserves both profile and lock.
		newCreateView("refresh").apply {
			module.set("app"); viewName.set("locked-app"); viewsRoot.set(viewsDir.path)
		}.createView()
		val refreshedProps = readPropertiesFile(File(viewsDir, "locked-app/${ReactorConfig.FILE_VIEW_PROPS}"))
		assertEquals("quickcheck", refreshedProps[ReactorConfig.KEY_PROFILE])
		assertEquals("true", refreshedProps[ReactorConfig.KEY_PROFILE_LOCK])

		// 4. viewClone inherits profile and lock by default, and supports overriding/unlocking via --profile / --no-lock-profile.
		newViewClone("inherit").apply {
			sourceView.set("locked-app"); slug.set("clone-inherited"); viewsRoot.set(viewsDir.path)
		}.cloneView()
		val inheritedCloneProps = readPropertiesFile(File(viewsDir, "clone-inherited/${ReactorConfig.FILE_VIEW_PROPS}"))
		assertEquals("quickcheck", inheritedCloneProps[ReactorConfig.KEY_PROFILE])
		assertEquals("true", inheritedCloneProps[ReactorConfig.KEY_PROFILE_LOCK])

		newViewClone("override").apply {
			sourceView.set("locked-app"); slug.set("clone-unlocked"); viewsRoot.set(viewsDir.path)
			profile.set("deployall"); lockProfile.set(false)
		}.cloneView()
		val unlockedCloneProps = readPropertiesFile(File(viewsDir, "clone-unlocked/${ReactorConfig.FILE_VIEW_PROPS}"))
		assertEquals("deployall", unlockedCloneProps[ReactorConfig.KEY_PROFILE])
		assertNull(unlockedCloneProps[ReactorConfig.KEY_PROFILE_LOCK])

		// 5. Re-running createView with --no-lock-profile (lockProfile=false) removes reactor.profile.lock while keeping profile.
		newCreateView("unlock").apply {
			module.set("app"); viewName.set("locked-app"); viewsRoot.set(viewsDir.path); lockProfile.set(false)
		}.createView()
		val unlockedViewProps = readPropertiesFile(File(viewsDir, "locked-app/${ReactorConfig.FILE_VIEW_PROPS}"))
		assertEquals("quickcheck", unlockedViewProps[ReactorConfig.KEY_PROFILE])
		assertNull(unlockedViewProps[ReactorConfig.KEY_PROFILE_LOCK])

		// 6. viewClone with --lock-profile on a plain view that has no profile fails cleanly without creating target dir.
		newCreateView("plain").apply {
			module.set("app"); viewName.set("plain-app"); viewsRoot.set(viewsDir.path)
		}.createView()
		val badCloneLock = newViewClone("badLock").apply {
			sourceView.set("plain-app"); slug.set("clone-bad-lock"); viewsRoot.set(viewsDir.path); lockProfile.set(true)
		}
		assertThrows(GradleException::class.java) { badCloneLock.cloneView() }
		assertFalse(File(viewsDir, "clone-bad-lock").exists())
	}

	@Test
	fun `general flag reject and require, no-daemon enforcement, and locked default profile guard unprofiled invocations`() {
		// 1. Unit checks for ReactorProfile flag/task splitting, isCliFlagActive, and isSingleUseDaemon.
		val profileWithFlags = ReactorProfile(
			"qc",
			listOf("compile"),
			emptyList(),
			listOf("build", "--no-daemon", "--custom-ban"),
			listOf("--offline", "--rerun", "compileJava"),
			null,
			emptyMap()
		)
		assertEquals(listOf("--no-daemon", "--custom-ban"), profileWithFlags.rejectedFlags())
		assertEquals(listOf("build"), profileWithFlags.rejectedTaskPatterns())
		assertEquals(listOf("--offline", "--rerun"), profileWithFlags.requiredFlags())
		assertEquals(listOf("compileJava"), profileWithFlags.requiredTaskPatterns())

		val realGradle = tempDir.dir("daemon-probe").testProject().gradle
		assertFalse(isSingleUseDaemon(realGradle) { null })
		assertTrue(isSingleUseDaemon(realGradle) { if (it == "org.gradle.daemon") "false" else null })
		assertFalse(isCliFlagActive(realGradle, "--offline") { null })
		assertFalse(isCliFlagActive(realGradle, "--unmatched-typo-flag") { null })
		realGradle.startParameter.isOffline = true
		assertTrue(isCliFlagActive(realGradle, "--offline") { null })
		realGradle.startParameter.isOffline = false
		realGradle.startParameter.setTaskRequests(listOf(object : TaskExecutionRequest {
			override fun getArgs(): List<String> = listOf(":app:help", "--my-flag", "--opt=val")
			override fun getProjectPath(): String? = null
			override fun getRootDir(): File? = null
		}))
		assertTrue(isCliFlagActive(realGradle, "--my-flag") { null })
		assertTrue(isCliFlagActive(realGradle, "--opt") { null })
		assertTrue(isCliFlagActive(realGradle, "--opt=val") { null })
		assertFalse(isCliFlagActive(realGradle, "--opt=other") { null })
		val loader = realGradle.javaClass.classLoader
		val gradleInternal = Class.forName("org.gradle.api.internal.GradleInternal", false, loader)
		val serviceRegistry = Class.forName("org.gradle.internal.service.ServiceRegistry", false, loader)
		val scanInfoClass = Class.forName("org.gradle.launcher.daemon.server.scaninfo.DaemonScanInfo", false, loader)
		fun fakeGradleWithSingleUse(singleUse: Boolean): Gradle {
			val scanInfo = Proxy.newProxyInstance(loader, arrayOf(scanInfoClass)) { _, method, _ ->
				if (method.name == "isSingleUse") singleUse else null
			}
			val services = Proxy.newProxyInstance(loader, arrayOf(serviceRegistry)) { _, method, args ->
				if (method.name == "find" && args?.firstOrNull() == scanInfoClass) scanInfo else null
			}
			return Proxy.newProxyInstance(loader, arrayOf(gradleInternal)) { _, method, _ ->
				when (method.name) {
					"getStartParameter" -> realGradle.startParameter
					"getServices" -> services
					else -> null
				}
			} as Gradle
		}
		assertTrue(isSingleUseDaemon(fakeGradleWithSingleUse(true)) { null })
		assertFalse(isSingleUseDaemon(fakeGradleWithSingleUse(false)) { null })
		assertTrue(isCliFlagActive(fakeGradleWithSingleUse(true), "--no-daemon") { null })
		assertFalse(isCliFlagActive(fakeGradleWithSingleUse(true), "--daemon") { null })
		assertTrue(isCliFlagActive(fakeGradleWithSingleUse(false), "--daemon") { null })

		// 2. Profile-level flag reject & require (global Gradle flags + arbitrary task options) and locked default profile.
		val root = createSampleReactor("default-profile-guard")
		root.writeLines(
			"gradle/profiles.properties",
			"""
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.reject=javadoc, build, --rerun-tasks, --no-daemon, --refresh-dependencies, --rerun
			quickcheck.require=--offline
			quickcheck.timeout=30s

			stricthelp.require=--offline, --task, help
			stricthelp.reject=--info

			needcompile.require=compileJava

			deployall.run=clean compile test render-docs javadoc build
			deployall.timeout=10m
			"""
		)

		// Arbitrary required task option (--task), required task (compileJava), and rejected global flag (--info) via guard mode.
		val strictMissingTaskOpt = runGradle(root, "-Preactor.profile=stricthelp", ":app:help", "--offline").buildAndFail()
		assertTrue(strictMissingTaskOpt.output.contains("Profile 'stricthelp' requires '--task'"), strictMissingTaskOpt.output)

		val strictRejectInfo = runGradle(root, "-Preactor.profile=stricthelp", ":app:help", "--task", "help", "--offline", "--info").buildAndFail()
		assertTrue(strictRejectInfo.output.contains("Profile 'stricthelp' rejects '--info'"), strictRejectInfo.output)

		val strictOk = runGradle(root, "-Preactor.profile=stricthelp", ":app:help", "--task", "help", "--offline").build()
		strictOk.assertSucceeded(":app:help")

		val strictMissingTask = runGradle(root, "-Preactor.profile=needcompile", ":app:help").buildAndFail()
		assertTrue(strictMissingTask.output.contains("Profile 'needcompile' requires a task matching 'compileJava'"), strictMissingTask.output)

		// Now enable locked default profile in profiles.local.properties (zero extra reactor.* keys).
		root.writeLines(
			"gradle/profiles.local.properties",
			"""
			default.reject=clean, build, check, assemble, --rerun-tasks, --no-daemon
			default.lock=true
			"""
		)

		val missingOffline = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest").buildAndFail()
		assertTrue(missingOffline.output.contains("Profile 'quickcheck' requires '--offline'"), missingOffline.output)
		assertNull(missingOffline.task(":app:compileJava"))

		val withOfflineOk = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest", "--offline").build()
		withOfflineOk.assertSucceeded(":app:quickcheck")

		val profileNoDaemon = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest", "--offline", "-Dorg.gradle.daemon=false").buildAndFail()
		assertTrue(profileNoDaemon.output.contains("Profile 'quickcheck' rejects '--no-daemon'"), profileNoDaemon.output)
		assertNull(profileNoDaemon.task(":app:compileJava"))

		val profileRefresh = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest", "--offline", "--refresh-dependencies").buildAndFail()
		assertTrue(profileRefresh.output.contains("Profile 'quickcheck' rejects '--refresh-dependencies'"), profileRefresh.output)

		val profileTaskFlagRerun = runGradle(root, ":app:quickcheck", "--tests", "AlphaTest", "--offline", "--rerun").buildAndFail()
		assertTrue(profileTaskFlagRerun.output.contains("Profile 'quickcheck' rejects '--rerun'"), profileTaskFlagRerun.output)

		listOf(
			arrayOf(":app:clean"),
			arrayOf(":app:build"),
			arrayOf(":app:check"),
			arrayOf(":app:assemble")
		).forEach { args ->
			val res = runGradle(root, *args).buildAndFail()
			assertTrue(res.output.contains("Profile 'default' rejects task"), "Expected default profile failure for ${args.joinToString(" ")}:\n${res.output}")
			assertNull(res.task(":app:compileJava"))
		}

		val unprofiledRerun = runGradle(root, ":app:compileJava", "--rerun-tasks").buildAndFail()
		assertTrue(unprofiledRerun.output.contains("Profile 'default' rejects '--rerun-tasks'"), unprofiledRerun.output)

		val unprofiledNoDaemon = runGradle(root, ":app:compileJava", "-Dorg.gradle.daemon=false").buildAndFail()
		assertTrue(unprofiledNoDaemon.output.contains("Profile 'default' rejects '--no-daemon'"), unprofiledNoDaemon.output)

		// 3. CLI tampering against locked default profile is rejected.
		listOf(
			arrayOf(":app:build", "-Pdefault.reject="),
			arrayOf(":app:build", "-Pdefault.lock=false"),
			arrayOf(":app:build", "-Preactor.profile=deployall"),
			arrayOf(":app:build", "-Preactor.profiles.file=/dev/null"),
			arrayOf(":app:build", "-Preactor.extensions.enabled=false"),
			arrayOf(":app:build", "-Preactor.extensions.dir=/tmp"),
			arrayOf(":app:compileJava", "-Preactor.test.timeout=99m")
		).forEach { args ->
			val res = runGradle(root, *args).buildAndFail()
			assertTrue(res.output.contains(PROFILE_LOCKED_PREFIX), "Expected PROFILE_LOCKED for ${args.joinToString(" ")}:\n${res.output}")
		}

		// 4. Allowed unprofiled tasks, bare ./gradlew (guard-only default has no run/choose), and IDE sync still work.
		val cleanTestOk = runGradle(root, ":app:cleanTest", ":app:test", "--tests", "AlphaTest").build()
		cleanTestOk.assertSucceeded(":app:test")

		val bareHelpOk = runGradle(root).build()
		bareHelpOk.assertSucceeded(":help")

		val ideSyncOk = runGradle(root, "-Didea.sync.active=true").build()
		ideSyncOk.assertSucceeded(":help")

		// Guard-only default profile does not register a no-op ':app:default' task.
		val noDefaultTask = runGradle(root, ":app:default").buildAndFail()
		assertTrue(noDefaultTask.output.contains("task 'default' not found"), noDefaultTask.output)

		// 5. Explicit profiles take precedence over default for both tasks and CLI flags.
		val deployOk = runGradle(root, ":app:deployall").build()
		deployOk.assertSucceeded(":app:deployall")

		val deployNoDaemonOk = runGradle(root, ":app:deployall", "-Dorg.gradle.daemon=false").build()
		deployNoDaemonOk.assertSucceeded(":app:deployall")

		// 6. Pinned view profile still overrides default and blocks other profile tasks.
		File(root, "gradle.view.properties").writeText("reactor.profile=quickcheck\nreactor.profile.lock=true\n")
		val pinnedConflict = runGradle(root, ":app:deployall").buildAndFail()
		assertTrue(pinnedConflict.output.contains("Conflicting profiles"), pinnedConflict.output)
	}

	@Test
	fun `per-module profile reject blocks tasks and flags only on the target module and respects lock`() {
		val root = createSampleReactor("module-reject")
		File(root, "gradle.properties").writeText("org.gradle.caching=true\n")
		val other = root.dir("modules/other")
		other.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies { implementation(project(":app")) }
			"""
		)
		other.writeFile("src/main/java/org/example/other/Other.java", "package org.example.other;\npublic final class Other {}\n")
		other.writeLines(
			"src/test/java/org/example/other/OtherTest.java",
			"""
			package org.example.other;
			import org.junit.jupiter.api.*;
			class OtherTest {
				@Test void ok() {}
			}
			"""
		)
		File(root, "gradle/profiles.properties").appendText(
			"""

			default.reject=clean, build, --rerun-tasks
			default.reject.app=cleanTest, javadoc, --no-build-cache
			default.lock=true
			""".trimIndent() + "\n"
		)

		// Target module :app rejects javadoc, cleanTest, and --no-build-cache.
		runGradle(root, ":app:javadoc").buildAndFail().assertOutputContains("matched default.reject.app pattern 'javadoc'")
		runGradle(root, ":app:cleanTest", ":app:test", "--tests", "AlphaTest").buildAndFail().assertOutputContains("matched default.reject.app pattern 'cleanTest'")
		runGradle(root, ":app:test", "--tests", "AlphaTest", "--no-build-cache").buildAndFail().apply {
			assertOutputContains("Profile 'default' (module ':app') rejects '--no-build-cache'")
			assertOutputContains("--rerun")
		}

		// Target module :app still allows fast incremental or --rerun tests, and explicit deployall still runs javadoc.
		runGradle(root, ":app:test", "--tests", "AlphaTest", "--rerun").build().assertSucceeded(":app:test")
		runGradle(root, ":app:deployall").build().assertSucceeded(":app:deployall")

		// Dependent sibling :other is unaffected by default.reject.app even though :app:jar is in the task graph.
		runGradle(root, ":other:javadoc").build().assertSucceeded(":other:javadoc")
		runGradle(root, ":other:cleanTest", ":other:test", "--no-build-cache").build().assertSucceeded(":other:test")

		// Locked default profile blocks CLI tampering with default.reject.app.
		runGradle(root, ":app:javadoc", "-Pdefault.reject.app=").buildAndFail().assertOutputContains(PROFILE_LOCKED_PREFIX)
	}
}
