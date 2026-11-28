package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.*
import java.time.format.*

/// Lists active generated views sorted from most recently updated to oldest,
/// printing name, kind, statically-determined state, creation/update timestamps, and absolute path
/// without invoking external Git or Gradle processes.
abstract class ViewListTask : ViewTask() {
	@get:Input @get:Optional abstract val json: Property<Boolean>

	@Option(option = "json", description = "Print machine-readable JSON.")
	fun setJsonOption(value: Boolean) { json.set(value) }

	internal data class ViewEntry(
		val name: String,
		val kind: String,
		val state: String,
		val createdAt: Instant,
		val updatedAt: Instant,
		val path: String,
		val targets: List<String>
	)

	/// Scans the views root using cheap filesystem-only probes and prints active views newest-first.
	@TaskAction
	fun listViews() {
		val root = resolvedViewsRoot()
		val entries = scanViews(root)
		if (json.getOrElse(false)) {
			val payload = entries.map { e ->
				JsonDocument.create()
					.set("name", e.name)
					.set("kind", e.kind)
					.set("state", e.state)
					.set("createdAt", e.createdAt.toString())
					.set("updatedAt", e.updatedAt.toString())
					.set("path", e.path)
					.set("targets", e.targets)
			}
			print(JsonDocument.renderArray(payload))
			return
		}
		if (entries.isEmpty()) {
			println("No generated views under ${root.absolutePath}")
			return
		}
		val zone = ZoneId.systemDefault()
		println("NAME\tKIND\tSTATE\tCREATED\tUPDATED\tPATH")
		entries.forEach { e ->
			val created = DISPLAY_FORMAT.format(e.createdAt.atZone(zone))
			val updated = DISPLAY_FORMAT.format(e.updatedAt.atZone(zone))
			println("${e.name}\t${e.kind}\t${e.state}\t$created\t$updated\t${e.path}")
		}
	}

