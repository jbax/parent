package org.jbax

import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.plugins.*
import org.gradle.api.provider.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.*
import java.util.*
import java.util.concurrent.*

internal val WHITESPACE_REGEX = Regex("\\s+")
private val JVM_FILE_LOCKS = ConcurrentHashMap<String, Any>()

/// Returns a stable JVM-wide monitor object keyed by `file`'s canonical path (avoids `String.intern()`).
internal fun jvmFileLock(file: File): Any = JVM_FILE_LOCKS.computeIfAbsent(file.canonicalPath) { Any() }
private val REACTOR_DURATION_REGEX = Regex("""^(\d+)\s*(ms|s|m|h)$""", RegexOption.IGNORE_CASE)

/// Parses a positive duration such as `500ms`, `15s`, `5m`, or `2h`.
fun parseReactorDuration(raw: String, settingName: String): Duration {
	val trimmed = raw.trim()
	val match = REACTOR_DURATION_REGEX.matchEntire(trimmed) ?: fail("Invalid duration '$raw' for '$settingName'; expected a positive value with unit ms, s, m, or h (e.g. 500ms, 15s, 5m, 30m).")
	val amount = match.groupValues[1].toLongOrNull() ?: fail("Duration overflow '$raw' for '$settingName'.")
	if (amount <= 0L) fail("Duration '$raw' for '$settingName' must be greater than zero.")
	return when (match.groupValues[2].lowercase()) {
		"ms" -> Duration.ofMillis(amount)
		"s" -> Duration.ofSeconds(amount)
		"m" -> Duration.ofMinutes(amount)
		"h" -> Duration.ofHours(amount)
		else -> fail("Unsupported duration unit in '$raw' for '$settingName'.")
	}
}

/// Parses a duration or returns `null` when `raw` is null, blank, or `none` (case-insensitive).
internal fun parseOptionalReactorDuration(raw: String?, settingName: String): Duration? =
	raw.nonNoneOrNull()?.let { parseReactorDuration(it, settingName) }

/// Formats a [Duration] into a concise human-readable string (e.g. `15.2s`, `350ms`).
fun formatReactorDuration(duration: Duration): String {
	val ms = duration.toMillis()
	return when {
		ms < 1000L -> "${ms}ms"
		ms < 60_000L -> String.format(Locale.ROOT, "%.1fs", ms / 1000.0)
		else -> {
			val secs = ms / 1000L
			"${secs / 60}m${secs % 60}s"
		}
	}
}

internal operator fun File.div(child: String): File = File(this, child)
internal val File.buildFile: File get() = this / ReactorConfig.FILE_BUILD
internal val File.settingsFile: File get() = this / ReactorConfig.FILE_SETTINGS
internal val File.gradlePropsFile: File get() = this / ReactorConfig.FILE_GRADLE_PROPS
internal val File.viewPropsFile: File get() = this / ReactorConfig.FILE_VIEW_PROPS
internal val File.viewManifestFile: File get() = this / ReactorConfig.FILE_VIEW_MANIFEST
internal val File.releaseManifestFile: File get() = this / ReactorConfig.FILE_RELEASE_MANIFEST
internal val File.moduleInfoFile: File get() = this / ReactorConfig.FILE_MODULE_INFO
internal val File.modulesDir: File get() = this / ReactorConfig.DIR_MODULES
internal val File.testsDir: File get() = this / ReactorConfig.DIR_TESTS
internal val File.buildLogicDir: File get() = this / ReactorConfig.DIR_BUILD_LOGIC
internal val File.gradleDir: File get() = this / ReactorConfig.DIR_GRADLE
internal val File.gitDir: File get() = this / ReactorConfig.DIR_GIT

fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

/// Trimmed string, or `null` when null, blank, or equal to `none` (case-insensitive).
internal fun String?.nonNoneOrNull(): String? = trimmedOrNull()?.takeUnless { it.equals("none", ignoreCase = true) }

internal val Property<String>.text: String? get() = orNull.trimmedOrNull()
internal fun Property<String>.textOr(default: String): String = text ?: default
internal fun Property<String>.requireText(message: String): String = text ?: fail(message)
internal val Property<Boolean>.isTrue: Boolean get() = getOrElse(false)

@get:JvmName("dirFile") internal val Provider<Directory>.file: File get() = get().asFile
@get:JvmName("dirCanonical") internal val Provider<Directory>.canonical: File get() = get().asFile.canonicalFile
@get:JvmName("regFile") internal val Provider<RegularFile>.file: File get() = get().asFile

