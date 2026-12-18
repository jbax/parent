package org.jbax

import com.fasterxml.jackson.annotation.*
import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.logging.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.gradle.api.tasks.testing.*
import java.io.*
import java.time.*

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class AttemptLedgerRecord(
	val kind: String,
	val attempt: Int? = null,
	val timestamp: String = "",
	val diffSha256: String? = null,
	val filesChanged: List<String>? = null,
	val hypothesis: String? = null,
	val change: String? = null,
	val risk: String? = null,
	val task: String? = null,
	val passed: Boolean? = null,
	val total: Long? = null,
	val failed: Long? = null,
	val failedTests: List<String>? = null,
	val elapsedMs: Long? = null,
	val reason: String? = null
)

internal data class LiveGitDiff(val diffSha256: String, val filesChanged: List<String>) {
	val isClean: Boolean get() = filesChanged.isEmpty()
}

internal data class BreakerVerdict(val tripped: Boolean, val reason: String)

private val ATTEMPT_EXCLUDED_PREFIXES = listOf("build/", ".gradle/", ".cleanup/", ".git/")
private val ATTEMPT_WHITESPACE_REGEX = Regex("""\s+""")

/// Diff-bound attempt logging and ping-pong abort circuit-breaker for `Test` tasks.
/// Stores one `<module>.jsonl` ledger per module inside `reactor.attempt-log.dir`
/// (or `<module>/build/attempt-log` when blank) so parallel module runs never contend on a shared file.
internal object AttemptLogGate {
	private fun execGit(dir: File, vararg args: String): Triple<Int, ByteArray, String> =
		runCommandBytes(dir = dir, command = listOf("git") + args, timeoutSeconds = 30L, gitEnv = true, label = "attempt-log: git ${args.joinToString(" ")}")

	private fun runGit(dir: File, vararg args: String): ByteArray {
		val (exitCode, stdout, stderr) = execGit(dir, *args)
		if (exitCode != 0) fail("attempt-log: git ${args.joinToString(" ")} failed (exit $exitCode) in ${dir.absolutePath}: $stderr")
		return stdout
	}

	private fun isExcludedPath(relPath: String): Boolean {
		val norm = relPath.replace('\\', '/')
		return ATTEMPT_EXCLUDED_PREFIXES.any { norm.startsWith(it) || norm == it.removeSuffix("/") }
	}

	private fun parseNullSeparatedPaths(raw: ByteArray): List<String> =
		String(raw, Charsets.UTF_8).split('\u0000').filter { it.isNotEmpty() && !isExcludedPath(it) }

	fun computeDiff(projectDir: File): LiveGitDiff {
		val hasHead = execGit(projectDir, "rev-parse", "--verify", "--quiet", ReactorConfig.HEAD).first == 0
		val trackedRaw = if (hasHead) {
			runGit(projectDir, "diff", "--name-only", "--no-renames", "-z", ReactorConfig.HEAD)
		} else {
			runGit(projectDir, "diff", "--cached", "--name-only", "--no-renames", "-z")
		}
		val trackedFiles = parseNullSeparatedPaths(trackedRaw).sorted()
		val untrackedFiles = parseNullSeparatedPaths(runGit(projectDir, "ls-files", "--others", "--exclude-standard", "-z")).sorted()
		val allFiles = (trackedFiles + untrackedFiles).distinct().sorted()
		if (allFiles.isEmpty()) return LiveGitDiff("CLEAN", emptyList())

		val hex = sha256Hex { digest ->
			digest.update("TRACKED_DIFF\u0000".utf8Bytes())
			if (trackedFiles.isNotEmpty()) {
				if (hasHead) {
					digest.update(runGit(projectDir, *(listOf("diff", "--no-renames", ReactorConfig.HEAD, "--") + trackedFiles).toTypedArray()))
				} else {
					digest.update(runGit(projectDir, *(listOf("diff", "--cached", "--no-renames", "--") + trackedFiles).toTypedArray()))
					digest.update("\u0000WORKTREE_DIFF\u0000".utf8Bytes())
					digest.update(runGit(projectDir, *(listOf("diff", "--no-renames", "--") + trackedFiles).toTypedArray()))
				}
			}
			digest.update("\u0000UNTRACKED_FILES\u0000".utf8Bytes())
			untrackedFiles.forEach { rel ->
				val file = projectDir / rel
				if (file.isFile) {
					val bytes = file.readBytes()
					digest.update("FILE\u0000$rel\u0000${bytes.size}\u0000".utf8Bytes())
					digest.update(bytes)
					digest.update("\n".utf8Bytes())
				}
			}
		}
		return LiveGitDiff(hex, allFiles)
	}

