package org.jbax

import org.gradle.*
import org.gradle.api.*
import org.gradle.api.logging.*
import org.gradle.api.tasks.testing.*
import java.io.*
import java.time.*
import java.util.*
import kotlin.math.*

/// Wall-clock duration regression gate for unfiltered `:allTests` executions.
/// Stores one `<module>.properties` file per module inside `reactor.test.timing.dir`
/// (or `<module>/build/test-timing` when blank) so parallel module runs never contend on a shared file.
internal object TestTimingGate {
	const val KEY_DURATION_MS = "allTests.duration.ms"
	const val KEY_DURATION_HUMAN = "allTests.duration"
	const val KEY_TEST_COUNT = "allTests.test.count"
	const val KEY_RECORDED_AT = "allTests.recorded.at"
	const val KEY_GIT_HEAD = "allTests.git.head"

	fun isCliTestFiltered(startParameter: StartParameter): Boolean {
		startParameter.taskRequests.forEach { req ->
			val args = req.args
			var i = 0
			while (i < args.size) {
				val arg = args[i]
				when {
					arg == "--tests" && i + 1 < args.size -> {
						if (args[i + 1].trim() != "*") return true
						i += 2
						continue
					}
					arg.startsWith("--tests=") -> if (arg.substringAfter('=').trim() != "*") return true
				}
				i++
			}
		}
		return false
	}

	fun readBaselineMs(timingFile: File): Long? =
		timingFile.ifFile()?.let { readPropertiesFile(it)[KEY_DURATION_MS]?.trim()?.toLongOrNull()?.takeIf { ms -> ms > 0L } }

	fun writeBaseline(timingFile: File, durationMs: Long, testCount: Long, headSha: String) {
		val entries = LinkedHashMap<String, String>()
		entries[KEY_DURATION_MS] = durationMs.toString()
		entries[KEY_DURATION_HUMAN] = formatReactorDuration(Duration.ofMillis(durationMs))
		entries[KEY_TEST_COUNT] = testCount.toString()
		entries[KEY_RECORDED_AT] = Instant.now().toString()
		if (headSha.isNotEmpty()) entries[KEY_GIT_HEAD] = headSha
		writePropertiesFile(timingFile, entries)
	}

	fun evaluateAndRecord(
		modName: String,
		projDir: File,
		timingFile: File,
		elapsedMs: Long,
		executedTests: Long,
		maxIncreasePercent: Int,
		minGraceMs: Long,
		logger: Logger
	) {
		val git = GitRepo(projDir)
		val head = if (git.isGitRepo()) git.headSha()?.take(10).orEmpty() else ""
		val elapsedLabel = formatReactorDuration(Duration.ofMillis(elapsedMs))
		val baselineMs = readBaselineMs(timingFile)
		if (baselineMs == null) {
			writeBaseline(timingFile, elapsedMs, executedTests, head)
			logger.lifecycle("allTests timing baseline recorded for :{} -> {} ({}ms, {} test(s)) in {}", modName, elapsedLabel, elapsedMs, executedTests, timingFile.absolutePath)
			return
		}

		val factorLimitMs = ceil(baselineMs * (1.0 + maxIncreasePercent / 100.0)).toLong()
		val allowedMs = maxOf(factorLimitMs, baselineMs + minGraceMs)
		val deltaPct = ((elapsedMs - baselineMs).toDouble() / baselineMs.toDouble()) * 100.0
		val pctLabel = String.format(Locale.ROOT, "%+.1f%%", deltaPct)
		val baselineLabel = formatReactorDuration(Duration.ofMillis(baselineMs))
		val allowedLabel = formatReactorDuration(Duration.ofMillis(allowedMs))

		if (elapsedMs > allowedMs) {
			fail(
				"ALL_TESTS_TIMING_REGRESSION (:$modName): allTests took $elapsedLabel " +
					"(${elapsedMs}ms, $executedTests test(s)), exceeding recorded baseline $baselineLabel " +
					"(${baselineMs}ms) by $pctLabel (allowed max: $allowedLabel / +$maxIncreasePercent%, " +
					"grace=${formatReactorDuration(Duration.ofMillis(minGraceMs))}; baseline file: ${timingFile.absolutePath}). " +
					"Investigate and fix the performance/test slowdown."
			)
		}

		val shouldUpdate = elapsedMs < baselineMs || !git.isGitRepo() || git.isClean()
		if (shouldUpdate) {
			writeBaseline(timingFile, elapsedMs, executedTests, head)
			logger.lifecycle("allTests timing OK for :{} -> {} ({} vs baseline {}); updated {}", modName, elapsedLabel, pctLabel, baselineLabel, timingFile.absolutePath)
		} else {
			logger.lifecycle("allTests timing OK for :{} -> {} ({} vs baseline {}, limit {}); baseline kept (dirty working tree)", modName, elapsedLabel, pctLabel, baselineLabel, allowedLabel)
		}
	}
}