internal fun Map<String, String>.trimmed(key: String): String? = this[key].trimmedOrNull()
internal fun Project.prop(name: String): String? = findProperty(name)?.toString().trimmedOrNull()
internal fun fail(message: String): Nothing = throw GradleException(message)
internal fun failMissingSetting(key: String, context: String, example: String, cliHint: String = "-P$key=..."): Nothing = fail("Missing required setting '$key' for $context. Configure it in gradle/reactor.properties (e.g. $example) or pass $cliHint.")
internal fun Iterable<String>.csv(sep: String = ", "): String = joinToString(sep)
internal fun Iterable<String>.bulletLines(prefix: String = " - "): String = joinToString("\n") { "$prefix$it" }
internal fun Iterable<File>.names(): List<String> = map { it.name }
internal fun Iterable<File>.namesCsv(): String = names().csv()
internal fun String.utf8Bytes(): ByteArray = toByteArray(Charsets.UTF_8)
internal fun InputStream.readUtf8(): String = bufferedReader(Charsets.UTF_8).use { it.readText() }
internal val File.unixPath: String get() = invariantSeparatorsPath
internal fun File.ifFile(): File? = takeIf { it.isFile }
internal fun File.ifDir(): File? = takeIf { it.isDirectory }
internal fun File.ensureDir(): File = apply { Files.createDirectories(toPath()) }
internal fun File.readUtf8(): String = readText(Charsets.UTF_8)
internal fun File.readUtf8Lines(): List<String> = readLines(Charsets.UTF_8)
internal val File.childFiles: List<File> get() = listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.name }
internal val File.childDirs: List<File> get() = listFiles()?.filter { it.isDirectory }.orEmpty().sortedBy { it.name }
internal fun File.childFiles(predicate: (File) -> Boolean): List<File> = childFiles.filter(predicate)
internal fun File.childDirs(predicate: (File) -> Boolean): List<File> = childDirs.filter(predicate)
internal fun File.copyFileTo(target: File): File = target.also { it.parentFile?.ensureDir(); Files.copy(toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING) }
internal fun sortedPropertiesKey(props: Map<String, String>): String = props.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
internal fun systemPropertiesKey(predicate: (String) -> Boolean): String = System.getProperties().stringPropertyNames().filter(predicate).sorted().joinToString(";") { "$it=${System.getProperty(it)}" }

fun parseCsvList(raw: String): List<String> = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

fun parseCsvSet(raw: String): Set<String> = parseCsvList(raw).toSet()

fun parseWhitespaceArgs(raw: String): List<String> = raw.trimmedOrNull()?.split(WHITESPACE_REGEX).orEmpty()

/// Parses an integer constrained to `[min, max]`, throwing `GradleException` with `label` on error.
internal fun parseBoundedInt(raw: String, label: String, min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): Int {
	val parsed = raw.trim().toIntOrNull() ?: fail("Invalid $label '$raw'; expected an integer.")
	if (parsed < min || parsed > max) {
		val bounds = when {
			min == 1 && max == Int.MAX_VALUE -> "a positive integer"
			max == Int.MAX_VALUE -> ">= $min"
			else -> "in $min..$max"
		}
		fail("Invalid $label '$raw'; expected $bounds.")
	}
	return parsed
}

fun expandHomePath(path: String): String = if (path == "~" || path.startsWith("~/") || path.startsWith("~\\")) System.getProperty("user.home") + path.removePrefix("~") else path

fun resolvePath(baseDir: File, path: String): File = File(expandHomePath(path)).let { if (it.isAbsolute) it else baseDir / it.path }

fun parseStrictBoolean(raw: Any?, source: String, hint: String = "expected Boolean or 'true'/'false'"): Boolean = when (raw) {
	is Boolean -> raw
	is String -> when (raw.trim().lowercase()) {
		"true" -> true
		"false" -> false
		else -> fail("Invalid boolean for '$source': '$raw' ($hint).")
	}
	else -> fail("Invalid boolean for '$source': '$raw' ($hint).")
}

/// Parses an optional boolean setting, defaulting to `false` when null or blank.
internal fun parseOptionalBoolean(raw: String?, source: String): Boolean = raw.trimmedOrNull()?.let { parseStrictBoolean(it, source, "expected true or false") } ?: false
internal fun Map<String, String>.optionalBoolean(key: String): Boolean = parseOptionalBoolean(this[key], key)

