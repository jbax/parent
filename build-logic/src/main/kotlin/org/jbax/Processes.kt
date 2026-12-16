package org.jbax

import java.io.*
import java.util.concurrent.*

/// True when the current JVM runs on Windows.
internal fun isWindowsOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean = osName.startsWith("windows", ignoreCase = true)

/// OS-aware Gradle wrapper executable inside `dir`.
internal fun wrapperFile(dir: File): File = dir / if (isWindowsOs()) "gradlew.bat" else "gradlew"

private fun processBuilder(dir: File?, command: List<String>, gitEnv: Boolean, env: Map<String, String> = emptyMap()): ProcessBuilder =
	ProcessBuilder(command).apply {
		if (dir != null) directory(dir)
		if (gitEnv) { environment()["GIT_TERMINAL_PROMPT"] = "0"; environment()["GIT_EDITOR"] = "true" }
		if (env.isNotEmpty()) environment().putAll(env)
	}

private fun drainAsync(stream: InputStream, buf: ByteArrayOutputStream): Thread =
	Thread { stream.use { it.copyTo(buf) } }.apply { isDaemon = true; start() }

private fun waitForProcess(proc: Process, timeoutSeconds: Long, timeoutMessage: () -> String, vararg drainers: Thread): Int {
	if (timeoutSeconds > 0L) {
		if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
			proc.destroyForcibly()
			drainers.forEach { it.join(2000L) }
			fail(timeoutMessage())
		}
		drainers.forEach { it.join(5000L) }
		return proc.exitValue()
	}
	val code = proc.waitFor()
	drainers.forEach { it.join() }
	return code
}

/// Runs `command` in `dir` (optional), returning `(exitCode, combinedOutput)` (empty output when `inheritIo` is true). Fails on timeout when `timeoutSeconds > 0`.
fun runCommand(dir: File? = null, command: List<String>, inheritIo: Boolean = false, timeoutSeconds: Long = 0L, gitEnv: Boolean = false, env: Map<String, String> = emptyMap(), label: String = command.firstOrNull() ?: "command"): Pair<Int, String> {
	val builder = processBuilder(dir, command, gitEnv, env)
	val timeoutMsg = { "${label}_TIMEOUT: process timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}" }
	if (inheritIo) {
		val proc = builder.inheritIO().start()
		return waitForProcess(proc, timeoutSeconds, timeoutMsg) to ""
	}
	val process = builder.redirectErrorStream(true).start()
	val buf = ByteArrayOutputStream()
	val reader = drainAsync(process.inputStream, buf)
	val code = waitForProcess(process, timeoutSeconds, timeoutMsg, reader)
	return code to buf.toString(Charsets.UTF_8)
}

/// Runs `command` capturing raw stdout bytes and UTF-8 stderr text separately, failing on timeout when `timeoutSeconds > 0`.
fun runCommandBytes(dir: File? = null, command: List<String>, timeoutSeconds: Long = 30L, gitEnv: Boolean = false, label: String = command.firstOrNull() ?: "command"): Triple<Int, ByteArray, String> {
	val proc = processBuilder(dir, command, gitEnv).redirectErrorStream(false).start()
	val stdoutBuf = ByteArrayOutputStream()
	val stderrBuf = ByteArrayOutputStream()
	val stdoutThread = drainAsync(proc.inputStream, stdoutBuf)
	val stderrThread = drainAsync(proc.errorStream, stderrBuf)
	val code = waitForProcess(proc, timeoutSeconds, { "$label timed out after ${timeoutSeconds}s" }, stdoutThread, stderrThread)
	return Triple(code, stdoutBuf.toByteArray(), stderrBuf.toString(Charsets.UTF_8).trim())
}

/// Runs `command` and fails with `onFailure(exitCode, output)` when the exit code is non-zero.
fun runCommandOrFail(dir: File? = null, command: List<String>, inheritIo: Boolean = false, timeoutSeconds: Long = 0L, gitEnv: Boolean = false, env: Map<String, String> = emptyMap(), label: String = command.firstOrNull() ?: "command", onFailure: (Int, String) -> String = { code, out -> "$label failed with exit code $code${if (out.isBlank()) "" else ":\n$out"}" }): String {
	val (exitCode, output) = runCommand(dir, command, inheritIo, timeoutSeconds, gitEnv, env, label)
	if (exitCode != 0) fail(onFailure(exitCode, output))
	return output
}
