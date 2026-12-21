package org.jbax

import org.gradle.api.logging.*
import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// End-to-end TestKit and configuration-cache tests for `TestTimingGate`, `GenerateApiCatalogTask`, and `AttemptLogGate`.
class ReactorGatesAndCatalogTest {
	@TempDir lateinit var tempDir: File

	private fun createMultiModuleFixture(
		name: String,
		extraProps: String = "",
		profiles: String = "",
		initGitModules: Boolean = false
	): File {
		val root = tempDir.dir(name)
		root.writeTestReactor(
			reactorName = "gates-demo",
			framework = "junit",
			extraProps = extraProps,
			profiles = profiles
		)
		listOf("alpha", "beta").forEach { mod ->
			val modDir = root.dir("modules/$mod")
			modDir.writeFile("settings.gradle.kts", "rootProject.name = \"$mod\"\n")
			modDir.writeFile(
				"build.gradle.kts",
				"""
				plugins {
					id("org.jbax.internal-conventions")
				}
				""".trimIndent() + "\n"
			)
			modDir.writeFile(
				"src/main/java/module-info.java",
				"""
				module org.example.$mod {
					exports org.example.$mod.api;
				}
				""".trimIndent() + "\n"
			)
			modDir.writeFile(
				"src/main/java/org/example/$mod/api/SampleApi.java",
				"""
				package org.example.$mod.api;

				/// Entry point for $mod operations.
				public final class SampleApi {
					public static String greet(String name) { return "$mod:" + name; }
					public static String greet(String first, String last) { return first + last; }
					public int size() { return 1; }
				}
				""".trimIndent() + "\n"
			)
			modDir.writeFile(
				"src/main/java/org/example/$mod/internal/HiddenImpl.java",
				"""
				package org.example.$mod.internal;

				public final class HiddenImpl {
					public static void secret() {}
				}
				""".trimIndent() + "\n"
			)
			modDir.writeFile(
				"src/test/java/org/example/$mod/SampleApiTest.java",
				"""
				package org.example.$mod;

				import org.example.$mod.api.*;
				import org.junit.jupiter.api.*;
				import static org.junit.jupiter.api.Assertions.*;

				class SampleApiTest {
					@Test void greets() {
						assertEquals("$mod:hi", SampleApi.greet("hi"));
					}
				}
				""".trimIndent() + "\n"
			)
			if (initGitModules) {
				modDir.writeStandardGitIgnore()
				modDir.gitInitAndCommit("init")
			}
		}
		return root
	}

	private fun runGradle(root: File, vararg args: String): GradleRunner =
		GradleRunner.create()
			.withProjectDir(root)
			.withPluginClasspath()
			.withArguments(*args, "--configuration-cache", "--stacktrace")