/// Strips a trailing `# ...` comment from a property value line.
internal fun stripInlineComment(raw: String): String {
	val trimmed = raw.trim()
	if (trimmed.startsWith("#")) return ""
	for (i in 1 until trimmed.length) {
		if (trimmed[i] == '#' && trimmed[i - 1].isWhitespace()) return trimmed.substring(0, i).trimEnd()
	}
	return trimmed
}

/// Converts a `*`/`?` wildcard glob into an anchored regular expression.
internal fun globToRegex(glob: String): Regex {
	val sb = StringBuilder("^")
	for (ch in glob) {
		when (ch) {
			'*' -> sb.append(".*")
			'?' -> sb.append('.')
			'.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> sb.append('\\').append(ch)
			else -> sb.append(ch)
		}
	}
	sb.append('$')
	return Regex(sb.toString())
}

/// Normalizes CRLF and CR line endings to LF.
internal fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace("\r", "\n")

/// Splits LF-normalized `text` into lines, ignoring a single trailing newline and returning empty for blank-newline text.
internal fun splitNormalizedLines(text: String): List<String> {
	if (text.isEmpty()) return emptyList()
	val stripped = text.trimEnd('\n')
	return if (stripped.isEmpty()) emptyList() else stripped.split('\n')
}

/// Splits `text` into trimmed non-empty lines, optionally skipping lines starting with `ignoreCommentPrefix`.
internal fun String.nonBlankLines(ignoreCommentPrefix: String? = null): List<String> =
	lineSequence().map { it.trim() }.filter { it.isNotEmpty() && (ignoreCommentPrefix == null || !it.startsWith(ignoreCommentPrefix)) }.toList()

/// Reads a UTF-8 file trimmed, or returns `null` if absent, blank, or unreadable.
internal fun readTrimmedOrNull(file: File): String? = file.ifFile()?.let { runCatching { it.readUtf8().trimmedOrNull() }.getOrNull() }

/// Reads up to `maxBytes` of UTF-8 text from `file`, returning `""` on error or when absent.
internal fun readPrefix(file: File, maxBytes: Int): String = runCatching {
	if (!file.isFile) return ""
	FileInputStream(file).use { input ->
		val buf = ByteArray(maxBytes)
		val read = input.read(buf)
		if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
	}
}.getOrDefault("")

/// Reads a UTF-8 classpath resource relative to `owner`, throwing `GradleException` when missing.
internal fun readClasspathResourceText(owner: Class<*>, path: String, missingMessage: String): String = owner.getResourceAsStream(path)?.readUtf8() ?: fail(missingMessage)

/// Reads raw bytes of a classpath resource relative to `owner`, throwing `GradleException` when missing.
internal fun readClasspathResourceBytes(owner: Class<*>, path: String, missingMessage: String): ByteArray =
	(owner.getResourceAsStream(path) ?: owner.classLoader?.getResourceAsStream(path.removePrefix("/")))?.use { it.readBytes() } ?: fail(missingMessage)

/// Parses an ISO-8601 offset timestamp or instant, returning `null` when absent or malformed.
internal fun parseIsoTimestampOrNull(raw: String?): Instant? {
	val text = raw.trimmedOrNull() ?: return null
	return runCatching { OffsetDateTime.parse(text).toInstant() }.recoverCatching { Instant.parse(text) }.getOrNull()
}

/// True for OS/tool noise files (`.DS_Store`, `*.log`) skipped when copying or hashing build definitions.
internal fun File.isNoiseFile(): Boolean = name == ReactorConfig.NOISE_FILE_DS_STORE || name.endsWith(".log")

/// Copies this file to `target` only when `target` is missing or its bytes differ, returning `true` if written.
internal fun File.copyIfChangedTo(target: File): Boolean {
	if (target.isFile && length() == target.length() && readBytes().contentEquals(target.readBytes())) return false
	copyFileTo(target)
	return true
}

/// File-stat-validated cache entry shared by `ReactorBuildState` and `BuildScriptInspector`.
internal data class CachedEntry<T : Any>(val fingerprint: String, val watchedFiles: List<File>, val value: T)

/// Reads basic filesystem attributes for this file, returning `null` when unavailable.
internal fun File.basicAttrsOrNull(): BasicFileAttributes? = runCatching { Files.readAttributes(toPath(), BasicFileAttributes::class.java) }.getOrNull()

/// Walks this file (or its parent if a regular file) upward and returns the first directory matching `predicate`, or `null`.
internal fun File.findAncestorDir(predicate: (File) -> Boolean): File? =
	generateSequence(if (isFile) parentFile else this) { it.parentFile }.firstOrNull(predicate)

