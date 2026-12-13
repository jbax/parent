package org.jbax.view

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
		if (json.isTrue) {
			print(JsonDocument.renderArray(entries.map { e ->
				JsonDocument.create().set("name", e.name).set("kind", e.kind).set("state", e.state)
					.set("createdAt", e.createdAt.toString()).set("updatedAt", e.updatedAt.toString()).set("path", e.path).set("targets", e.targets)
			}))
			return
		}
		if (entries.isEmpty()) { println("No generated views under ${root.absolutePath}"); return }
		val zone = ZoneId.systemDefault()
		println("NAME\tKIND\tSTATE\tCREATED\tUPDATED\tPATH")
		entries.forEach { e -> println("${e.name}\t${e.kind}\t${e.state}\t${DISPLAY_FORMAT.format(e.createdAt.atZone(zone))}\t${DISPLAY_FORMAT.format(e.updatedAt.atZone(zone))}\t${e.path}") }
	}

	companion object {
		private val DISPLAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
		private val TESTSUITE_TAG = Regex("""<testsuite\b[^>]*>""")
		private val FAILURES_ATTR = Regex("""\bfailures\s*=\s*"(\d+)"""")
		private val ERRORS_ATTR = Regex("""\berrors\s*=\s*"(\d+)"""")
		private val SKIPPED_SCAN_DIRS = ReactorConfig.GENERATED_DIRS + setOf(ReactorConfig.DIR_GIT, "out", "target", "node_modules")

		internal fun scanViews(viewsRoot: File): List<ViewEntry> =
			(viewDirs(viewsRoot).map(::inspectView) + WorktreeSessionEngine.sessionDirs(viewsRoot).map(::inspectSession))
				.sortedWith(compareByDescending<ViewEntry> { it.updatedAt }.thenBy { it.name })

		private fun inspectSession(dir: File): ViewEntry {
			val canonical = dir.canonicalFile
			val propsFile = canonical / WorktreeSessionManifest.FILE_SESSION_PROPS
			val manifest = WorktreeSessionManifest.readOrNull(canonical)
			val createdAt = resolveCreatedAt(canonical, propsFile, manifest?.createdAt)
			if (manifest == null) {
				val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(maxOf(canonical.lastModified(), propsFile.lastModified())))
				return ViewEntry(canonical.name, WorktreeSessionManifest.KIND_GIT_SESSION, "corrupt-manifest", createdAt, updatedAt, canonical.absolutePath, emptyList())
			}

			val anomalies = linkedSetOf<String>()
			val verifyStates = linkedSetOf<String>()
			var latestMillis = maxOf(canonical.lastModified(), propsFile.lastModified())

			manifest.slots.forEach { slot ->
				manifest.metaFile(slot.name).ifFile()?.let { latestMillis = maxOf(latestMillis, it.lastModified()) }
				if (slot.merged) { verifyStates += "MERGED"; return@forEach }
				manifest.repos.forEach { repo ->
					val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
					if (!wtDir.isDirectory) { anomalies += "missing-worktree"; return@forEach }
					GitRepo.resolveGitDir(wtDir)?.ifDir()?.let { gitDir ->
						latestMillis = maxOf(latestMillis, gitMetadataLastModified(gitDir))
						val (branch, op) = GitRepo.staticWorktreeState(wtDir)
						if (op == GitRepo.FILE_MERGE_HEAD) anomalies += "merge-conflict"
						if (op == GitRepo.DIR_REBASE_MERGE || op == GitRepo.DIR_REBASE_APPLY) anomalies += "rebase-in-progress"
						if (op == GitRepo.FILE_CHERRY_PICK_HEAD || op == GitRepo.FILE_BISECT_LOG) anomalies += op.lowercase()
						if (readTrimmedOrNull(gitDir / ReactorConfig.HEAD) != null) {
							if (branch == null) anomalies += "detached-head"
							else if (branch != slot.branch) anomalies += "branch-drift"
						}
						val headSha = GitRepo.staticHeadSha(wtDir)
						verifyStates += WorktreeSessionEngine.verificationState(slot, repo.name, headSha, dirty = false)
					} ?: run { anomalies += "missing-worktree" }
				}
			}

			val combined = (anomalies + verifyStates).ifEmpty { listOf("clean") }
			val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(latestMillis))
			return ViewEntry(canonical.name, WorktreeSessionManifest.KIND_GIT_SESSION, combined.csv(), createdAt, updatedAt, canonical.absolutePath, manifest.slots.map { it.name })
		}

		private fun inspectView(dir: File): ViewEntry {
			val canonical = dir.canonicalFile
			val manifestFile = canonical.viewManifestFile
			val manifest = ViewManifest.readOrNull(canonical)
			val createdAt = resolveCreatedAt(canonical, manifestFile, manifest?.createdAt)
			if (manifest == null) {
				val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(maxOf(canonical.lastModified(), manifestFile.lastModified())))
				return ViewEntry(canonical.name, "<corrupt>", "corrupt-manifest", createdAt, updatedAt, canonical.absolutePath, emptyList())
			}

			val states = linkedSetOf<String>()
			var latestMillis = maxOf(canonical.lastModified(), manifestFile.lastModified())

			(canonical / ViewEscalationNotifier.FILE_CONFLICT_REPORT).ifFile()?.let {
				states += "merge-conflict"
				latestMillis = maxOf(latestMillis, it.lastModified())
			}

			var failedTests = 0
			manifest.participants.forEach { p ->
				val participantDir = p.effectiveDir()
				if (manifest.kind == ReactorViewKind.WORKTREE && !p.isCloneAdded() && !p.repo.isDirectory) states += "reactor-repo-removed"
				if (p.worktree != null && !p.worktree.isDirectory) { states += "missing-worktree"; return@forEach }
				if (!participantDir.isDirectory) return@forEach

				GitRepo.resolveGitDir(participantDir)?.ifDir()?.let { gitDir ->
					latestMillis = maxOf(latestMillis, gitMetadataLastModified(gitDir))
					val (branch, op) = GitRepo.staticWorktreeState(participantDir)
					if (op == GitRepo.FILE_MERGE_HEAD) states += "merge-conflict"
					if (op == GitRepo.DIR_REBASE_MERGE || op == GitRepo.DIR_REBASE_APPLY) states += "rebase-in-progress"
					if (manifest.kind == ReactorViewKind.WORKTREE && manifest.branch.isNotBlank() && readTrimmedOrNull(gitDir / ReactorConfig.HEAD) != null) {
						if (branch == null) states += "detached-head"
						else if (branch != manifest.branch) states += "branch-drift"
					}
				}

				val scanDirs = if (p.isMonorepo) manifest.modules.map { (manifest.modulesDir ?: participantDir) / it }.filter { it.isDirectory } else listOf(participantDir)
				scanDirs.forEach { scanDir ->
					val (testFailures, testLastMod) = scanTestResults(scanDir)
					failedTests += testFailures
					latestMillis = maxOf(latestMillis, testLastMod, scanWorkspaceLastModified(scanDir))
				}
			}

			if (failedTests > 0) states += "failing-tests($failedTests)"
			if (manifest.retired.isNotEmpty() || manifest.participants.any { it.isCloneAdded() }) states += "structural-refactor"

			val updatedAt = maxInstant(createdAt, Instant.ofEpochMilli(latestMillis))
			return ViewEntry(canonical.name, manifest.rawKind.ifEmpty { "?" }, if (states.isEmpty()) "clean" else states.csv(), createdAt, updatedAt, canonical.absolutePath, manifest.targets)
		}

		private fun resolveCreatedAt(dir: File, manifestFile: File, createdAtIso: String?): Instant {
			parseIsoTimestampOrNull(createdAtIso)?.let { return it }
			val creation = runCatching { Files.readAttributes(dir.toPath(), BasicFileAttributes::class.java).creationTime().toInstant() }.getOrNull()
			return if (creation != null && creation.toEpochMilli() > 0L) creation else Instant.ofEpochMilli(minOf(dir.lastModified(), manifestFile.lastModified()))
		}

		private fun gitMetadataLastModified(gitDir: File): Long =
			listOf(ReactorConfig.HEAD, "index", "logs/${ReactorConfig.HEAD}", GitRepo.FILE_MERGE_HEAD).map { gitDir / it }.filter { it.exists() }.maxOfOrNull { it.lastModified() } ?: 0L

		private fun scanTestResults(moduleDir: File): Pair<Int, Long> {
			val resultsRoot = (moduleDir / "build/test-results").ifDir() ?: return 0 to 0L
			var failed = 0
			var latest = resultsRoot.lastModified()
			resultsRoot.walkTopDown().filter { it.isFile && it.name.startsWith("TEST-") && it.name.endsWith(".xml") }.forEach { xml ->
				latest = maxOf(latest, xml.lastModified())
				val prefix = readPrefix(xml, 4096)
				val openingTag = TESTSUITE_TAG.find(prefix)?.value ?: prefix
				failed += (FAILURES_ATTR.find(openingTag)?.groupValues?.get(1)?.toIntOrNull() ?: 0) + (ERRORS_ATTR.find(openingTag)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
			}
			return failed to latest
		}

		private fun scanWorkspaceLastModified(moduleDir: File): Long {
			var latest = moduleDir.lastModified()
			moduleDir.walkTopDown().onEnter { d -> d == moduleDir || d.name !in SKIPPED_SCAN_DIRS }
				.filter { it != moduleDir && it.name != ReactorConfig.NOISE_FILE_DS_STORE }
				.forEach { latest = maxOf(latest, it.lastModified()) }
			return latest
		}

		private fun maxInstant(a: Instant, b: Instant): Instant = if (a.isAfter(b)) a else b
	}
}

