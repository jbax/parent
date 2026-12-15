package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.time.*

/// Tests properties-only per-module/per-task test timeouts, `allTests`, `exclude-groups`, `testSuite*` discovery/config, and `-PtestGroups` across TestNG and JUnit 5.
class TestTimeoutAndSuitesTest {
	@TempDir lateinit var tempDir: File

	private fun File.writeTimeoutProbeBuild(includeTestNgParallelism: Boolean = false) {
		val printStmt = if (includeTestNgParallelism) {
			"""val opts = t.options as? org.gradle.api.tasks.testing.testng.TestNGOptions; println("TIMEOUT:${'$'}{t.name}=${'$'}{t.timeout.orNull?.toString() ?: "UNLIMITED"}|parallel=${'$'}{opts?.parallel}|threads=${'$'}{opts?.threadCount}")"""
		} else {
			"""println("TIMEOUT:${'$'}{t.name}=${'$'}{t.timeout.orNull?.toString() ?: "UNLIMITED"}")"""
		}
		writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.register("printTimeouts") {
				doLast { tasks.withType<Test>().sortedBy { it.name }.forEach { t -> $printStmt } }
			}
			"""
		)
	}

	private fun File.writeTestNgSuite(
		relativePath: String,
		suiteName: String,
		pkg: String,
		suiteAttrs: String = "",
		includeGroups: List<String> = emptyList(),
		excludeGroups: List<String> = emptyList()
	) {
		val groupsBlock = buildString {
			if (includeGroups.isNotEmpty() || excludeGroups.isNotEmpty()) {
				append("<groups><run>")
				includeGroups.forEach { append("""<include name="$it"/>""") }
				excludeGroups.forEach { append("""<exclude name="$it"/>""") }
				append("</run></groups>")
			}
		}
		val attrs = if (suiteAttrs.isBlank()) "" else " $suiteAttrs"
		writeLines(
			relativePath,
			"""
			<?xml version="1.0" encoding="UTF-8"?>
			<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
			<suite name="$suiteName"$attrs><test name="$suiteName">$groupsBlock<packages><package name="$pkg.*"/></packages></test></suite>
			"""
		)
	}

	private fun File.assertTestResult(module: String, taskName: String, className: String, included: List<String>, excluded: List<String> = emptyList()) {
		val xml = File(this, "modules/$module/build/test-results/$taskName/TEST-$className.xml").readText()
		included.forEach { assertTrue(xml.contains(it), "Expected '$it' in $taskName XML:\n$xml") }
		excluded.forEach { assertFalse(xml.contains(it), "Did not expect '$it' in $taskName XML:\n$xml") }
	}

	@Test
	fun `timeout, suite naming, parallelism, and custom pattern discovery helpers work across conventions`() {
		assertEquals(TestTimeoutSetting.Unlimited, parseTestTimeoutSetting("none", "reactor.test.timeout.heavy"))
		assertEquals(TestTimeoutSetting.Unlimited, parseTestTimeoutSetting(" NONE ", "reactor.test.timeout.heavy"))
		assertEquals(TestTimeoutSetting.Fixed(Duration.ofMinutes(30)), parseTestTimeoutSetting("30m", "reactor.test.timeout.heavy"))

		assertEquals("testSuiteTiming", testSuiteTaskName("testng-timing.xml"))
		assertEquals("testSuiteDefaultsGate", testSuiteTaskName("testng-defaults-gate.xml"))
		assertEquals("testSuiteCompactMap", testSuiteTaskName("compact-map.xml"))
		assertEquals("testSuiteIntegration", testSuiteTaskName("integration.xml", "*.xml"))
		assertEquals("testSuiteSlowSuite", testSuiteTaskName("slow-suite.xml", "suites/*.xml"))
		assertEquals("testSuiteSlow", testSuiteTaskNameFromSlug("testSuiteSlow"))
		assertNull(testSuiteTaskName("testng-.xml"))
		assertNull(testSuiteTaskName("other.xml", "testng-*.xml"))

		val parallelSuite = tempDir.writeFile("parallel.xml", "<suite name=\"s\" parallel=\"methods\" thread-count=\"8\"></suite>\n")
		assertEquals(TestNgSuiteParallelism("methods", 8), parseTestNgSuiteParallelism(parallelSuite))
		val serialSuite = tempDir.writeFile("serial.xml", "<suite name=\"s\" parallel=\"none\"></suite>\n")
		assertNull(parseTestNgSuiteParallelism(serialSuite))

		val resources = tempDir.dir("res")
		val defaultSuite = resources.writeFile("testng.xml", "<suite name=\"default\"/>")
		val sibling = resources.writeFile("testng-timing.xml", "<suite name=\"t\"/>")
		val customNamed = resources.writeFile("compact-map.xml", "<suite name=\"c\"/>")
		resources.writeFile("logback-test.xml", "<configuration/>")
		val nested = resources.writeFile("suites/integration.xml", "<suite name=\"i\"/>")
		assertEquals(listOf("testSuiteCompactMap" to customNamed, "testSuiteTiming" to sibling), discoverTestSuiteFiles(resources, listOf("*.xml"), defaultSuite))
		assertEquals(listOf("testSuiteTiming" to sibling), discoverTestSuiteFiles(resources, listOf("testng-*.xml"), defaultSuite))
		assertEquals(listOf("testSuiteIntegration" to nested), discoverTestSuiteFiles(resources, listOf("suites/*.xml"), defaultSuite))
		assertTrue(discoverTestSuiteFiles(resources, emptyList(), defaultSuite).isEmpty())
	}

	@Test
	fun `ReactorConfig resolves timeouts, exclude-groups, suite patterns, and named suites purely from properties`() {
		val base = ReactorConfig(
			values = mapOf(
				ReactorConfig.KEY_TEST_TIMEOUT to "5m",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy" to "none",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy.testSuiteTiming" to "45m",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.slow" to "20m",
				ReactorConfig.KEY_TEST_EXCLUDE_GROUPS to "slow, flaky",
				"${ReactorConfig.KEY_TEST_EXCLUDE_GROUPS}.heavy" to "decompile, slow",
				ReactorConfig.KEY_TEST_SUITE_PATTERN to "testng-*.xml",
				"${ReactorConfig.KEY_TEST_SUITE_PATTERN}.custom" to "suites/*.xml",
				"${ReactorConfig.KEY_TEST_SUITE_PATTERN}.plain" to "",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}slow" to "slow",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}heavy.smoke" to "src/test/resources/smoke.xml",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}plain.slow" to ""
			)
		)
		assertEquals(Duration.ofMinutes(5), base.resolveTestTimeout("normal", "test"))
		assertNull(base.resolveTestTimeout("heavy", "test"))
		assertNull(base.resolveTestTimeout("heavy", "allTests"))
		assertEquals(Duration.ofMinutes(45), base.resolveTestTimeout("heavy", "testSuiteTiming"))
		assertEquals(Duration.ofMinutes(20), base.resolveTestTimeout("slow", "test"))
		assertEquals(listOf("slow", "flaky", "decompile"), base.excludedTestGroups("heavy"))
		assertEquals(listOf("slow", "flaky"), base.excludedTestGroups("normal"))
		assertEquals(listOf("testng-*.xml"), base.testSuitePatterns("heavy"))
		assertEquals(listOf("suites/*.xml"), base.testSuitePatterns("custom"))
		assertTrue(base.testSuitePatterns("plain").isEmpty())
		assertEquals(mapOf("testSuiteSlow" to ("slow" to false), "testSuiteSmoke" to ("src/test/resources/smoke.xml" to true)), base.configuredTestSuites("heavy"))
		assertTrue(base.configuredTestSuites("plain").isEmpty())

		val profiled = ReactorConfig(
			values = mapOf(
				ReactorConfig.KEY_TEST_TIMEOUT to "15s",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy" to "none"
			),
			profileOverrideKeys = setOf(ReactorConfig.KEY_TEST_TIMEOUT)
		)
		assertEquals(Duration.ofSeconds(15), profiled.resolveTestTimeout("heavy", "test"))
	}

	private fun createTestNgReactor(name: String): File {
		val root = tempDir.dir(name)
		root.writeMinimalVersionCatalog(framework = "testng")
		root.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.name=timeout-suite-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=testng
			reactor.test.suite-pattern=testng-*.xml
			reactor.test.suite-pattern.custom=suites/*.xml
			reactor.test.suites.custom.smoke=src/test/resources/custom-smoke.xml
			reactor.test.exclude-groups=slow
			reactor.test.require-suite=true
			reactor.test.require-executed=true
			reactor.test.strict=true
			reactor.test.timeout=5m
			reactor.test.timeout.heavy=none
			reactor.test.timeout.heavy.testSuiteTiming=45m
			reactor.test.timeout.custom=12m
			reactor.test.reports=false
			reactor.profiles.file=gradle/profiles.properties
			"""
		)
		root.writeLines(
			"gradle/profiles.properties",
			"""
			default.reject=clean, build, --rerun-tasks
			default.lock=true

			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.reject=javadoc, testSuite*, allTests, --rerun-tasks
			quickcheck.timeout=15s
			quickcheck.lock=true
			quickcheck.reactor.test.timeout=15s
			"""
		)
		root.writeReactorViewSettings("timeout-suite-lab")
		root.writeReactorBuildScript()

