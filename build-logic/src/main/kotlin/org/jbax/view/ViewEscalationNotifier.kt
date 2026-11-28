package org.jbax.view

import org.gradle.api.logging.*
import org.jbax.*
import java.io.*
import java.net.*
import java.nio.file.*
import java.time.*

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
	val atomicRollback: Boolean,
	val autoSyncAttempted: Boolean,
	val rolledBackModules: List<String>,
	val pushedModules: List<String>,
	val conflicts: List<ConflictModuleDetail>,
	val recoverySteps: List<String>,
	val summary: String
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

	fun clearConflictReport(viewDir: File) {
		File(viewDir, FILE_CONFLICT_REPORT).delete()
	}

	fun writeAndNotify(config: ReactorConfig, rootDir: File, logger: Logger, report: ConflictReport): File {
		val reportFile = writeAtomic(File(report.viewDir, FILE_CONFLICT_REPORT), report.toJson())
		notifyEscalation(config, rootDir, logger, report)
		return reportFile
	}

	private fun writeAtomic(target: File, content: String): File {
		target.parentFile?.mkdirs()
		val tmp = File(target.parentFile, "${target.name}.tmp")
		tmp.writeText(content, Charsets.UTF_8)
		Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
		return target
	}

	private fun notifyEscalation(config: ReactorConfig, rootDir: File, logger: Logger, report: ConflictReport) {
		val inboxDir = config.value("reactor.notify.inbox.dir", "").trim()
		if (inboxDir.isNotEmpty()) {
			runCatching {
				val dir = resolvePath(rootDir, inboxDir).apply { mkdirs() }
				val name = "${System.currentTimeMillis()}-${report.view}-${report.operation}.json"
				writeAtomic(File(dir, name), report.toJson())
			}.onFailure { logger.warn("Failed writing escalation inbox event: {}", it.message) }
		}

		val webhookUrl = config.value("reactor.notify.webhook.url", "").trim()
		if (webhookUrl.isNotEmpty() && isEndpointAllowed(config, webhookUrl, "reactor.notify.webhook.allow-insecure", "escalation webhook", logger)) {
			runCatching {
				post(webhookUrl, "application/json; charset=utf-8", report.toJson(), resolveTimeoutMs(config))
			}.onFailure { logger.warn("Escalation webhook delivery failed: {}", it.message) }
		}
	}

	private fun isEndpointAllowed(config: ReactorConfig, url: String, allowInsecureKey: String, label: String, logger: Logger): Boolean {
		val allowInsecure = config.value(allowInsecureKey, "false").toBoolean()
		if (!allowInsecure && !url.startsWith("https://")) {
			logger.warn("Skipping insecure {} URL (set {}=true for local tests)", label, allowInsecureKey)
			return false
		}
		return true
	}

	private fun resolveTimeoutMs(config: ReactorConfig): Int {
		val duration = config.optionalDuration(ReactorConfig.KEY_NOTIFY_TIMEOUT) ?: return 0
		return duration.toMillis().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
	}

	private fun post(url: String, contentType: String, payload: String, timeoutMs: Int) {
		val conn = URI(url).toURL().openConnection() as HttpURLConnection
		conn.requestMethod = "POST"
		conn.doOutput = true
		if (timeoutMs > 0) {
			conn.connectTimeout = timeoutMs
			conn.readTimeout = timeoutMs
		}
		conn.setRequestProperty("Content-Type", contentType)
		conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
		val code = conn.responseCode
		if (code !in 200..299) throw IOException("HTTP $code")
	}
}