	fun readHistory(file: File): List<AttemptLedgerRecord> {
		if (!file.isFile) return emptyList()
		return file.readUtf8Lines().mapNotNull { line ->
			val trimmed = line.trim()
			if (trimmed.isEmpty()) null else runCatching { parseJson<AttemptLedgerRecord>(trimmed) }.getOrNull()
		}
	}

	fun activeWindow(history: List<AttemptLedgerRecord>): List<AttemptLedgerRecord> {
		var start = 0
		for (i in history.indices) {
			val r = history[i]
			if (r.kind == "reset" || (r.kind == "outcome" && r.passed == true)) start = i + 1
		}
		return if (start >= history.size) emptyList() else history.subList(start, history.size)
	}

	fun appendRecord(file: File, record: AttemptLedgerRecord) {
		file.parentFile?.ensureDir()
		file.appendText(toJson(record, pretty = false) + "\n", Charsets.UTF_8)
	}

	fun normalizeText(text: String): String = text.trim().lowercase().replace(ATTEMPT_WHITESPACE_REGEX, " ")

	fun evaluateBreaker(active: List<AttemptLedgerRecord>, maxConsecutiveFailures: Int): BreakerVerdict {
		val failures = active.filter { it.kind == "outcome" && it.passed != true }
		if (failures.size >= maxConsecutiveFailures) {
			return BreakerVerdict(true, "Consecutive test failures reached ${failures.size} (limit: $maxConsecutiveFailures).")
		}
		if (failures.size >= 2) {
			val prev = failures[failures.size - 2]
			val curr = failures[failures.size - 1]
			val prevFiles = prev.filesChanged.orEmpty()
			val currFiles = curr.filesChanged.orEmpty()
			val prevTests = prev.failedTests.orEmpty()
			val currTests = curr.failedTests.orEmpty()
			val fileOverlap = prevFiles.any { it in currFiles }
			val testOverlap = prevTests.any { it in currTests }
			if (fileOverlap || testOverlap) {
				val prevFailed = prev.failed ?: 0L
				val currFailed = curr.failed ?: 0L
				val nonMonotonic = when {
					prevFailed <= 0L -> currFailed >= prevFailed
					currFailed >= prevFailed -> true
					else -> ((prevFailed - currFailed).toDouble() / prevFailed.toDouble()) < 0.05
				}
				if (nonMonotonic) {
					val overlapKind = when {
						fileOverlap && testOverlap -> "overlapping files and failing tests"
						fileOverlap -> "overlapping files"
						else -> "overlapping failing tests"
					}
					return BreakerVerdict(true, "Ping-pong detected on $overlapKind: failed tests went $prevFailed -> $currFailed (< 5% reduction).")
				}
			}
		}
		return BreakerVerdict(false, "")
	}