		val heavy = root.dir("modules/heavy")
		heavy.writeTimeoutProbeBuild(includeTestNgParallelism = true)
		heavy.writeTestNgSuite("src/test/resources/testng.xml", "heavy", "org.example.heavy", """parallel="methods" thread-count="4"""", excludeGroups = listOf("timing", "decompile"))
		heavy.writeTestNgSuite("src/test/resources/testng-timing.xml", "heavy-timing", "org.example.heavy", includeGroups = listOf("timing"))
		heavy.writeLines(
			"src/test/java/org/example/heavy/HeavySampleTest.java",
			"""
			package org.example.heavy;
			import org.testng.annotations.*;
			public class HeavySampleTest {
				@Test public void regularTest() {}
				@Test(groups = "timing") public void timingTest() {}
				@Test(groups = "decompile") public void decompileTest() {}
				@Test(groups = "slow") public void slowTest() {}
			}
			"""
		)

		val custom = root.dir("modules/custom")
		custom.writeTimeoutProbeBuild()
		custom.writeTestNgSuite("src/test/resources/testng.xml", "custom", "org.example.custom")
		custom.writeTestNgSuite("src/test/resources/suites/integration.xml", "custom-int", "org.example.custom", includeGroups = listOf("integration"))
		custom.writeTestNgSuite("src/test/resources/custom-smoke.xml", "custom-smoke", "org.example.custom", includeGroups = listOf("smoke"))
		custom.writeLines(
			"src/test/java/org/example/custom/CustomSampleTest.java",
			"""
			package org.example.custom;
			import org.testng.annotations.*;
			public class CustomSampleTest {
				@Test(groups = "integration") public void integrationTest() {}
				@Test(groups = "smoke") public void smokeTest() {}
			}
			"""
		)

		val normal = root.dir("modules/normal")
		normal.writeTimeoutProbeBuild()
		normal.writeTestNgSuite("src/test/resources/testng.xml", "normal", "org.example.normal")
		return root
	}