/// Reports the manifest, live Git branch/dirty/ahead/behind state, and structural topology drift
/// (`addedInClone`, `untrackedInClone`, `retiredInClone`, `removedInReactor`, `addedInReactor`)
/// of a generated view in human-readable or `--json` format.
abstract class ViewStatusTask : TargetViewTask() {
	@get:Input @get:Optional abstract val json: Property<Boolean>

	@Option(option = "json", description = "Print machine-readable JSON.")
	fun setJsonOption(value: Boolean) { json.set(value) }

	private data class ParticipantState(val participant: ViewParticipant, val branch: String, val dirty: Boolean, val ahead: Int, val behind: Int, val removedInReactor: Boolean) {
		fun toJson(): JsonDocument = JsonDocument.create()
			.set(FIELD_NAME, participant.name)
			.set(FIELD_KIND, participant.kind)
			.set(FIELD_BRANCH, branch)
			.set("dirty", dirty)
			.set("ahead", ahead)
			.set("behind", behind)
			.setIfNotNull(FIELD_ORIGIN, participant.origin)
			.apply { if (removedInReactor) set("removedInReactor", true) }
			.setIfNotNull(FIELD_ROLE, participant.role)
			.setIfNotNull(FIELD_TAG, participant.tag)

		fun summaryLine(): String =
			"Participant: ${participant.name} [${participant.kind}${participant.role?.let { ", $it" }.orEmpty()}${participant.origin?.let { ", $it" }.orEmpty()}]${if (removedInReactor) " [REMOVED-IN-REACTOR]" else ""} ${participant.tag?.let { "tag=$it " }.orEmpty()}$branch dirty=$dirty ahead=$ahead behind=$behind"
	}

