package org.jbax.view

import org.gradle.api.logging.*
import org.jbax.*
import java.io.*
import java.net.*
import java.time.*
import java.util.concurrent.*

/// Machine-readable conflict detail for a single participant repository.
internal data class ConflictModuleDetail(
	val module: String,
	val repo: String,
	val worktree: String,
	val base: String,
	val baseSha: String?,
	val cloneSha: String?,
	val mergeBaseSha: String?,
	val conflictingFiles: List<String>,
	val reason: String
) {
	fun toJsonDocument(): JsonDocument = JsonDocument.create()
		.set("module", module)
		.set("repo", repo)
		.set("worktree", worktree)
		.set("base", base)
		.set("baseSha", baseSha)
		.set("cloneSha", cloneSha)
		.set("mergeBaseSha", mergeBaseSha)
		.set("conflictingFiles", conflictingFiles)
		.set("reason", reason)
}

/// Structured conflict/failure report written for automated recovery and escalation.
internal data class ConflictReport(
	val view: String,
	val viewDir: File,
	val operation: String,
	val branch: String,
	val conflicts: List<ConflictModuleDetail>,
	val recoverySteps: List<String>,
	val summary: String,
	val atomicRollback: Boolean = false,
	val autoSyncAttempted: Boolean = false,
	val rolledBackModules: List<String> = emptyList(),
	val pushedModules: List<String> = emptyList()
) {
	fun toJson(): String = JsonDocument.create()
		.set("schema", 1)
		.set("timestamp", OffsetDateTime.now().toString())
		.set("view", view)
		.set("viewDir", viewDir.absolutePath)
		.set("operation", operation)
		.set("branch", branch)
		.set("atomicRollback", atomicRollback)
		.set("autoSyncAttempted", autoSyncAttempted)
		.set("rolledBackModules", rolledBackModules)
		.set("pushedModules", pushedModules)
		.set("summary", summary)
		.set("conflicts", conflicts.map { it.toJsonDocument() })
		.set("recoverySteps", recoverySteps)
		.render()
}

/// Writes atomic conflict recovery reports and dispatches optional escalation notifications
/// (local JSON inbox or generic HTTP webhook) without leaking secrets.
internal object ViewEscalationNotifier {
	const val FILE_CONFLICT_REPORT = ".view-conflict.json"

	fun clearConflictReport(viewDir: File) { (viewDir / FILE_CONFLICT_REPORT).delete() }

	fun writeAndNotify(config: ReactorConfig, rootDir: File, logger: Logger, report: ConflictReport): File {
		val payload = report.toJson()
		val reportFile = writeFileAtomically(report.viewDir / FILE_CONFLICT_REPORT, payload)
		notifyEscalation(config, rootDir, logger, report, payload)
		return reportFile
	}

	fun escalate(config: ReactorConfig, rootDir: File, logger: Logger, report: ConflictReport, headline: String, includeRecoverySteps: Boolean = true, trailingDetail: String? = null): Nothing {
		val reportFile = writeAndNotify(config, rootDir, logger, report)
		fail(buildString {
			append(headline)
			append("\nConflict report: ").append(reportFile.absolutePath)
			if (includeRecoverySteps && report.recoverySteps.isNotEmpty()) append('\n').append(report.recoverySteps.joinToString("\n") { "  $it" })
			if (!trailingDetail.isNullOrBlank()) append('\n').append(trailingDetail)
		})
	}

	private fun notifyEscalation(config: ReactorConfig, rootDir: File, logger: Logger, report: ConflictReport, payload: String) {
		config["reactor.notify.inbox.dir"]?.let { inboxDir ->
			runCatching {
				val dir = resolvePath(rootDir, inboxDir).ensureDir()
				writeFileAtomically(dir / "${System.currentTimeMillis()}-${report.view}-${report.operation}.json", payload)
			}.onFailure { logger.warn("Failed writing escalation inbox event: {}", it.message) }
		}
		config["reactor.notify.webhook.url"]?.let { webhookUrl ->
			if (isEndpointAllowed(config, webhookUrl, "reactor.notify.webhook.allow-insecure", "escalation webhook", logger)) {
				runCatching {
					val timeoutMs = config.optionalDuration(ReactorConfig.KEY_NOTIFY_TIMEOUT)?.toMillis()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
					post(webhookUrl, "application/json; charset=utf-8", payload, timeoutMs)
				}.onFailure { logger.warn("Escalation webhook delivery failed: {}", it.message) }
			}
		}
	}

	private fun isEndpointAllowed(config: ReactorConfig, url: String, allowInsecureKey: String, label: String, logger: Logger): Boolean {
		if (!config.boolean(allowInsecureKey) && !url.startsWith("https://")) {
			logger.warn("Skipping insecure {} URL (set {}=true for local tests)", label, allowInsecureKey)
			return false
		}
		return true
	}

	private fun post(url: String, contentType: String, payload: String, timeoutMs: Int) {
		val conn = URI(url).toURL().openConnection() as HttpURLConnection
		conn.requestMethod = "POST"
		conn.doOutput = true
		if (timeoutMs > 0) { conn.connectTimeout = timeoutMs; conn.readTimeout = timeoutMs }
		conn.setRequestProperty("Content-Type", contentType)
		conn.outputStream.use { it.write(payload.utf8Bytes()) }
		val code = conn.responseCode
		if (code !in 200..299) throw IOException("HTTP $code")
	}
}

/// Best-effort launch of a visual diff tool for conflict review.
internal object ExternalDiff {
	/// Test hook; production leaves this null and uses the candidate list.
	internal var launcher: ((File, File, Logger) -> Boolean)? = null

	private fun candidates(): List<List<String>> = buildList {
		val os = System.getProperty("os.name").orEmpty().lowercase()
		if ("mac" in os) add(listOf("/Applications/IntelliJ IDEA.app/Contents/MacOS/idea", "diff"))
		add(listOf("idea", "diff"))
		add(listOf("code", "--diff"))
		add(listOf("meld"))
		if (isWindowsOs(os)) System.getenv("LOCALAPPDATA").trimmedOrNull()?.let { add(listOf("$it\\Programs\\Microsoft VS Code\\bin\\code.cmd", "--diff")) }
	}

	fun launch(left: File, right: File, logger: Logger): Boolean {
		launcher?.let { return it(left, right, logger) }
		for (command in candidates()) {
			try {
				val process = ProcessBuilder(command + listOf(left.absolutePath, right.absolutePath)).redirectErrorStream(true).start()
				if (!process.waitFor(500, TimeUnit.MILLISECONDS) || process.exitValue() == 0) {
					logger.lifecycle("opened diff: {} {} {}", command.joinToString(" "), left.name, right.name)
					return true
				}
			} catch (_: Exception) {}
		}
		logger.warn("no visual diff tool found; compare {} and {}", left.absolutePath, right.absolutePath)
		return false
	}

	fun openConflicts(repo: File, logger: Logger) {
		val git = GitRepo(repo)
		git.conflictedFiles().forEach { path ->
			val ext = File(path).extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ".tmp"
			val left = File.createTempFile("ours-", ext).apply { deleteOnExit() }
			val right = File.createTempFile("theirs-", ext).apply { deleteOnExit() }
			git.runOrNull("show", ":2:$path")?.let { left.writeUtf8(it) }
			git.runOrNull("show", ":3:$path")?.let { right.writeUtf8(it) }
			launch(left, right, logger)
		}
	}
}