	@Test
	fun `TestNG timeouts, allTests, custom suite patterns, named property suites, and -PtestGroups work end-to-end`() {
		val root = createTestNgReactor("testng-e2e")
		val heavyClass = "org.example.heavy.HeavySampleTest"
		val customClass = "org.example.custom.CustomSampleTest"

		// 1. Verify properties-resolved timeouts and inherited TestNG parallelism on allTests.
		runGradle(root, ":heavy:printTimeouts").build().apply {
			assertOutputContains("TIMEOUT:test=UNLIMITED|")
			assertOutputContains("TIMEOUT:allTests=UNLIMITED|parallel=methods|threads=4")
			assertOutputContains("TIMEOUT:testSuiteTiming=PT45M|")
		}
		runGradle(root, ":custom:printTimeouts").build().apply {
			assertOutputContains("TIMEOUT:test=PT12M")
			assertOutputContains("TIMEOUT:testSuiteIntegration=PT12M")
			assertOutputContains("TIMEOUT:testSuiteSmoke=PT12M")
		}
		runGradle(root, ":normal:printTimeouts").build().assertOutputContains("TIMEOUT:test=PT5M")

		// 2. Locked default profile blocks CLI tampering with reactor.test.timeout.<module>.
		runGradle(root, ":normal:printTimeouts", "-Preactor.test.timeout.normal=none").buildAndFail().assertOutputContains(PROFILE_LOCKED_PREFIX)

		// 3. Locked quickcheck clamps heavy and rejects both testSuite* and allTests.
		runGradle(root, ":heavy:quickcheck", "--tests", "HeavySampleTest").build().assertSucceeded(":heavy:quickcheck")
		runGradle(root, ":heavy:quickcheck", ":heavy:testSuiteTiming", "--tests", "HeavySampleTest").buildAndFail().assertOutputContains("rejects task ':heavy:testSuiteTiming'")
		runGradle(root, ":heavy:quickcheck", ":heavy:allTests", "--tests", "HeavySampleTest").buildAndFail().assertOutputContains("rejects task ':heavy:allTests'")

		// 4. Default :heavy:test runs only regularTest (excludes timing/decompile via testng.xml and slow via reactor.test.exclude-groups).
		runGradle(root, ":heavy:test", "--rerun").build().assertSucceeded(":heavy:test")
		root.assertTestResult("heavy", "test", heavyClass, included = listOf("regularTest"), excluded = listOf("timingTest", "decompileTest", "slowTest"))

		// 5. :heavy:allTests runs every test (regular + all excluded groups) in one pass into its own results dir.
		runGradle(root, ":heavy:allTests").build().assertSucceeded(":heavy:allTests")
		root.assertTestResult("heavy", "allTests", heavyClass, included = listOf("regularTest", "timingTest", "decompileTest", "slowTest"))

		// 6. :heavy:allTests --tests targets an excluded test without knowing its group or suite XML.
		runGradle(root, ":heavy:allTests", "--tests", "HeavySampleTest.decompileTest", "--rerun").build().assertSucceeded(":heavy:allTests")
		root.assertTestResult("heavy", "allTests", heavyClass, included = listOf("decompileTest"), excluded = listOf("regularTest"))

		// 7. Opt-in suites from testng-*.xml, per-module suites/*.xml pattern, and reactor.test.suites.<mod>.<name> all execute cleanly.
		runGradle(root, ":heavy:testSuiteTiming").build().assertSucceeded(":heavy:testSuiteTiming")
		root.assertTestResult("heavy", "testSuiteTiming", heavyClass, included = listOf("timingTest"), excluded = listOf("regularTest"))

		runGradle(root, ":custom:testSuiteIntegration", ":custom:testSuiteSmoke").build().assertSucceeded(":custom:testSuiteIntegration", ":custom:testSuiteSmoke")
		root.assertTestResult("custom", "testSuiteIntegration", customClass, included = listOf("integrationTest"))
		root.assertTestResult("custom", "testSuiteSmoke", customClass, included = listOf("smokeTest"))

		// 8. StrictTestEnforcement 0-tests guard protects testSuite* tasks.
		val emptySuiteFilter = runGradle(root, ":heavy:testSuiteTiming", "--tests", "NonExistentTest").buildAndFail()
		assertTrue(emptySuiteFilter.output.contains("No tests found") || emptySuiteFilter.output.contains("0 tests executed"), emptySuiteFilter.output)

		// 9. Ad-hoc -PtestGroups=decompile runs the excluded group directly (and works with --tests).
		runGradle(root, ":heavy:test", "-PtestGroups=decompile", "--tests", "HeavySampleTest.decompileTest", "--rerun").build().assertSucceeded(":heavy:test")
		root.assertTestResult("heavy", "test", heavyClass, included = listOf("decompileTest"), excluded = listOf("regularTest"))
	}