	companion object {
		private val DISPLAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
		private val TESTSUITE_TAG = Regex("""<testsuite\b[^>]*>""")
		private val FAILURES_ATTR = Regex("""\bfailures\s*=\s*"(\d+)"""")
		private val ERRORS_ATTR = Regex("""\berrors\s*=\s*"(\d+)"""")
		private val SKIPPED_SCAN_DIRS = ReactorConfig.GENERATED_DIRS + setOf(
			ReactorConfig.DIR_GIT, "out", "target", "node_modules"
		)

		internal fun scanViews(viewsRoot: File): List<ViewEntry> {
			val dirs = viewsRoot.listFiles()
				?.filter { it.isDirectory && File(it, ReactorConfig.FILE_VIEW_MANIFEST).isFile }
				.orEmpty()
			return dirs.map { inspectView(it) }
				.sortedWith(compareByDescending<ViewEntry> { it.updatedAt }.thenBy { it.name })
		}

		private fun inspectView(dir: File): ViewEntry {
			val canonical = dir.canonicalFile
			val manifestFile = File(canonical, ReactorConfig.FILE_VIEW_MANIFEST)
			val manifest = ViewManifest.readOrNull(canonical)
			val createdAt = resolveCreatedAt(canonical, manifestFile, manifest)
			if (manifest == null) {
				val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(maxOf(canonical.lastModified(), manifestFile.lastModified())))
				return ViewEntry(
					name = canonical.name,
					kind = "<corrupt>",
					state = "corrupt-manifest",
					createdAt = createdAt,
					updatedAt = updatedAt,
					path = canonical.absolutePath,
					targets = emptyList()
				)
			}

			val states = linkedSetOf<String>()
			var latestMillis = maxOf(canonical.lastModified(), manifestFile.lastModified())

			val conflictFile = File(canonical, ViewEscalationNotifier.FILE_CONFLICT_REPORT)
			if (conflictFile.isFile) {
				states += "merge-conflict"
				latestMillis = maxOf(latestMillis, conflictFile.lastModified())
			}

			var failedTests = 0
			manifest.participants.forEach { p ->
				val participantDir = p.effectiveDir()
				val checkRemoved = manifest.kind == ReactorViewKind.WORKTREE && !p.isCloneAdded() && !p.repo.isDirectory
				if (checkRemoved) {
					states += "reactor-repo-removed"
				}
				if (p.worktree != null && !p.worktree.isDirectory) {
					states += "missing-worktree"
					return@forEach
				}
				if (!participantDir.isDirectory) return@forEach

				val gitDir = resolveGitDir(participantDir)
				if (gitDir != null && gitDir.isDirectory) {
					latestMillis = maxOf(latestMillis, gitMetadataLastModified(gitDir))
					if (File(gitDir, GitRepo.FILE_MERGE_HEAD).exists()) {
						states += "merge-conflict"
					}
					if (File(gitDir, GitRepo.DIR_REBASE_MERGE).exists() || File(gitDir, GitRepo.DIR_REBASE_APPLY).exists()) {
						states += "rebase-in-progress"
					}
					if (manifest.kind == ReactorViewKind.WORKTREE && manifest.branch.isNotBlank()) {
						val headRef = readHeadRef(gitDir)
						if (headRef != null) {
							if (!headRef.startsWith("ref: ")) {
								states += "detached-head"
							} else if (headRef != "ref: refs/heads/${manifest.branch}") {
								states += "branch-drift"
							}
						}
					}
				}

				val (testFailures, testLastMod) = scanTestResults(participantDir)
				failedTests += testFailures
				latestMillis = maxOf(latestMillis, testLastMod)
				latestMillis = maxOf(latestMillis, scanWorkspaceLastModified(participantDir))
			}

			if (failedTests > 0) {
				states += "failing-tests($failedTests)"
			}
			if (manifest.retired.isNotEmpty() || manifest.participants.any { it.isCloneAdded() }) {
				states += "structural-refactor"
			}

			val stateLabel = if (states.isEmpty()) "clean" else states.joinToString(", ")
			val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(latestMillis))
			return ViewEntry(
				name = canonical.name,
				kind = manifest.rawKind.ifEmpty { "?" },
				state = stateLabel,
				createdAt = createdAt,
				updatedAt = updatedAt,
				path = canonical.absolutePath,
				targets = manifest.targets
			)
		}

		private fun resolveCreatedAt(dir: File, manifestFile: File, manifest: ViewManifest?): Instant {
			manifest?.createdAt?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
				runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()?.let { return it }
				runCatching { Instant.parse(raw) }.getOrNull()?.let { return it }
			}
			val attrs = runCatching { Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java) }.getOrNull()
			val creation = attrs?.creationTime()?.toInstant()
			if (creation != null && creation.toEpochMilli() > 0L) return creation
			return Instant.ofEpochMilli(minOf(dir.lastModified(), manifestFile.lastModified()))
		}

		private fun resolveGitDir(worktreeOrRepo: File): File? {
			val dotGit = File(worktreeOrRepo, ReactorConfig.DIR_GIT)
			if (dotGit.isDirectory) return dotGit
			if (!dotGit.isFile) return null
			val line = runCatching { dotGit.useLines { seq -> seq.firstOrNull()?.trim() } }.getOrNull() ?: return null
			if (!line.startsWith("gitdir:")) return null
			val rawPath = line.removePrefix("gitdir:").trim()
			if (rawPath.isEmpty()) return null
			val target = File(rawPath)
			return if (target.isAbsolute) target else File(worktreeOrRepo, rawPath).canonicalFile
		}

		private fun readHeadRef(gitDir: File): String? {
			val head = File(gitDir, ReactorConfig.HEAD)
			if (!head.isFile) return null
			return runCatching { head.useLines { seq -> seq.firstOrNull()?.trim() } }.getOrNull()
		}

		private fun gitMetadataLastModified(gitDir: File): Long {
			var latest = 0L
			listOf(ReactorConfig.HEAD, "index", "logs/${ReactorConfig.HEAD}", GitRepo.FILE_MERGE_HEAD).forEach { rel ->
				val f = File(gitDir, rel)
				if (f.exists()) latest = maxOf(latest, f.lastModified())
			}
			return latest
		}

		private fun scanTestResults(moduleDir: File): Pair<Int, Long> {
			val resultsRoot = File(moduleDir, "build/test-results")
			if (!resultsRoot.isDirectory) return 0 to 0L
			var failed = 0
			var latest = resultsRoot.lastModified()
			resultsRoot.walkTopDown()
				.filter { it.isFile && it.name.startsWith("TEST-") && it.name.endsWith(".xml") }
				.forEach { xml ->
					latest = maxOf(latest, xml.lastModified())
					val prefix = readPrefix(xml, 4096)
					val openingTag = TESTSUITE_TAG.find(prefix)?.value ?: prefix
					val failures = FAILURES_ATTR.find(openingTag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
					val errors = ERRORS_ATTR.find(openingTag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
					failed += failures + errors
				}
			return failed to latest
		}

		private fun scanWorkspaceLastModified(moduleDir: File): Long {
			var latest = moduleDir.lastModified()
			moduleDir.walkTopDown()
				.onEnter { d -> d == moduleDir || d.name !in SKIPPED_SCAN_DIRS }
				.filter { it != moduleDir && it.name != ReactorConfig.NOISE_FILE_DS_STORE }
				.forEach { f -> latest = maxOf(latest, f.lastModified()) }
			return latest
		}

		private fun readPrefix(file: File, maxBytes: Int): String = runCatching {
			FileInputStream(file).use { input ->
				val buf = ByteArray(maxBytes)
				val read = input.read(buf)
				if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
			}
		}.getOrDefault("")

		private fun maxInstant(a: Instant, b: Instant): Instant = if (a.isAfter(b)) a else b
	}
}