	/// Inspects the target view or pure Git session manifest and live Git states, then prints the summary.
	@TaskAction
	fun status() {
		val root = resolvedViewsRoot()
		resolveSessionContext(root, "viewStatus", inferSlotFromCwd = true)?.let { ctx ->
			printSessionStatus(ctx.sessionDir, batch.text ?: ctx.inferredSlot)
			return
		}
		if (view.text == null && currentView(explicitCallerDir() ?: taskProjectDir) == null) {
			ViewListTask.scanViews(root).firstOrNull()?.takeIf { it.kind == WorktreeSessionManifest.KIND_GIT_SESSION }?.let { newest ->
				printSessionStatus(File(newest.path), null)
				return
			}
		}
		val viewDir = resolveTargetView(root, "viewStatus", "--view=<name|path> [--json]", "Views", setOf(ReactorViewKind.SHARED, ReactorViewKind.WORKTREE, ReactorViewKind.RELEASE_TAG), fallbackToLatest = true)
		if (!viewDir.isDirectory) fail("View does not exist: ${viewDir.absolutePath}")
		val props = readPropertiesFile(viewDir.viewPropsFile)
		val manifest = ViewManifest.readOrNull(viewDir)
		val topology = manifest?.takeIf { it.kind == ReactorViewKind.WORKTREE || it.kind == ReactorViewKind.SHARED }?.let { inspectTopology(viewDir, it, taskConfig.ignoredDirs()) }
		val states = manifest?.participants.orEmpty().map { p ->
			val git = GitRepo(p.effectiveDir())
			val hasGit = git.isGitRepo()
			val removedInReactor = !p.isCloneAdded() && !p.repo.isDirectory
			val trackBase = hasGit && !p.isCloneAdded() && !removedInReactor
			ParticipantState(p, if (hasGit) git.abbrevRef() else "<missing>", hasGit && !git.isClean(), if (trackBase) git.commitCount("${p.base}..${ReactorConfig.HEAD}") else 0, if (trackBase) git.commitCount("${ReactorConfig.HEAD}..${p.base}") else 0, removedInReactor)
		}
		val viewName = manifest?.view?.ifEmpty { null } ?: props[ReactorConfig.KEY_VIEW] ?: viewDir.name
		val viewKind = manifest?.rawKind?.ifEmpty { null } ?: props[ReactorConfig.KEY_VIEW_KIND] ?: ReactorViewKind.SHARED.id
		if (json.isTrue) {
			print(JsonDocument.create()
				.set(FIELD_VIEW, viewName)
				.set("directory", viewDir.absolutePath)
				.set(FIELD_KIND, viewKind)
				.set(FIELD_MODE, manifest?.mode)
				.set(FIELD_TAG, manifest?.tag)
				.set(FIELD_TARGETS, manifest?.targets)
				.set(FIELD_MODULES, manifest?.modules)
				.set(FIELD_PLAN_HASH, manifest?.planHash)
				.set(FIELD_BRANCH, manifest?.branch?.ifEmpty { null })
				.set(FIELD_PARTICIPANTS, states.map(ParticipantState::toJson))
				.set("addedInClone", topology?.cloneAddedParticipants.orEmpty().names())
				.set("untrackedInClone", topology?.untrackedCloneModules.orEmpty().names())
				.set("retiredInClone", topology?.retiredModules.orEmpty())
				.set("removedInReactor", topology?.removedInReactor.orEmpty().names())
				.set("addedInReactor", topology?.addedInReactor.orEmpty().names())
				.render())
			return
		}
		println("View:        $viewName")
		println("Directory:   ${viewDir.absolutePath}")
		println("Kind:        $viewKind")
		println("Mode:        ${manifest?.mode}")
		manifest?.tag?.let { println("Tag:         $it") }
		println("Plan hash:   ${manifest?.planHash ?: "unknown"}")
		states.forEach { println(it.summaryLine()) }
		if (topology != null) {
			if (topology.retiredModules.isNotEmpty()) println("Retired:     ${topology.retiredModules.csv()}")
			if (topology.untrackedCloneModules.isNotEmpty()) println("Untracked:   ${topology.untrackedCloneModules.namesCsv()}")
			if (topology.removedInReactor.isNotEmpty()) println("Removed:     ${topology.removedInReactor.namesCsv()} (deleted in reactor)")
			if (topology.addedInReactor.isNotEmpty()) println("New deps:    ${topology.addedInReactor.namesCsv()} (available in reactor)")
		}
	}