	@Test
	fun `JUnit 5 reactor configures exclude-groups, named tag suites, timeouts, allTests, and -PtestGroups purely via properties`() {
		val root = tempDir.dir("junit-tags")
		val taggedClass = "org.example.demo.TaggedTest"
		root.writeMinimalVersionCatalog()
		root.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.name=junit-tags-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=junit
			reactor.test.exclude-groups=slow
			reactor.test.exclude-groups.demo=integration
			reactor.test.suites.slow=slow
			reactor.test.timeout=5m
			reactor.test.timeout.demo=none
			reactor.test.require-executed=true
			reactor.test.strict=true
			reactor.test.reports=false
			"""
		)
		root.writeReactorViewSettings("junit-tags-lab")
		root.writeReactorBuildScript()

		val demo = root.dir("modules/demo")
		demo.writeTimeoutProbeBuild()
		demo.writeLines(
			"src/test/java/org/example/demo/TaggedTest.java",
			"""
			package org.example.demo;
			import org.junit.jupiter.api.*;
			class TaggedTest {
				@Test void fastTest() {}
				@Test @Tag("slow") void slowTest() {}
				@Test @Tag("integration") void integrationTest() {}
			}
			"""
		)

		// 1. reactor.test.timeout.demo=none clears the global 5m timeout on all Test tasks in :demo (zero kts config).
		runGradle(root, ":demo:printTimeouts").build().apply {
			assertOutputContains("TIMEOUT:test=UNLIMITED")
			assertOutputContains("TIMEOUT:allTests=UNLIMITED")
			assertOutputContains("TIMEOUT:testSuiteSlow=UNLIMITED")
		}

		// 2. Default :demo:test excludes both global slow and per-module integration tags.
		runGradle(root, ":demo:test").build().assertSucceeded(":demo:test")
		root.assertTestResult("demo", "test", taggedClass, included = listOf("fastTest"), excluded = listOf("slowTest", "integrationTest"))

		// 3. :demo:testSuiteSlow (via reactor.test.suites.slow=slow) runs only @Tag("slow") into its own results dir.
		runGradle(root, ":demo:testSuiteSlow").build().assertSucceeded(":demo:testSuiteSlow")
		root.assertTestResult("demo", "testSuiteSlow", taggedClass, included = listOf("slowTest"), excluded = listOf("fastTest"))

		// 4. :demo:test -PtestGroups=slow bypasses exclude-groups and runs only @Tag("slow").
		runGradle(root, ":demo:test", "-PtestGroups=slow", "--rerun").build().assertSucceeded(":demo:test")
		root.assertTestResult("demo", "test", taggedClass, included = listOf("slowTest"), excluded = listOf("fastTest"))

		// 5. :demo:allTests runs every test regardless of @Tag exclusions, and supports --tests on excluded tests.
		runGradle(root, ":demo:allTests").build().assertSucceeded(":demo:allTests")
		root.assertTestResult("demo", "allTests", taggedClass, included = listOf("fastTest", "slowTest", "integrationTest"))

		runGradle(root, ":demo:allTests", "--tests", "TaggedTest.integrationTest", "--rerun").build().assertSucceeded(":demo:allTests")
		root.assertTestResult("demo", "allTests", taggedClass, included = listOf("integrationTest"), excluded = listOf("fastTest"))
	}
}
