package org.jbax.view

import org.gradle.api.logging.*
import org.jbax.*
import java.io.*
import java.util.concurrent.*

/// Best-effort launch of a visual diff tool for conflict review.
internal object ExternalDiff {
	/// Test hook; production leaves this null and uses the candidate list.
	internal var launcher: ((File, File, Logger) -> Boolean)? = null

	private fun candidates(): List<List<String>> = buildList {
		val os = System.getProperty("os.name").lowercase()
		if (os.contains("mac")) add(listOf("/Applications/IntelliJ IDEA.app/Contents/MacOS/idea", "diff"))
		add(listOf("idea", "diff"))
		add(listOf("code", "--diff"))
		add(listOf("meld"))
		if (os.contains("windows")) {
			System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }?.let { localAppData ->
				add(listOf("$localAppData\\Programs\\Microsoft VS Code\\bin\\code.cmd", "--diff"))
			}
		}
	}

	fun launch(left: File, right: File, logger: Logger): Boolean {
		launcher?.let { return it(left, right, logger) }
		for (command in candidates()) {
			try {
				val process = ProcessBuilder(command + listOf(left.absolutePath, right.absolutePath))
					.redirectErrorStream(true).start()
				if (!process.waitFor(500, TimeUnit.MILLISECONDS) || process.exitValue() == 0) {
					logger.lifecycle("opened diff: {} {} {}", command.joinToString(" "), left.name, right.name)
					return true
				}
			} catch (_: Exception) {
			}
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
			git.runOrNull("show", ":2:$path")?.let { left.writeText(it) }
			git.runOrNull("show", ":3:$path")?.let { right.writeText(it) }
			launch(left, right, logger)
		}
	}
}