	fun formatAbortBanner(moduleName: String, verdict: BreakerVerdict, active: List<AttemptLedgerRecord>): String {
		val logsByDiff = linkedMapOf<String, AttemptLedgerRecord>()
		active.forEach { r -> if (r.kind == "log" && r.diffSha256 != null) logsByDiff[r.diffSha256] = r }
		val outcomes = active.filter { it.kind == "outcome" }
		return buildString {
			append("\n=== ABORT_AND_ASK_USER ===\n")
			append("Module: :").append(moduleName).append('\n')
			append("Trigger: ").append(verdict.reason).append("\n\n")
			append("| # | Diff | Files | Hypothesis | Change | Outcome | Failed Tests |\n")
			append("|---|---|---|---|---|---|---|\n")
			outcomes.forEachIndexed { idx, out ->
				val diff = out.diffSha256.orEmpty()
				val log = logsByDiff[diff]
				val num = out.attempt?.takeIf { it > 0 } ?: (idx + 1)
				val files = out.filesChanged.orEmpty().csv().take(60).replace("|", "\\|")
				val hyp = (log?.hypothesis ?: "(unlogged)").take(80).replace("|", "\\|")
				val chg = (log?.change ?: "(unlogged)").take(80).replace("|", "\\|")
				val res = if (out.passed == true) "PASS (${out.total ?: 0L})" else "FAIL (${out.failed ?: 0L}/${out.total ?: 0L})"
				val failedTests = out.failedTests.orEmpty()
				val tests = failedTests.take(4).csv().replace("|", "\\|") +
					if (failedTests.size > 4) " (+${failedTests.size - 4} more)" else ""
				append("| #").append(num)
					.append(" | `").append(diff.take(12)).append('`')
					.append(" | ").append(files)
					.append(" | ").append(hyp)
					.append(" | ").append(chg)
					.append(" | ").append(res)
					.append(" | ").append(tests)
					.append(" |\n")
			}
			append("\nSTOP editing immediately. Report the attempt table above to the user and ask for direction.\n")
			append("Only after user approval, run:\n")
			append("  ./gradlew :").append(moduleName).append(":resetAttempts -Preason=\"<user direction>\"\n")
		}
	}
}

/// Records a diff-bound hypothesis and change summary in `<dir>/<module>.jsonl` before running tests.
abstract class LogAttemptTask : DefaultTask() {
	@get:Input abstract val moduleName: Property<String>
	@get:Internal abstract val moduleDir: DirectoryProperty
	@get:Internal abstract val ledgerFile: RegularFileProperty
	@get:Input abstract val maxFailures: Property<Int>

	@get:Input @get:Optional @get:Option(option = "hypothesis", description = "Root-cause hypothesis (>= 20 chars).")
	abstract val hypothesis: Property<String>

	@get:Input @get:Optional @get:Option(option = "change", description = "Exact edit summary (>= 20 chars).")
	abstract val change: Property<String>

	@get:Input @get:Optional @get:Option(option = "risk", description = "Optional regression risk note.")
	abstract val risk: Property<String>

	@TaskAction
	fun record() {
		val modName = moduleName.get()
		val hyp = hypothesis.text.orEmpty()
		val chg = change.text.orEmpty()
		val riskText = risk.text.orEmpty()
		if (hyp.length < 20) fail("logAttempt: hypothesis (--hypothesis or -Phypothesis) is required and must be at least 20 characters (got ${hyp.length}).")
		if (chg.length < 20) fail("logAttempt: change (--change or -Pchange) is required and must be at least 20 characters (got ${chg.length}).")

		val live = AttemptLogGate.computeDiff(moduleDir.get().asFile)
		if (live.isClean) fail("logAttempt: working tree in :$modName has no uncommitted changes to log.")

		val file = ledgerFile.get().asFile
		val active = AttemptLogGate.activeWindow(AttemptLogGate.readHistory(file))
		val breaker = AttemptLogGate.evaluateBreaker(active, maxFailures.get())
		if (breaker.tripped) fail(AttemptLogGate.formatAbortBanner(modName, breaker, active))

		val alreadyFailed = active.firstOrNull { it.kind == "outcome" && it.passed != true && it.diffSha256 == live.diffSha256 }
		if (alreadyFailed != null) {
			fail("DUPLICATE_ATTEMPT_DIFF: current diff (${live.diffSha256.take(12)}) already failed in attempt #${alreadyFailed.attempt ?: 0}. Make a genuinely different change before logging a new attempt.")
		}

		val lastLog = active.lastOrNull { it.kind == "log" }
		if (lastLog != null) {
			if (AttemptLogGate.normalizeText(hyp) == AttemptLogGate.normalizeText(lastLog.hypothesis.orEmpty())) {
				fail("logAttempt: hypothesis duplicates the immediately preceding attempt (#${lastLog.attempt ?: 0}). State a genuinely new hypothesis.")
			}
			if (AttemptLogGate.normalizeText(chg) == AttemptLogGate.normalizeText(lastLog.change.orEmpty())) {
				fail("logAttempt: change duplicates the immediately preceding attempt (#${lastLog.attempt ?: 0}). Describe a genuinely different change.")
			}
		}

		val nextAttempt = (active.filter { it.kind == "log" }.mapNotNull { it.attempt }.maxOrNull() ?: 0) + 1
		AttemptLogGate.appendRecord(
			file,
			AttemptLedgerRecord(
				kind = "log",
				attempt = nextAttempt,
				timestamp = Instant.now().toString(),
				diffSha256 = live.diffSha256,
				filesChanged = live.filesChanged,
				hypothesis = hyp,
				change = chg,
				risk = riskText
			)
		)
		logger.lifecycle("logAttempt: recorded attempt #{} for :{} (diff={}, files={}) -> {}", nextAttempt, modName, live.diffSha256.take(12), live.filesChanged.size, file.absolutePath)
	}
}

