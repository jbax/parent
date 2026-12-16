package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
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
			print(toJson(entries))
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
			val createdAt = GitWorktreeOps.resolveCreatedAt(canonical, propsFile, manifest?.createdAt)
			if (manifest == null) {
				val updatedAt = GitWorktreeOps.maxInstant(createdAt, Instant.ofEpochMilli(maxOf(canonical.lastModified(), propsFile.lastModified())))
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
						latestMillis = maxOf(latestMillis, GitWorktreeOps.gitMetadataLastModified(gitDir))
						GitWorktreeOps.collectStaticGitStates(wtDir, gitDir, slot.branch, includeOtherOps = true, anomalies)
						val headSha = GitRepo.staticHeadSha(wtDir)
						verifyStates += WorktreeSessionEngine.verificationState(slot, repo.name, headSha, dirty = false)
					} ?: run { anomalies += "missing-worktree" }
				}
			}

			val combined = (anomalies + verifyStates).ifEmpty { listOf("clean") }
			val updatedAt = GitWorktreeOps.maxInstant(createdAt, Instant.ofEpochMilli(latestMillis))
			return ViewEntry(canonical.name, WorktreeSessionManifest.KIND_GIT_SESSION, combined.csv(), createdAt, updatedAt, canonical.absolutePath, manifest.slots.map { it.name })
		}

		private fun inspectView(dir: File): ViewEntry {
			val canonical = dir.canonicalFile
			val manifestFile = canonical.viewManifestFile
			val manifest = ViewManifest.readOrNull(canonical)
			val createdAt = GitWorktreeOps.resolveCreatedAt(canonical, manifestFile, manifest?.createdAt)
			if (manifest == null) {
				val updatedAt = GitWorktreeOps.maxInstant(createdAt, Instant.ofEpochMilli(maxOf(canonical.lastModified(), manifestFile.lastModified())))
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
					latestMillis = maxOf(latestMillis, GitWorktreeOps.gitMetadataLastModified(gitDir))
					val expectedBranch = manifest.branch.takeIf { manifest.kind == ReactorViewKind.WORKTREE && it.isNotBlank() }
					GitWorktreeOps.collectStaticGitStates(participantDir, gitDir, expectedBranch, includeOtherOps = false, states)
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

			val updatedAt = GitWorktreeOps.maxInstant(createdAt, Instant.ofEpochMilli(latestMillis))
			return ViewEntry(canonical.name, manifest.rawKind.ifEmpty { "?" }, if (states.isEmpty()) "clean" else states.csv(), createdAt, updatedAt, canonical.absolutePath, manifest.targets)
		}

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
		fun toStatusMap(): Map<String, Any?> = linkedMapOf(
			"name" to participant.name,
			"kind" to participant.kind,
			"branch" to branch,
			"dirty" to dirty,
			"ahead" to ahead,
			"behind" to behind,
			"origin" to participant.origin,
			"removedInReactor" to if (removedInReactor) true else null,
			"role" to participant.role,
			"tag" to participant.tag
		)

		fun summaryLine(): String =
			"Participant: ${participant.name} [${participant.kind}${participant.role?.let { ", $it" }.orEmpty()}${participant.origin?.let { ", $it" }.orEmpty()}]${if (removedInReactor) " [REMOVED-IN-REACTOR]" else ""} ${participant.tag?.let { "tag=$it " }.orEmpty()}$branch dirty=$dirty ahead=$ahead behind=$behind"
	}

	/// Inspects the target view or pure Git session manifest and live Git states, then prints the summary.
	@TaskAction
	fun status() {
		val root = resolvedViewsRoot()
		val resolved = resolveViewOrSession(
			root = root,
			taskName = "viewStatus",
			argsUsage = "--view=<name|path> [--json]",
			availableLabel = "Views",
			kinds = setOf(ReactorViewKind.SHARED, ReactorViewKind.WORKTREE, ReactorViewKind.RELEASE_TAG),
			inferSlotFromCwd = true,
			fallbackToLatest = true
		)
		when (resolved) {
			is ResolvedViewTarget.Session -> {
				printSessionStatus(resolved.context.sessionDir, batch.text ?: resolved.context.inferredSlot)
				return
			}
			is ResolvedViewTarget.ReactorView -> printReactorViewStatus(resolved.dir)
		}
	}

	private fun printReactorViewStatus(viewDir: File) {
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
			print(toJson(linkedMapOf(
				"view" to viewName,
				"directory" to viewDir.absolutePath,
				"kind" to viewKind,
				"mode" to manifest?.mode,
				"tag" to manifest?.tag,
				"targets" to manifest?.targets,
				"modules" to manifest?.modules,
				"planHash" to manifest?.planHash,
				"branch" to manifest?.branch?.ifEmpty { null },
				"participants" to states.map(ParticipantState::toStatusMap),
				"addedInClone" to topology?.cloneAddedParticipants.orEmpty().names(),
				"untrackedInClone" to topology?.untrackedCloneModules.orEmpty().names(),
				"retiredInClone" to topology?.retiredModules.orEmpty(),
				"removedInReactor" to topology?.removedInReactor.orEmpty().names(),
				"addedInReactor" to topology?.addedInReactor.orEmpty().names()
			)))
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
		val slotDocs = mutableListOf<Map<String, Any?>>()
		val summaryLines = mutableListOf<String>()

		selectedSlots.forEach { slot ->
			val repoDocs = mutableListOf<Map<String, Any?>>()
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
				repoDocs += linkedMapOf(
					"repo" to repo.name,
					"baseBranch" to repo.baseBranch,
					"branch" to branch,
					"status" to verifyStatus,
					"dirty" to dirty,
					"ahead" to ahead,
					"behind" to behind,
					"path" to wtDir.absolutePath,
					"headCommit" to headSha,
					"verifiedCommit" to slot.verifiedCommits[repo.name]
				)
				val label = if (manifest.multiRepo) "${slot.name}/${repo.name}" else slot.name
				summaryLines += "Slot: $label [$verifyStatus] $branch dirty=$dirty ahead=$ahead behind=$behind path=${wtDir.absolutePath}"
			}
			slotDocs += linkedMapOf(
				"name" to slot.name,
				"branch" to slot.branch,
				"merged" to slot.merged,
				"path" to slot.path.absolutePath,
				"repos" to repoDocs
			)
		}

		if (json.isTrue) {
			print(toJson(linkedMapOf(
				"session" to manifest.session,
				"directory" to sessionDir.absolutePath,
				"kind" to WorktreeSessionManifest.KIND_GIT_SESSION,
				"targetDir" to manifest.targetDir.absolutePath,
				"multiRepo" to manifest.multiRepo,
				"subpath" to manifest.subpath.ifEmpty { null },
				"repos" to manifest.repos.map { it.name },
				"slots" to slotDocs
			)))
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