internal class AllTestsTimingListener(
	private val modName: String,
	private val projDir: File,
	private val timingFile: File,
	private val maxIncreasePercent: Int,
	private val minGraceMs: Long,
	private val cliFiltered: Boolean
) : TestListener {
	@Volatile private var startNanos: Long = 0L
	@Volatile private var filtered: Boolean = false
	@Volatile private var suitePassed: Boolean = false
	@Volatile private var executedTests: Long = 0L

	fun onTaskStart(task: Test) {
		startNanos = System.nanoTime()
		filtered = cliFiltered || task.filter.includePatterns.isNotEmpty()
		suitePassed = false
		executedTests = 0L
	}

	override fun beforeSuite(suite: TestDescriptor) {}
	override fun beforeTest(testDescriptor: TestDescriptor) {}
	override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}

	override fun afterSuite(suite: TestDescriptor, result: TestResult) {
		if (suite.parent != null) return
		executedTests = result.testCount
		suitePassed = result.resultType == TestResult.ResultType.SUCCESS &&
			result.failedTestCount == 0L &&
			result.skippedTestCount == 0L &&
			result.testCount > 0L
	}

	fun onTaskFinish(didWork: Boolean, logger: Logger) {
		if (!didWork || filtered || !suitePassed) return
		val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
		TestTimingGate.evaluateAndRecord(modName, projDir, timingFile, elapsedMs, executedTests, maxIncreasePercent, minGraceMs, logger)
	}
}

/// Attaches the `:allTests` duration regression gate when `reactor.test.timing.enabled=true`.
internal fun Project.configureTestTimingGate() {
	val config = getReactorConfig()
	if (!config.boolean(ReactorConfig.KEY_TEST_TIMING_ENABLED, false)) return

	val modName = project.name
	val projDir = project.projectDir
	val maxIncreasePercent = config.optionalBoundedInt(ReactorConfig.KEY_TEST_TIMING_MAX_INCREASE_PERCENT, min = 0)
		?: ReactorConfig.DEFAULT_TEST_TIMING_MAX_INCREASE_PERCENT
	val minGraceMs = if (config.hasKey(ReactorConfig.KEY_TEST_TIMING_MIN_GRACE)) {
		config.optionalDuration(ReactorConfig.KEY_TEST_TIMING_MIN_GRACE)?.toMillis() ?: 0L
	} else {
		parseReactorDuration(ReactorConfig.DEFAULT_TEST_TIMING_MIN_GRACE, ReactorConfig.KEY_TEST_TIMING_MIN_GRACE).toMillis()
	}
	val defaultDir = layout.buildDirectory.dir(ReactorConfig.DIR_TEST_TIMING).get().asFile
	val timingFile = resolveReactorDir(rootDir, config, ReactorConfig.KEY_TEST_TIMING_DIR, defaultDir) / "$modName.properties"
	val cliFiltered = TestTimingGate.isCliTestFiltered(gradle.startParameter)

	tasks.withType(Test::class.java).matching { it.name == "allTests" }.configureEach {
		val listener = AllTestsTimingListener(modName, projDir, timingFile, maxIncreasePercent, minGraceMs, cliFiltered)
		doFirst { listener.onTaskStart(this as Test) }
		addTestListener(listener)
		doLast { listener.onTaskFinish(didWork, logger) }
	}
}