	@Test
	fun `test timing gate defaults off, writes per-module files to default or shared dir, catches regressions, and reuses configuration cache`() {
		val root = createMultiModuleFixture("timing-gate", initGitModules = true)

		// 1. Disabled by default: writes no timing file.
		runGradle(root, ":alpha:allTests").build().assertSucceeded(":alpha:allTests")
		assertFalse(File(root, "modules/alpha/build/test-timing/alpha.properties").exists())

		// 2. Enabled with blank dir -> writes to <module>/build/test-timing/<module>.properties, CC store + reuse.
		File(root, "gradle/reactor.properties").appendText("\nreactor.test.timing.enabled=true\n")
		val cc1 = runGradle(root, ":alpha:allTests", "--rerun").build()
		assertTrue(cc1.output.contains("Configuration cache entry stored."), cc1.output)
		val defaultFile = File(root, "modules/alpha/build/test-timing/alpha.properties")
		assertTrue(defaultFile.isFile, "Expected default timing file at $defaultFile")
		assertEquals("1", readPropertiesFile(defaultFile)[TestTimingGate.KEY_TEST_COUNT])

		val cc2 = runGradle(root, ":alpha:allTests", "--rerun").build()
		assertTrue(cc2.output.contains("Reusing configuration cache."), cc2.output)

		// 3. Shared dir isolates per-module files (<dir>/alpha.properties and <dir>/beta.properties).
		val sharedDir = tempDir.dir("shared-timings")
		File(root, "gradle/reactor.properties").appendText(
			"""
			reactor.test.timing.dir=${sharedDir.absolutePath}
			reactor.test.timing.min-grace=none
			reactor.test.timing.max-increase-percent=50
			""".trimIndent() + "\n"
		)
		runGradle(root, ":alpha:allTests", "--rerun", ":beta:allTests", "--rerun").build().assertSucceeded(":alpha:allTests", ":beta:allTests")
		val alphaShared = File(sharedDir, "alpha.properties")
		val betaShared = File(sharedDir, "beta.properties")
		assertTrue(alphaShared.isFile, "Expected $alphaShared")
		assertTrue(betaShared.isFile, "Expected $betaShared")

		// 4. Regression over allowed threshold fails with ALL_TESTS_TIMING_REGRESSION (zero artificial sleep).
		File(root, "gradle/reactor.properties").appendText("reactor.test.timing.max-increase-percent=0\n")
		writePropertiesFile(alphaShared, mapOf(TestTimingGate.KEY_DURATION_MS to "1"))
		val failed = runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()
		assertTrue(failed.output.contains("ALL_TESTS_TIMING_REGRESSION (:alpha)"), failed.output)

		// 5. Filtered run (--tests) does not trip or overwrite the baseline.
		runGradle(root, ":alpha:allTests", "--tests", "SampleApiTest", "--rerun").build().assertSucceeded(":alpha:allTests")
		assertEquals("1", readPropertiesFile(alphaShared)[TestTimingGate.KEY_DURATION_MS])

		// 6. Locked profile blocks CLI tampering with reactor.test.timing.enabled.
		File(root, "gradle/profiles.properties").appendText("\ndefault.lock=true\n")
		val tampered = runGradle(root, ":alpha:allTests", "-Preactor.test.timing.enabled=false").buildAndFail()
		assertTrue(tampered.output.contains(PROFILE_LOCKED_PREFIX), tampered.output)
	}

	@Test
	fun `generateApiCatalog defaults to build dir, supports shared dir with index markers, and reuses configuration cache`() {
		val root = createMultiModuleFixture("api-catalog")

		// 1. Default output in <module>/build/api-catalog/<module>.md; CC store + reuse.
		val run1 = runGradle(root, ":alpha:generateApiCatalog").build()
		assertTrue(run1.output.contains("Configuration cache entry stored."), run1.output)
		val defaultCatalog = File(root, "modules/alpha/build/api-catalog/alpha.md")
		assertTrue(defaultCatalog.isFile, "Expected default catalog at $defaultCatalog")
		val text = defaultCatalog.readUtf8()
		assertTrue(text.contains("# `alpha` (`org.example.alpha`) - Live API Catalog"), text)
		assertTrue(text.contains("Entry point for alpha operations."), text)
		assertTrue(text.contains("`greet` (x2)"), text)
		assertTrue(text.contains("`size()`"), text)
		assertFalse(text.contains("HiddenImpl"), "Non-exported internal packages must be excluded:\n$text")

		val run2 = runGradle(root, ":alpha:generateApiCatalog").build()
		assertTrue(run2.output.contains("Reusing configuration cache."), run2.output)

		// 2. Shared dir + index file updates bounded markers with relative links for both modules.
		val docsRoot = tempDir.dir("catalog-docs")
		val sharedApiDir = docsRoot.dir("references/api")
		val indexFile = File(docsRoot, "SKILL.md")
		indexFile.writeText(
			"""
			# Utilities

			<!-- GENERATED-API-CATALOGS:START -->
			old content
			<!-- GENERATED-API-CATALOGS:END -->
			""".trimIndent() + "\n"
		)
		File(root, "gradle/reactor.properties").appendText(
			"""
			reactor.api-catalog.dir=${sharedApiDir.absolutePath}
			reactor.api-catalog.index.file=${indexFile.absolutePath}
			""".trimIndent() + "\n"
		)
		runGradle(root, ":alpha:generateApiCatalog", ":beta:generateApiCatalog").build()
			.assertSucceeded(":alpha:generateApiCatalog", ":beta:generateApiCatalog")
		assertTrue(File(sharedApiDir, "alpha.md").isFile)
		assertTrue(File(sharedApiDir, "beta.md").isFile)
		val updatedIndex = indexFile.readUtf8()
		assertTrue(updatedIndex.contains("- **[`alpha`](./references/api/alpha.md)** (`org.example.alpha`)"), updatedIndex)
		assertTrue(updatedIndex.contains("- **[`beta`](./references/api/beta.md)** (`org.example.beta`)"), updatedIndex)
		assertFalse(updatedIndex.contains("old content"), updatedIndex)
	}