	private fun printSessionStatus(sessionDir: File, slotFilter: String?) {
		val manifest = WorktreeSessionManifest.read(sessionDir)
		val selectedSlots = if (slotFilter != null) listOf(manifest.slot(slotFilter)) else manifest.slots
		val slotDocs = mutableListOf<JsonDocument>()
		val summaryLines = mutableListOf<String>()

		selectedSlots.forEach { slot ->
			val repoDocs = mutableListOf<JsonDocument>()
			manifest.repos.forEach { repo ->
				val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
				val git = GitRepo(wtDir)
				val hasGit = !slot.merged && git.isGitRepo()
				val branch = if (slot.merged) slot.branch else if (hasGit) git.abbrevRef() else "<missing>"
				val dirty = hasGit && !git.isClean()
				val headSha = if (hasGit) git.headSha() else null
				val ahead = if (hasGit) git.commitCount("${repo.baseBranch}..${ReactorConfig.HEAD}") else 0
				val behind = if (hasGit) git.commitCount("${ReactorConfig.HEAD}..${repo.baseBranch}") else 0
				val verifyStatus = WorktreeSessionEngine.verificationState(slot, repo.name, headSha, dirty)
				repoDocs += JsonDocument.create()
					.set("repo", repo.name)
					.set("baseBranch", repo.baseBranch)
					.set("branch", branch)
					.set("status", verifyStatus)
					.set("dirty", dirty)
					.set("ahead", ahead)
					.set("behind", behind)
					.set("path", wtDir.absolutePath)
					.setIfNotNull("headCommit", headSha)
					.setIfNotNull("verifiedCommit", slot.verifiedCommits[repo.name])
				val label = if (manifest.multiRepo) "${slot.name}/${repo.name}" else slot.name
				summaryLines += "Slot: $label [$verifyStatus] $branch dirty=$dirty ahead=$ahead behind=$behind path=${wtDir.absolutePath}"
			}
			slotDocs += JsonDocument.create()
				.set("name", slot.name)
				.set("branch", slot.branch)
				.set("merged", slot.merged)
				.set("path", slot.path.absolutePath)
				.set("repos", repoDocs)
		}

		if (json.isTrue) {
			print(
				JsonDocument.create()
					.set("session", manifest.session)
					.set("directory", sessionDir.absolutePath)
					.set(FIELD_KIND, WorktreeSessionManifest.KIND_GIT_SESSION)
					.set("targetDir", manifest.targetDir.absolutePath)
					.set("multiRepo", manifest.multiRepo)
					.setIfNotNull("subpath", manifest.subpath.ifEmpty { null })
					.set("repos", manifest.repos.map { it.name })
					.set("slots", slotDocs)
					.render()
			)
			return
		}
		println("Session:     ${manifest.session}")
		println("Directory:   ${sessionDir.absolutePath}")
		println("Kind:        ${WorktreeSessionManifest.KIND_GIT_SESSION}")
		println("Target:      ${manifest.targetDir.absolutePath}")
		if (manifest.subpath.isNotEmpty()) println("Subpath:     ${manifest.subpath}")
		println("Repos:       ${manifest.repos.map { "${it.name}@${it.baseBranch}" }.csv()}")
		summaryLines.forEach(::println)
	}
}