/// Appends a reset marker to `<dir>/<module>.jsonl` (preserving full JSONL history) to unlock a tripped breaker.
abstract class ResetAttemptsTask : DefaultTask() {
	@get:Input abstract val moduleName: Property<String>
	@get:Internal abstract val ledgerFile: RegularFileProperty

	@get:Input @get:Optional @get:Option(option = "reason", description = "Reason for resetting the attempt circuit-breaker.")
	abstract val reason: Property<String>

	@TaskAction
	fun reset() {
		val modName = moduleName.get()
		val file = ledgerFile.get().asFile
		val reasonText = reason.text ?: "manual reset"
		AttemptLogGate.appendRecord(
			file,
			AttemptLedgerRecord(kind = "reset", timestamp = Instant.now().toString(), reason = reasonText)
		)
		logger.lifecycle("resetAttempts: appended reset marker for :{} (reason={}) -> {}", modName, reasonText, file.absolutePath)
	}
}

internal class AttemptLogTestListener(
	private val modName: String,
	private val projDir: File,
	private val ledgerFile: File,
	private val maxFailures: Int,
	private val taskPath: String
) : TestListener {
	@Volatile private var armed: Boolean = false
	@Volatile private var armedDiff: LiveGitDiff? = null
	@Volatile private var armedAttempt: Int = 0
	@Volatile private var startNanos: Long = 0L
	private val failedTestNames: MutableList<String> = mutableListOf()

	fun arm() {
		armed = false
		armedDiff = null
		armedAttempt = 0
		startNanos = 0L
		synchronized(failedTestNames) { failedTestNames.clear() }

		val active = AttemptLogGate.activeWindow(AttemptLogGate.readHistory(ledgerFile))
		val breaker = AttemptLogGate.evaluateBreaker(active, maxFailures)
		if (breaker.tripped) fail(AttemptLogGate.formatAbortBanner(modName, breaker, active))

		val live = AttemptLogGate.computeDiff(projDir)
		if (live.isClean) return

		val alreadyFailed = active.firstOrNull { it.kind == "outcome" && it.passed != true && it.diffSha256 == live.diffSha256 }
		if (alreadyFailed != null) {
			fail(
				"DUPLICATE_ATTEMPT_DIFF: current diff (${live.diffSha256.take(12)}) in :$modName already failed in attempt #${alreadyFailed.attempt ?: 0}.\n" +
					"Make a genuinely different change, then run:\n" +
					"  ./gradlew :$modName:logAttempt -Phypothesis=\"...\" -Pchange=\"...\" -Prisk=\"...\""
			)
		}

		val matchingLog = active.lastOrNull { it.kind == "log" && it.diffSha256 == live.diffSha256 }
		if (matchingLog == null) {
			fail(
				"ATTEMPT_NOT_LOGGED: uncommitted changes in :$modName (${live.filesChanged.size} file(s), diff=${live.diffSha256.take(12)}) have no matching logAttempt entry.\n" +
					"Files: ${live.filesChanged.csv()}\n" +
					"Run:\n" +
					"  ./gradlew :$modName:logAttempt -Phypothesis=\"<why this fixes the root cause (>=20 chars)>\" -Pchange=\"<exact edit summary (>=20 chars)>\" -Prisk=\"<regression risk>\""
			)
		}

		armedDiff = live
		armedAttempt = matchingLog.attempt ?: 0
		startNanos = System.nanoTime()
		armed = true
	}

	override fun beforeSuite(suite: TestDescriptor) {}
	override fun beforeTest(testDescriptor: TestDescriptor) {}

	override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
		if (armed && result.resultType == TestResult.ResultType.FAILURE) {
			val cls = testDescriptor.className?.substringAfterLast('.') ?: "Unknown"
			synchronized(failedTestNames) { failedTestNames.add("$cls#${testDescriptor.name}") }
		}
	}

	override fun afterSuite(suite: TestDescriptor, result: TestResult) {
		if (!armed || suite.parent != null) return
		val live = armedDiff ?: return
		val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
		val passed = result.resultType == TestResult.ResultType.SUCCESS
		val failed = if (!passed && result.failedTestCount == 0L) 1L else result.failedTestCount
		val failedSnapshot = synchronized(failedTestNames) { failedTestNames.distinct().sorted() }
		AttemptLogGate.appendRecord(
			ledgerFile,
			AttemptLedgerRecord(
				kind = "outcome",
				attempt = armedAttempt,
				timestamp = Instant.now().toString(),
				diffSha256 = live.diffSha256,
				filesChanged = live.filesChanged,
				task = taskPath,
				passed = passed,
				total = result.testCount,
				failed = failed,
				failedTests = failedSnapshot,
				elapsedMs = elapsedMs
			)
		)
		if (!passed) {
			val updatedActive = AttemptLogGate.activeWindow(AttemptLogGate.readHistory(ledgerFile))
			val verdict = AttemptLogGate.evaluateBreaker(updatedActive, maxFailures)
			if (verdict.tripped) Logging.getLogger("attempt-log-gate").error(AttemptLogGate.formatAbortBanner(modName, verdict, updatedActive))
		}
	}
}