/// Stable mtime+size (or child-listing for directories) fingerprint over `files` for instant cache invalidation on disk edits.
internal fun fileStatFingerprint(files: List<File>): String = files.joinToString(";") { file ->
	when {
		file.isFile -> {
			val attrs = file.basicAttrsOrNull()
			val stamp = if (attrs != null) "${attrs.lastModifiedTime().toInstant()}:${attrs.size()}" else "${file.lastModified()}:${file.length()}"
			"${file.path}=$stamp"
		}
		file.isDirectory -> "${file.path}=dir:${file.list()?.sorted()?.joinToString(",").orEmpty()}"
		else -> "${file.path}=-"
	}
}

/// Formats `bytes` as lowercase hexadecimal.
internal fun toHexString(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/// Returns the lowercase SHA-256 hex digest fed by `feed`.
internal inline fun sha256Hex(feed: (java.security.MessageDigest) -> Unit): String =
	toHexString(java.security.MessageDigest.getInstance("SHA-256").also(feed).digest())

/// Returns the lowercase SHA-256 hex digest of UTF-8 `text`.
internal fun sha256Hex(text: String): String = sha256Hex { it.update(text.utf8Bytes()) }

/// Writes UTF-8 `content` to this file, creating parent directories if needed.
internal fun File.writeUtf8(content: String): File = apply { parentFile?.ensureDir(); writeText(content, Charsets.UTF_8) }

/// Writes UTF-8 `content` to this file only when missing or different, returning `true` if written.
internal fun File.writeUtf8IfChanged(content: String): Boolean {
	if (isFile && readUtf8() == content) return false
	writeUtf8(content)
	return true
}

/// Fails with `<label> already exists: <path>` when this file or directory already exists.
internal fun File.requireAbsent(label: String, pathText: String = path) {
	if (exists()) fail("$label already exists: $pathText")
}

internal fun Path.existsNoFollow(): Boolean = Files.exists(this, LinkOption.NOFOLLOW_LINKS)

/// Symlink-safe recursive deletion: unlinks symlinks without descending into symlinked directory targets.
internal fun File.deleteTree(): Boolean {
	val root = toPath()
	if (!root.existsNoFollow()) return false
	if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
		return Files.deleteIfExists(root)
	}
	Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
		override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
			Files.deleteIfExists(file)
			return FileVisitResult.CONTINUE
		}

		override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
			if (exc != null) throw exc
			Files.deleteIfExists(dir)
			return FileVisitResult.CONTINUE
		}
	})
	return !root.existsNoFollow()
}

/// Moves `source` to `target` replacing any existing target, falling back to non-atomic move across filesystems.
internal fun moveFileAtomically(source: Path, target: Path) {
	try {
		Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
	} catch (_: AtomicMoveNotSupportedException) {
		Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
	}
}

/// Writes `bytes` to a sibling temp file and replaces `target` atomically when supported.
internal fun writeFileAtomically(target: File, bytes: ByteArray): File {
	target.parentFile?.ensureDir()
	val tmp = File(target.parentFile, "${target.name}.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
	tmp.writeBytes(bytes)
	moveFileAtomically(tmp.toPath(), target.toPath())
	return target
}

/// Writes UTF-8 `content` atomically to `target`.
internal fun writeFileAtomically(target: File, content: String): File = writeFileAtomically(target, content.utf8Bytes())

/// Returns this file's invariant path relative to `baseDir`, or its canonical path when outside `baseDir`.
internal fun File.invariantRelativePath(baseDir: File): String {
	val canonicalBase = baseDir.canonicalFile
	val canonicalFile = canonicalFile
	return if (canonicalFile.toPath().startsWith(canonicalBase.toPath())) canonicalFile.relativeTo(canonicalBase).unixPath else canonicalFile.unixPath
}

/// Returns the forward-slash relative path from this directory to `target`.
internal fun File.relativeUnixPathTo(target: File): String = canonicalFile.toPath().relativize(target.canonicalFile.toPath()).toString().replace('\\', '/')

/// Thread-safe get-or-compute cache entry stored on `extraProperties`.
@Suppress("UNCHECKED_CAST")
internal fun <T : Any> ExtensionAware.getOrPutExtra(key: String, compute: () -> T): T {
	val extra = extensions.extraProperties
	return synchronized(extra) {
		if (extra.has(key)) extra.get(key) as T
		else compute().also { extra.set(key, it) }
	}
}
