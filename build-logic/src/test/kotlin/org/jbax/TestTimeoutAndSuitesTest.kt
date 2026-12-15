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
		val optsExpr = if (includeTestNgParallelism) """val opts = t.options as? org.gradle.api.tasks.testing.testng.TestNGOptions; """ else ""
		val extraFields = if (includeTestNgParallelism) """|parallel=${'$'}{opts?.parallel}|threads=${'$'}{opts?.threadCount}""" else ""
		val printStmt = """${optsExpr}println("TIMEOUT:${'$'}{t.name}=${'$'}{t.timeout.orNull?.toString() ?: "UNLIMITED"}|forks=${'$'}{t.maxParallelForks}$extraFields")"""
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

	private fun File.initInternalModule(name: String): File =
		dir("modules/$name").apply { writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n") }

	private fun File.assertTimeouts(module: String, vararg expectedLines: String) {
		runGradle(this, ":$module:printTimeouts").build().apply {
			expectedLines.forEach { assertOutputContains(it) }
		}
	}

	private fun File.assertTestResult(module: String, taskName: String, className: String, included: List<String>, excluded: List<String> = emptyList()) {
		val xml = File(this, "modules/$module/build/test-results/$taskName/TEST-$className.xml").readText()
		included.forEach { assertTrue(xml.contains(it), "Expected '$it' in $taskName XML:\n$xml") }
		excluded.forEach { assertFalse(xml.contains(it), "Did not expect '$it' in $taskName XML:\n$xml") }
	}

	private fun File.runTestAndAssertResult(
		module: String,
		taskName: String,
		className: String,
		vararg extraArgs: String,
		included: List<String>,
		excluded: List<String> = emptyList()
	) {
		val taskPath = ":$module:$taskName"
		runGradle(this, taskPath, *extraArgs).build().assertSucceeded(taskPath)
		assertTestResult(module, taskName, className, included, excluded)
	}

	@Test
	fun `timeout, suite naming, parallelism, and custom pattern discovery helpers work across conventions`() {
		val timeoutCfg = ReactorConfig(
			values = mapOf(
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy" to "none",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.padded" to " NONE ",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.long" to "30m"
			)
		)
		assertNull(timeoutCfg.resolveTestTimeout("heavy", "test"))
		assertNull(timeoutCfg.resolveTestTimeout("padded", "test"))
		assertEquals(Duration.ofMinutes(30), timeoutCfg.resolveTestTimeout("long", "test"))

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
				ReactorConfig.KEY_TEST_JVM_ARGS to "-Dscope=global",
				"${ReactorConfig.KEY_TEST_JVM_ARGS}.heavy" to "-Xmx64m -Dscope=module",
				"${ReactorConfig.KEY_TEST_JVM_ARGS}.heavy.testSuiteTiming" to "-XX:+UseSerialGC -Xmx16m -Dscope=task",
				"${ReactorConfig.KEY_TEST_JVM_ARGS}.heavy.testSuiteExtra" to "+-Dextra=1",
				"${ReactorConfig.KEY_TEST_JVM_ARGS}.heavy.allTests" to "none",
				ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS to "2",
				"${ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS}.heavy" to "3",
				"${ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS}.heavy.testSuiteTiming" to "none",
				"${ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS}.heavy.allTests" to "4",
				ReactorConfig.KEY_TEST_EXCLUDE_GROUPS to "slow, flaky",
				"${ReactorConfig.KEY_TEST_EXCLUDE_GROUPS}.heavy" to "+decompile, slow",
				"${ReactorConfig.KEY_TEST_EXCLUDE_GROUPS}.light" to "integration",
				"${ReactorConfig.KEY_TEST_EXCLUDE_GROUPS}.open" to "none",
				ReactorConfig.KEY_TEST_SUITE_PATTERN to "testng-*.xml",
				"${ReactorConfig.KEY_TEST_SUITE_PATTERN}.custom" to "suites/*.xml",
				"${ReactorConfig.KEY_TEST_SUITE_PATTERN}.plain" to "",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}slow" to "slow",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}heavy.smoke" to "src/test/resources/smoke.xml",
				"${ReactorConfig.KEY_TEST_SUITES_PREFIX}plain.slow" to "",
				ReactorConfig.KEY_TARGET_JDK to "25",
				"${ReactorConfig.KEY_TARGET_JDK}.legacy" to "17",
				ReactorConfig.KEY_TEST_REPORTS to "true",
				"${ReactorConfig.KEY_TEST_REPORTS}.heavy" to "false",
				ReactorConfig.KEY_JAVA_COMPILER_ARGS to "-parameters",
				"${ReactorConfig.KEY_JAVA_COMPILER_ARGS}.heavy" to "+-Xlint:all",
				"${ReactorConfig.KEY_JAVA_COMPILER_ARGS}.plain" to "none"
			)
		)
		assertEquals(Duration.ofMinutes(5), base.resolveTestTimeout("normal", "test"))
		assertNull(base.resolveTestTimeout("heavy", "test"))
		assertNull(base.resolveTestTimeout("heavy", "allTests"))
		assertEquals(Duration.ofMinutes(45), base.resolveTestTimeout("heavy", "testSuiteTiming"))
		assertEquals(Duration.ofMinutes(20), base.resolveTestTimeout("slow", "test"))
		assertEquals(listOf("-Dscope=global"), base.resolveTestJvmArgs("normal", "test"))
		assertEquals(listOf("-Xmx64m", "-Dscope=module"), base.resolveTestJvmArgs("heavy", "test"))
		assertEquals(listOf("-XX:+UseSerialGC", "-Xmx16m", "-Dscope=task"), base.resolveTestJvmArgs("heavy", "testSuiteTiming"))
		assertEquals(listOf("-Xmx64m", "-Dscope=module", "-Dextra=1"), base.resolveTestJvmArgs("heavy", "testSuiteExtra"))
		assertTrue(base.resolveTestJvmArgs("heavy", "allTests").isEmpty())
		assertEquals(2, base.resolveTestMaxParallelForks("normal", "test"))
		assertEquals(3, base.resolveTestMaxParallelForks("heavy", "test"))
		assertNull(base.resolveTestMaxParallelForks("heavy", "testSuiteTiming"))
		assertEquals(4, base.resolveTestMaxParallelForks("heavy", "allTests"))
		assertEquals(listOf("slow", "flaky", "decompile"), base.excludedTestGroups("heavy"))
		assertEquals(listOf("integration"), base.excludedTestGroups("light"))
		assertTrue(base.excludedTestGroups("open").isEmpty())
		assertEquals(listOf("slow", "flaky"), base.excludedTestGroups("normal"))
		assertEquals(listOf("testng-*.xml"), base.testSuitePatterns("heavy"))
		assertEquals(listOf("suites/*.xml"), base.testSuitePatterns("custom"))
		assertTrue(base.testSuitePatterns("plain").isEmpty())
		assertEquals(mapOf("testSuiteSlow" to ("slow" to false), "testSuiteSmoke" to ("src/test/resources/smoke.xml" to true)), base.configuredTestSuites("heavy"))
		assertTrue(base.configuredTestSuites("plain").isEmpty())
		// Universal module scoping applies to any reactor.* key without dedicated per-module helper methods.
		assertEquals("25", base.forModule("normal")[ReactorConfig.KEY_TARGET_JDK])
		assertEquals("17", base.forModule("legacy")[ReactorConfig.KEY_TARGET_JDK])
		assertTrue(base.forModule("normal").boolean(ReactorConfig.KEY_TEST_REPORTS, true))
		assertFalse(base.forModule("heavy").boolean(ReactorConfig.KEY_TEST_REPORTS, true))
		assertEquals(listOf("-parameters", "-Xlint:all"), base.forModule("heavy").whitespaceArgs(ReactorConfig.KEY_JAVA_COMPILER_ARGS))
		assertTrue(base.forModule("plain").whitespaceArgs(ReactorConfig.KEY_JAVA_COMPILER_ARGS).isEmpty())

		// Specificity-first precedence: profile+mod+task > mod+task > profile+mod > mod > profile > global.
		val profiled = ReactorConfig(
			values = mapOf(
				ReactorConfig.KEY_TEST_TIMEOUT to "5m",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy" to "none",
				"${ReactorConfig.KEY_TEST_TIMEOUT}.heavy.testSuiteTiming" to "45m",
				ReactorConfig.KEY_TEST_JVM_ARGS to "-Dscope=global",
				"${ReactorConfig.KEY_TEST_JVM_ARGS}.heavy" to "-Xmx64m",
				ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS to "2",
				"${ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS}.heavy" to "4"
			),
			profileValues = mapOf(
				ReactorConfig.KEY_TEST_TIMEOUT to "15s",
				ReactorConfig.KEY_TEST_JVM_ARGS to "-Dprofile=on",
				ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS to "1"
			),
			profileModuleValues = mapOf(
				"clamped" to mapOf(
					ReactorConfig.KEY_TEST_TIMEOUT to "20s",
					"${ReactorConfig.KEY_TEST_TIMEOUT}.testSuiteTiming" to "30s"
				),
				"heavy" to mapOf(
					"${ReactorConfig.KEY_TEST_TIMEOUT}.testSuiteTiming" to "10s"
				)
			)
		)
		// Global profile beats global file for modules without a module-level setting.
		assertEquals(Duration.ofSeconds(15), profiled.resolveTestTimeout("normal", "test"))
		assertEquals(listOf("-Dprofile=on"), profiled.resolveTestJvmArgs("normal", "test"))
		assertEquals(1, profiled.resolveTestMaxParallelForks("normal", "test"))
		// Module-level setting beats profile-global setting (specificity-first).
		assertNull(profiled.resolveTestTimeout("heavy", "test"))
		assertEquals(listOf("-Xmx64m"), profiled.resolveTestJvmArgs("heavy", "test"))
		assertEquals(4, profiled.resolveTestMaxParallelForks("heavy", "test"))
		// Profile+module+task beats module+task, and profile+module beats global/module.
		assertEquals(Duration.ofSeconds(10), profiled.resolveTestTimeout("heavy", "testSuiteTiming"))
		assertEquals(Duration.ofSeconds(20), profiled.resolveTestTimeout("clamped", "test"))
		assertEquals(Duration.ofSeconds(30), profiled.resolveTestTimeout("clamped", "testSuiteTiming"))

		listOf("0", "-2", "two").forEach { bad ->
			val invalid = ReactorConfig(values = mapOf(ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS to bad))
			expectGradleFailure(ReactorConfig.KEY_TEST_MAX_PARALLEL_FORKS) { invalid.resolveTestMaxParallelForks("heavy", "test") }
		}
	}

	private fun createReactor(dirName: String, reactorName: String, framework: String, extraProps: String, profiles: String? = null): File =
		tempDir.dir(dirName).writeTestReactor(
			reactorName = reactorName,
			framework = framework,
			extraProps = "reactor.test.require-executed=true\nreactor.test.strict=true\nreactor.test.reports=false\n" + extraProps.trimmedBlock(),
			profiles = profiles
		)

	private fun createTestNgReactor(name: String): File {
		val root = createReactor(
			dirName = name,
			reactorName = "timeout-suite-lab",
			framework = "testng",
			extraProps = """
			reactor.test.suite-pattern=testng-*.xml
			reactor.test.suite-pattern.custom=suites/*.xml
			reactor.test.suites.custom.smoke=src/test/resources/custom-smoke.xml
			reactor.test.exclude-groups=slow
			reactor.test.require-suite=true
			reactor.test.timeout=5m
			reactor.test.timeout.heavy=none
			reactor.test.timeout.heavy.testSuiteTiming=45m
			reactor.test.timeout.custom=12m
			reactor.test.max-parallel-forks.heavy.allTests=2
			""",
			profiles = """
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
		heavy.writeLines(
			"src/test/java/org/example/heavy/HeavySecondTest.java",
			"""
			package org.example.heavy;
			import org.testng.annotations.*;
			public class HeavySecondTest {
				@Test public void secondForkClassTest() {}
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

		// 1. Verify properties-resolved timeouts, forks, and inherited TestNG parallelism on allTests.
		root.assertTimeouts(
			"heavy",
			"TIMEOUT:test=UNLIMITED|forks=1|",
			"TIMEOUT:allTests=UNLIMITED|forks=2|parallel=methods|threads=4",
			"TIMEOUT:testSuiteTiming=PT45M|forks=1|"
		)
		root.assertTimeouts(
			"custom",
			"TIMEOUT:test=PT12M|forks=1",
			"TIMEOUT:testSuiteIntegration=PT12M|forks=1",
			"TIMEOUT:testSuiteSmoke=PT12M|forks=1"
		)
		root.assertTimeouts("normal", "TIMEOUT:test=PT5M|forks=1")

		// 2. Locked default profile blocks CLI tampering with reactor.test.timeout.<module>.
		runGradle(root, ":normal:printTimeouts", "-Preactor.test.timeout.normal=none").buildAndFail().assertOutputContains(PROFILE_LOCKED_PREFIX)

		// 3. Locked quickcheck clamps heavy and rejects both testSuite* and allTests.
		runGradle(root, ":heavy:quickcheck", "--tests", "HeavySampleTest").build().assertSucceeded(":heavy:quickcheck")
		runGradle(root, ":heavy:quickcheck", ":heavy:testSuiteTiming", "--tests", "HeavySampleTest").buildAndFail().assertOutputContains("rejects task ':heavy:testSuiteTiming'")
		runGradle(root, ":heavy:quickcheck", ":heavy:allTests", "--tests", "HeavySampleTest").buildAndFail().assertOutputContains("rejects task ':heavy:allTests'")

		// 4. Default :heavy:test runs only regularTest (excludes timing/decompile via testng.xml and slow via reactor.test.exclude-groups).
		root.runTestAndAssertResult("heavy", "test", heavyClass, "--rerun", included = listOf("regularTest"), excluded = listOf("timingTest", "decompileTest", "slowTest"))

		// 5. :heavy:allTests runs every test across both classes (with maxParallelForks=2) into its own results dir.
		root.runTestAndAssertResult("heavy", "allTests", heavyClass, included = listOf("regularTest", "timingTest", "decompileTest", "slowTest"))
		root.assertTestResult("heavy", "allTests", "org.example.heavy.HeavySecondTest", included = listOf("secondForkClassTest"))

		// 6. :heavy:allTests --tests targets an excluded test without knowing its group or suite XML.
		root.runTestAndAssertResult("heavy", "allTests", heavyClass, "--tests", "HeavySampleTest.decompileTest", "--rerun", included = listOf("decompileTest"), excluded = listOf("regularTest"))

		// 7. Opt-in suites from testng-*.xml, per-module suites/*.xml pattern, and reactor.test.suites.<mod>.<name> all execute cleanly.
		root.runTestAndAssertResult("heavy", "testSuiteTiming", heavyClass, included = listOf("timingTest"), excluded = listOf("regularTest"))

		runGradle(root, ":custom:testSuiteIntegration", ":custom:testSuiteSmoke").build().assertSucceeded(":custom:testSuiteIntegration", ":custom:testSuiteSmoke")
		root.assertTestResult("custom", "testSuiteIntegration", customClass, included = listOf("integrationTest"))
		root.assertTestResult("custom", "testSuiteSmoke", customClass, included = listOf("smokeTest"))

		// 8. StrictTestEnforcement 0-tests guard protects testSuite* tasks.
		val emptySuiteFilter = runGradle(root, ":heavy:testSuiteTiming", "--tests", "NonExistentTest").buildAndFail()
		assertTrue(emptySuiteFilter.output.contains("No tests found") || emptySuiteFilter.output.contains("0 tests executed"), emptySuiteFilter.output)

		// 9. Ad-hoc -PtestGroups=decompile runs the excluded group directly (and works with --tests).
		root.runTestAndAssertResult("heavy", "test", heavyClass, "-PtestGroups=decompile", "--tests", "HeavySampleTest.decompileTest", "--rerun", included = listOf("decompileTest"), excluded = listOf("regularTest"))
	}

	@Test
	fun `JUnit 5 reactor configures exclude-groups, named tag suites, timeouts, allTests, and -PtestGroups purely via properties`() {
		val taggedClass = "org.example.demo.TaggedTest"
		val root = createReactor(
			dirName = "junit-tags",
			reactorName = "junit-tags-lab",
			framework = "junit",
			extraProps = """
			reactor.test.exclude-groups=slow
			reactor.test.exclude-groups.demo=+integration
			reactor.test.suites.slow=slow
			reactor.test.timeout=5m
			reactor.test.timeout.demo=none
			reactor.test.max-parallel-forks=2
			reactor.test.max-parallel-forks.demo.testSuiteSlow=1
			reactor.test.max-parallel-forks.demo.allTests=none
			"""
		)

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
		demo.writeLines(
			"src/test/java/org/example/demo/SecondDemoTest.java",
			"""
			package org.example.demo;
			import org.junit.jupiter.api.*;
			class SecondDemoTest {
				@Test void parallelForkClassTest() {}
			}
			"""
		)

		// 1. Verify properties-resolved timeouts and cascading max-parallel-forks on all Test tasks in :demo (zero kts config).
		root.assertTimeouts(
			"demo",
			"TIMEOUT:test=UNLIMITED|forks=2",
			"TIMEOUT:allTests=UNLIMITED|forks=1",
			"TIMEOUT:testSuiteSlow=UNLIMITED|forks=1"
		)

		// 2. Default :demo:test runs across 2 parallel forks and excludes both global slow and per-module integration tags.
		root.runTestAndAssertResult("demo", "test", taggedClass, included = listOf("fastTest"), excluded = listOf("slowTest", "integrationTest"))
		root.assertTestResult("demo", "test", "org.example.demo.SecondDemoTest", included = listOf("parallelForkClassTest"))

		// 3. :demo:testSuiteSlow (via reactor.test.suites.slow=slow) runs only @Tag("slow") into its own results dir.
		root.runTestAndAssertResult("demo", "testSuiteSlow", taggedClass, included = listOf("slowTest"), excluded = listOf("fastTest"))

		// 4. :demo:test -PtestGroups=slow bypasses exclude-groups and runs only @Tag("slow").
		root.runTestAndAssertResult("demo", "test", taggedClass, "-PtestGroups=slow", "--rerun", included = listOf("slowTest"), excluded = listOf("fastTest"))

		// 5. :demo:allTests runs every test regardless of @Tag exclusions, and supports --tests on excluded tests.
		root.runTestAndAssertResult("demo", "allTests", taggedClass, included = listOf("fastTest", "slowTest", "integrationTest"))
		root.runTestAndAssertResult("demo", "allTests", taggedClass, "--tests", "TaggedTest.integrationTest", "--rerun", included = listOf("integrationTest"), excluded = listOf("fastTest"))
	}

	@Test
	fun `cascading reactor test jvm-args apply global, module, task, and none overrides with zero module Gradle code`() {
		val root = createReactor(
			dirName = "jvm-args-cascade",
			reactorName = "jvm-args-lab",
			framework = "testng",
			extraProps = """
			reactor.test.suite-pattern=*.xml
			reactor.test.require-suite=true
			reactor.test.jvm-args=-Dscope.flag=global
			reactor.test.jvm-args.stress=-Xmx64m -Dscope.flag=module
			reactor.test.jvm-args.stress.testSuiteStress=-XX:+UseSerialGC -Xms16m -Xmx16m -Dscope.flag=task
			reactor.test.jvm-args.stress.allTests=none
			reactor.module.forbid-custom-tasks=true
			"""
		)

		val plain = root.initInternalModule("plain")
		plain.writeTestNgSuite("src/test/resources/testng.xml", "plain", "org.example.plain")
		plain.writeLines(
			"src/test/java/org/example/plain/PlainJvmArgsTest.java",
			"""
			package org.example.plain;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class PlainJvmArgsTest {
				@Test public void usesGlobalJvmArgs() {
					assertEquals(System.getProperty("scope.flag"), "global");
				}
			}
			"""
		)

		val stress = root.initInternalModule("stress")
		stress.writeTestNgSuite("src/test/resources/testng.xml", "stress-default", "org.example.stress", excludeGroups = listOf("stress"))
		stress.writeTestNgSuite("src/test/resources/testng-stress.xml", "stress-only", "org.example.stress", includeGroups = listOf("stress"))
		stress.writeLines(
			"src/test/java/org/example/stress/StressJvmArgsTest.java",
			"""
			package org.example.stress;
			import org.testng.annotations.*;
			import java.lang.management.*;
			import java.util.*;
			import static org.testng.Assert.*;
			public class StressJvmArgsTest {
				@Test public void defaultTestUsesModuleOrClearedArgs() {
					String flag = System.getProperty("scope.flag");
					if (flag != null) {
						assertEquals(flag, "module");
						assertTrue(Runtime.getRuntime().maxMemory() <= 80L * 1024 * 1024, "maxMemory=" + Runtime.getRuntime().maxMemory());
					}
				}
				@Test(groups = "stress") public void stressSuiteUsesTaskOverrideJvmArgs() {
					assertEquals(System.getProperty("scope.flag"), "task");
					List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
					assertTrue(args.contains("-XX:+UseSerialGC"), "args=" + args);
					assertTrue(Runtime.getRuntime().maxMemory() <= 24L * 1024 * 1024, "maxMemory=" + Runtime.getRuntime().maxMemory());
				}
			}
			"""
		)

		runGradle(root, ":plain:test", ":stress:test", ":stress:testSuiteStress").build()
			.assertSucceeded(":plain:test", ":stress:test", ":stress:testSuiteStress")

		// Verify `none` clears inherited module/global jvm-args on :stress:allTests.
		val clearProbe = stress.writeLines(
			"src/test/java/org/example/stress/ClearArgsTest.java",
			"""
			package org.example.stress;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class ClearArgsTest {
				@Test(groups = "cleared") public void allTestsClearsInheritedJvmArgs() {
					assertNull(System.getProperty("scope.flag"));
				}
			}
			"""
		)
		assertTrue(clearProbe.isFile)
		runGradle(root, ":stress:allTests", "--tests", "ClearArgsTest").build().assertSucceeded(":stress:allTests")
	}
}