	@Test
	fun `attempt log gate requires logAttempt on dirty trees, blocks duplicate diffs, trips breaker, resets cleanly, and supports shared dir`() {
		val sharedLedgerDir = tempDir.dir("shared-attempts")
		val root = createMultiModuleFixture(
			name = "attempt-log",
			extraProps = """
				reactor.attempt-log.enabled=true
				reactor.attempt-log.dir=${sharedLedgerDir.absolutePath}
				reactor.attempt-log.max-failures=2
			""",
			profiles = "default.lock=true\n",
			initGitModules = true
		)
		val alphaDir = File(root, "modules/alpha")
		val apiFile = File(alphaDir, "src/main/java/org/example/alpha/api/SampleApi.java")
		val ledgerFile = File(sharedLedgerDir, "alpha.jsonl")

		// 1. Clean working tree passes tests without logAttempt, and stores/reuses configuration cache.
		val cc1 = runGradle(root, ":alpha:allTests", "--rerun").build()
		assertTrue(cc1.output.contains("Configuration cache entry stored."), cc1.output)
		val cc2 = runGradle(root, ":alpha:allTests", "--rerun").build()
		assertTrue(cc2.output.contains("Reusing configuration cache."), cc2.output)

		// 2. Locked profile blocks CLI bypass of reactor.attempt-log.enabled.
		val tampered = runGradle(root, ":alpha:allTests", "-Preactor.attempt-log.enabled=false").buildAndFail()
		assertTrue(tampered.output.contains(PROFILE_LOCKED_PREFIX), tampered.output)

		// 3. Dirty working tree without logAttempt fails with ATTEMPT_NOT_LOGGED.
		apiFile.writeText(apiFile.readUtf8().replace("\"alpha:\" + name", "\"wrong1:\" + name"))
		val unlogged = runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()
		assertTrue(unlogged.output.contains("ATTEMPT_NOT_LOGGED"), unlogged.output)

		// 4. Short hypothesis is rejected.
		val shortHyp = runGradle(root, ":alpha:logAttempt", "--hypothesis=too short", "--change=changed greeting prefix to wrong1 for test").buildAndFail()
		assertTrue(shortHyp.output.contains("at least 20 characters"), shortHyp.output)

		// 5. Valid logAttempt allows test run and records failure outcome in JSONL ledger.
		runGradle(
			root, ":alpha:logAttempt",
			"-Phypothesis=First failing hypothesis describing prefix bug",
			"-Pchange=Changed SampleApi.greet return prefix to wrong1",
			"-Prisk=Low risk test change"
		).build().assertSucceeded(":alpha:logAttempt")
		assertTrue(ledgerFile.isFile, "Expected ledger at $ledgerFile")

		val fail1 = runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()
		assertEquals(TaskOutcome.FAILED, fail1.task(":alpha:allTests")?.outcome)

		// 6. Re-running the exact same failed diff fails immediately with DUPLICATE_ATTEMPT_DIFF.
		val dup = runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()
		assertTrue(dup.output.contains("DUPLICATE_ATTEMPT_DIFF"), dup.output)

		// 7. Second distinct failing attempt trips ABORT_AND_ASK_USER (max-failures=2).
		apiFile.writeText(apiFile.readUtf8().replace("\"wrong1:\" + name", "\"wrong2:\" + name"))
		runGradle(
			root, ":alpha:logAttempt",
			"--hypothesis=Second distinct hypothesis trying alternate prefix",
			"--change=Changed SampleApi.greet return prefix to wrong2"
		).build().assertSucceeded(":alpha:logAttempt")
		runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()

		val aborted = runGradle(root, ":alpha:allTests", "--rerun").buildAndFail()
		assertTrue(aborted.output.contains("ABORT_AND_ASK_USER"), aborted.output)
		assertTrue(aborted.output.contains("First failing hypothesis"), aborted.output)

		// 8. resetAttempts unlocks the breaker while preserving JSONL history, and a passing fix succeeds.
		runGradle(root, ":alpha:resetAttempts", "--reason=approved fix direction").build().assertSucceeded(":alpha:resetAttempts")
		apiFile.writeText(apiFile.readUtf8().replace("\"wrong2:\" + name", "\"alpha:\" + name + \"\""))
		runGradle(
			root, ":alpha:logAttempt",
			"--hypothesis=Restore exact alpha prefix matching SampleApiTest",
			"--change=Restored SampleApi.greet prefix back to alpha with suffix"
		).build().assertSucceeded(":alpha:logAttempt")
		runGradle(root, ":alpha:allTests", "--rerun").build().assertSucceeded(":alpha:allTests")

		val records = AttemptLogGate.readHistory(ledgerFile)
		assertTrue(records.any { it.kind == "reset" && it.reason == "approved fix direction" })
		assertTrue(records.last().let { it.kind == "outcome" && it.passed == true })
	}