/// Registers `logAttempt` and `resetAttempts`, and enforces the attempt-log gate on `Test` tasks when `reactor.attempt-log.enabled=true`.
internal fun Project.configureAttemptLogGate() {
	val config = getReactorConfig()
	val modName = project.name
	val projDir = project.projectDir
	val enforced = config.boolean(ReactorConfig.KEY_ATTEMPT_LOG_ENABLED, false)
	val maxFailures = config.optionalBoundedInt(ReactorConfig.KEY_ATTEMPT_LOG_MAX_FAILURES, min = 2)
		?: ReactorConfig.DEFAULT_ATTEMPT_LOG_MAX_FAILURES
	val defaultDir = layout.buildDirectory.dir(ReactorConfig.DIR_ATTEMPT_LOG).get().asFile
	val ledgerFile = resolveReactorDir(rootDir, config, ReactorConfig.KEY_ATTEMPT_LOG_DIR, defaultDir) / "$modName.jsonl"

	val logAttemptTask = tasks.register("logAttempt", LogAttemptTask::class.java) {
		group = "verification"
		description = "Logs a diff-bound hypothesis and change summary before running tests when reactor.attempt-log.enabled=true."
		moduleName.set(modName)
		moduleDir.set(projDir)
		this.ledgerFile.set(ledgerFile)
		this.maxFailures.set(maxFailures)
		prop("hypothesis")?.let { hypothesis.convention(it) }
		prop("change")?.let { change.convention(it) }
		prop("risk")?.let { risk.convention(it) }
	}

	val resetAttemptsTask = tasks.register("resetAttempts", ResetAttemptsTask::class.java) {
		group = "verification"
		description = "Appends a reset marker to the attempt ledger to unlock a tripped circuit-breaker."
		moduleName.set(modName)
		this.ledgerFile.set(ledgerFile)
		prop("reason")?.let { reason.convention(it) }
	}

	tasks.withType(Test::class.java).configureEach {
		mustRunAfter(logAttemptTask, resetAttemptsTask)
		if (!enforced) return@configureEach
		val listener = AttemptLogTestListener(modName, projDir, ledgerFile, maxFailures, path)
		doFirst { listener.arm() }
		addTestListener(listener)
	}
}