	@Test
	fun `shared dir resolver anchors relative paths to real parent in views and ping-pong breaker detects under-5-percent reduction`() {
		val realParent = tempDir.dir("workspace/parent")
		val viewRoot = tempDir.dir("views/my-view")
		val viewConfig = ReactorConfig(mapOf(
			ReactorConfig.KEY_VIEW_PARENT_DIR to realParent.absolutePath,
			ReactorConfig.KEY_TEST_TIMING_DIR to "../doc/test-timing"
		))
		val resolved = resolveReactorDir(viewRoot, viewConfig, ReactorConfig.KEY_TEST_TIMING_DIR, File(viewRoot, "build/test-timing"))
		assertEquals(File(tempDir, "workspace/doc/test-timing").canonicalFile, resolved)

		val defaultFallback = resolveReactorDir(viewRoot, ReactorConfig(emptyMap()), ReactorConfig.KEY_TEST_TIMING_DIR, File(viewRoot, "build/test-timing"))
		assertEquals(File(viewRoot, "build/test-timing"), defaultFallback)

		// Direct deterministic threshold check (50% threshold with 0ms grace): 150ms passes, 151ms fails.
		val timingFile = File(tempDir, "unit-timing/mod.properties")
		val unitModDir = tempDir.dir("unit-mod")
		val logger = Logging.getLogger("timing-unit")
		writePropertiesFile(timingFile, mapOf(TestTimingGate.KEY_DURATION_MS to "100"))
		TestTimingGate.evaluateAndRecord("mod", unitModDir, timingFile, elapsedMs = 150L, executedTests = 5L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		writePropertiesFile(timingFile, mapOf(TestTimingGate.KEY_DURATION_MS to "100"))
		expectGradleFailure("ALL_TESTS_TIMING_REGRESSION (:mod)") {
			TestTimingGate.evaluateAndRecord("mod", unitModDir, timingFile, elapsedMs = 151L, executedTests = 5L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		}

		val pingPong = AttemptLogGate.evaluateBreaker(
			listOf(
				AttemptLedgerRecord(kind = "outcome", attempt = 1, diffSha256 = "aaa", filesChanged = listOf("A.java"), passed = false, total = 100, failed = 20, failedTests = listOf("T#a")),
				AttemptLedgerRecord(kind = "outcome", attempt = 2, diffSha256 = "bbb", filesChanged = listOf("A.java"), passed = false, total = 100, failed = 20, failedTests = listOf("T#a"))
			),
			maxConsecutiveFailures = 5
		)
		assertTrue(pingPong.tripped)
		assertTrue(pingPong.reason.contains("Ping-pong detected"), pingPong.reason)

		val progress = AttemptLogGate.evaluateBreaker(
			listOf(
				AttemptLedgerRecord(kind = "outcome", attempt = 1, diffSha256 = "aaa", filesChanged = listOf("A.java"), passed = false, total = 100, failed = 20, failedTests = listOf("T#a")),
				AttemptLedgerRecord(kind = "outcome", attempt = 2, diffSha256 = "bbb", filesChanged = listOf("A.java"), passed = false, total = 100, failed = 10, failedTests = listOf("T#b"))
			),
			maxConsecutiveFailures = 5
		)
		assertFalse(progress.tripped)
	}

	@Test
	fun `test timing gate refuses to worsen baseline unless module HEAD advances on a clean tree`() {
		val modDir = tempDir.dir("timing-head-mod")
		modDir.writeStandardGitIgnore()
		modDir.writeFile("Demo.java", "class Demo {}\n")
		val repo = modDir.gitInitAndCommit("initial")
		val firstSha = repo.headSha()!!.take(10)
		val timingFile = File(tempDir, "timing-head/mod.properties")
		val logger = Logging.getLogger("timing-head-unit")

		// 1. Initial recording captures duration and git HEAD.
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 1000L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("1000", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertEquals(firstSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])

		// 2. Clean tree, same HEAD, slower within threshold (+20%): passes but keeps original baseline (no upward ratchet).
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 1200L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("1000", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertEquals(firstSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])

		// 3. Clean tree, same HEAD, slower above threshold (+60%): fails loudly noting unchanged HEAD.
		val err = expectGradleFailure("ALL_TESTS_TIMING_REGRESSION (:mod)") {
			TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 1600L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		}
		assertTrue(err.message.orEmpty().contains("unchanged and clean"), err.message)
		assertEquals("1000", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])

		// 4. Clean tree, same HEAD, faster (-20%): updates baseline downward.
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 800L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("800", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertEquals(firstSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])

		// 5. Legacy baseline missing git.head: slower clean run keeps baseline; equal clean run anchors git.head.
		writePropertiesFile(timingFile, mapOf(TestTimingGate.KEY_DURATION_MS to "800"))
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 950L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("800", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertNull(readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 800L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals(firstSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])

		// 6. New module commit with dirty tree: slower run within threshold keeps baseline.
		modDir.writeFile("Demo.java", "class Demo { int x; }\n")
		repo.commitAll("second")
		val secondSha = repo.headSha()!!.take(10)
		assertNotEquals(firstSha, secondSha)
		modDir.writeFile("Demo.java", "class Demo { int x = 1; }\n")
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 960L, executedTests = 10L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("800", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertEquals(firstSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])

		// 7. New module commit with clean tree: slower run within threshold updates baseline and git.head.
		modDir.writeFile("Demo.java", "class Demo { int x; }\n")
		TestTimingGate.evaluateAndRecord("mod", modDir, timingFile, elapsedMs = 960L, executedTests = 11L, maxIncreasePercent = 50, minGraceMs = 0L, logger = logger)
		assertEquals("960", readPropertiesFile(timingFile)[TestTimingGate.KEY_DURATION_MS])
		assertEquals("11", readPropertiesFile(timingFile)[TestTimingGate.KEY_TEST_COUNT])
		assertEquals(secondSha, readPropertiesFile(timingFile)[TestTimingGate.KEY_GIT_HEAD])
	}
}
