package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.time.*
import java.time.format.*

/// Atomically merges a worktree clone back into reactor base branches with zero-mutation
/// pre-flight conflict checks, whole-reactor dangling dependency verification for retired modules,
/// standalone repo promotion for `viewAddModule`, `.retired/` archival (`--allow-retire` / `--purge-retired`),
/// optional `--auto-sync` recovery, full local rollback on mid-merge failure, and conflict notifications.
abstract class ViewMergeTask : TargetViewTask() {
	@get:Input @get:Optional abstract val push: Property<Boolean>
	@get:Input @get:Optional abstract val keep: Property<Boolean>
	@get:Input @get:Optional abstract val dryRun: Property<Boolean>
	@get:Input @get:Optional abstract val verify: Property<Boolean>
	@get:Input @get:Optional abstract val dumpOver: Property<Boolean>
	@get:Input @get:Optional abstract val diffTool: Property<Boolean>
	@get:Input @get:Optional abstract val autoSync: Property<Boolean>
	@get:Input @get:Optional abstract val allowRetire: Property<Boolean>
	@get:Input @get:Optional abstract val purgeRetired: Property<Boolean>
	@get:Input @get:Optional abstract val verifyCmd: Property<String>
	@get:Input @get:Optional abstract val preMergeCmd: Property<String>

	@Option(option = "push", description = "Push merged base branches.")
	fun setPushOption(value: Boolean) { push.set(value) }
	@Option(option = "keep", description = "Keep the clone after merging.")
	fun setKeepOption(value: Boolean) { keep.set(value) }
	@Option(option = "merge-dry-run", description = "Show what would be merged.")
	fun setDryRunOption(value: Boolean) { dryRun.set(value) }
	@Option(option = "verify", description = "Require a synced clone and run its tests.")
	fun setVerifyOption(value: Boolean) { verify.set(value) }
	@Option(option = "dump-over", description = "Copy clone changes into the reactor uncommitted instead of merging.")
	fun setDumpOverOption(value: Boolean) { dumpOver.set(value) }
	@Option(option = "diff", description = "Open a visual diff for conflicted files.")
	fun setDiffOption(value: Boolean) { diffTool.set(value) }
	@Option(option = "auto-sync", description = "Automatically rebase behind clones onto base before merging.")
	fun setAutoSyncOption(value: Boolean) { autoSync.set(value) }
	@Option(option = "allow-retire", description = "Permit retiring reactor repositories explicitly removed via viewRetireModule.")
	fun setAllowRetireOption(value: Boolean) { allowRetire.set(value) }
	@Option(option = "purge-retired", description = "Delete retired reactor repositories instead of archiving them under .retired/.")
	fun setPurgeRetiredOption(value: Boolean) { purgeRetired.set(value) }
	@Option(option = "verify-cmd", description = "Optional opt-in shell command executed when --verify runs.")
	fun setVerifyCmdOption(value: String) { verifyCmd.set(value) }
	@Option(option = "pre-merge-cmd", description = "Optional opt-in shell command executed inside the merge transaction before commit.")
	fun setPreMergeCmdOption(value: String) { preMergeCmd.set(value) }

	/// Validates topology, branch uniformity, and structural pre-flight checks, then merges, promotes, and archives atomically.
	@TaskAction
	fun mergeView() {
		val root = resolvedViewsRoot()
		resolveSessionContext(root, "viewMerge")?.let { ctx ->
			withMergeLock(root) {
				WorktreeSessionEngine.mergeSession(
					sessionDir = ctx.sessionDir,
					slotName = batch.text,
					keep = keep.isTrue,
					dryRun = dryRun.isTrue,
					verifyBeforeMerge = verify.isTrue,
					push = push.isTrue,
					verifyCmdOverride = verifyCmd.text,
					preMergeCmdOverride = preMergeCmd.text,
					logger = logger
				)
			}
			return
		}
		withLockedWorktreeView("viewMerge", "[--view=<name|path>] [--merge-dry-run] [--verify] [--auto-sync] [--allow-retire] [--push] [--keep]") { _, target, manifest ->
			val isDumpOver = dumpOver.isTrue
			val topology = inspectTopology(target, manifest, taskConfig.ignoredDirs())
			if (topology.removedInReactor.isNotEmpty()) failOnRemovedReactorRepos(target, manifest, topology.removedInReactor)

			validateWorktreeTree(target, manifest, requireClean = !isDumpOver, dirtyHint = "; commit/stash changes or use --dump-over")

			val all = manifest.orderedParticipants()
			if (isDumpOver) { dumpChanges(all.filterNot { it.isCloneAdded() }); return@withLockedWorktreeView }

			val cloneAdded = all.filter { it.isCloneAdded() }
			val retiredParticipants = manifest.retiredParticipants
			validateStructuralPreFlight(manifest, cloneAdded, retiredParticipants, all)

			val modified = collectModifiedParticipants(manifest, all)
			if (modified.isEmpty() && cloneAdded.isEmpty() && retiredParticipants.isEmpty()) {
				logger.lifecycle("Nothing to merge from {}", target)
				ViewEscalationNotifier.clearConflictReport(target)
				if (!keep.isTrue && !dryRun.isTrue) destroyView(target, root)
				return@withLockedWorktreeView
			}

			val useAutoSync = autoSync.isTrue
			syncOrVerifyUpToDate(target, manifest, modified, useAutoSync)

			if (dryRun.isTrue) {
				modified.forEach { logger.lifecycle("would merge {} ({} <- {})", it.name, it.base, manifest.branch) }
				cloneAdded.forEach { logger.lifecycle("would promote new module {} -> {} [{}]", it.name, it.repo.path, it.base) }
				retiredParticipants.forEach { logger.lifecycle("would retire module {} ({})", it.name, it.repo.path) }
				return@withLockedWorktreeView
			}

			if (!diffTool.isTrue) simulateMergePreFlight(target, manifest, modified, useAutoSync)
			if (verify.isTrue) verifyCloneTests(target)

			val archivedRepos = executeAtomicMerge(target, manifest, modified, cloneAdded, retiredParticipants, useAutoSync)
			if (purgeRetired.isTrue) {
				archivedRepos.forEach { (_, archived) ->
					archived.deleteRecursively()
					archived.parentFile?.takeIf { it.name == DIR_RETIRED && it.list()?.isEmpty() == true }?.delete()
				}
			}
			if (push.isTrue) pushMergedBranches(target, manifest, modified, useAutoSync)

			ViewEscalationNotifier.clearConflictReport(target)
			if (!keep.isTrue) destroyView(target, root, force = cloneAdded.isNotEmpty())
			logger.lifecycle("merged {} module(s), promoted {} new module(s), retired {} module(s)", modified.size, cloneAdded.size, retiredParticipants.size)
		}
	}

	private fun collectModifiedParticipants(manifest: ViewManifest, all: List<ViewParticipant>): List<ViewParticipant> = all.filter { p ->
		if (p.isCloneAdded()) return@filter false
		if (p.worktreeGit().commitCount("${p.base}..${manifest.branch}") == 0) { logger.lifecycle("skip {} (no commits)", p.name); return@filter false }
		p.requireReadyBaseRepo()
		true
	}

	private fun syncOrVerifyUpToDate(target: File, manifest: ViewManifest, modified: List<ViewParticipant>, useAutoSync: Boolean) {
		if (useAutoSync) autoRebaseBehind(target, manifest, modified)
		else if (verify.isTrue) modified.forEach { p -> if (!p.worktreeGit().isAncestor(p.base, manifest.branch)) fail("${p.name} clone is behind ${p.base}; run viewSync first or pass --auto-sync") }
	}

	/// Zero-mutation pre-flight merge simulation across ALL modified repos so a conflict never half-merges the reactor.
	private fun simulateMergePreFlight(target: File, manifest: ViewManifest, modified: List<ViewParticipant>, useAutoSync: Boolean) {
		val simulatedConflicts = modified.mapNotNull { p ->
			val files = p.repoGit().simulateMerge(p.base, manifest.branch) ?: return@mapNotNull null
			p.conflictDetail(manifest.branch, files, "3-way merge conflict detected before mutating reactor repos")
		}
		if (simulatedConflicts.isEmpty()) return
		val modules = simulatedConflicts.map { it.module }.csv()
		escalate(manifest, target, "viewMerge", simulatedConflicts, recoverySteps(manifest, target, simulatedConflicts), "Atomic merge pre-flight blocked: Conflict in $modules (0 reactor repos mutated).", "Conflict in $modules; zero reactor repos were mutated.", atomicRollback = true, autoSyncAttempted = useAutoSync)
	}

	private fun verifyCloneTests(target: File) {
		logger.lifecycle("running clone verification")
		runCommandOrFail(target, listOf(wrapperFile(target).path, "--console=plain", "test")) { _, out -> "Clone verification failed:\n$out" }
	}

	/// Atomic merge + structural promotion/retirement with full rollback on any failure.
	private fun executeAtomicMerge(target: File, manifest: ViewManifest, modified: List<ViewParticipant>, cloneAdded: List<ViewParticipant>, retiredParticipants: List<ViewParticipant>, useAutoSync: Boolean): List<Pair<File, File>> {
		val preMergeHeads = modified.associateWith { it.repoGit().requireHeadSha() }
		val merged = mutableListOf<ViewParticipant>()
		val promotedRepos = mutableListOf<File>()
		val archivedRepos = mutableListOf<Pair<File, File>>()
		try {
			modified.forEach { p ->
				logger.lifecycle("merging {} into {}", p.name, p.base)
				val repoGit = p.repoGit()
				try {
					repoGit.run("merge", "--no-ff", "-m", "merge view ${manifest.view} into ${p.base}", manifest.branch)
					merged += p
				} catch (e: GradleException) {
					val files = repoGit.conflictedFiles()
					if (diffTool.isTrue) ExternalDiff.openConflicts(p.repo, logger)
					repoGit.abortMerge()
					val rolledBack = rollbackAll(merged, preMergeHeads, promotedRepos, archivedRepos)
					val detail = p.conflictDetail(manifest.branch, files, e.message.orEmpty())
					escalate(manifest, target, "viewMerge", listOf(detail), recoverySteps(manifest, target, listOf(detail)), "Conflict in ${p.name}; atomically rolled back: ${rolledBack.ifEmpty { listOf("none") }.csv()}.", "Conflict in ${p.name}; rolled back already merged repos: $rolledBack", atomicRollback = true, autoSyncAttempted = useAutoSync, rolledBackModules = rolledBack, includeRecoverySteps = false, trailingDetail = e.message)
				}
			}
			cloneAdded.forEach { p ->
				promoteCloneModule(p, manifest.branch)
				promotedRepos += p.repo
				logger.lifecycle("promoted new module {} into {} [{}]", p.name, p.repo.path, p.base)
			}
			val stamp = LocalDateTime.now().format(ARCHIVE_STAMP_FORMAT)
			val archiveRoot = manifest.resolvedReactorModulesDir()?.let { it / DIR_RETIRED }
			retiredParticipants.forEach { p ->
				if (p.repo.isDirectory) {
					GitRepo(p.repo).pruneWorktrees()
					val dest = (archiveRoot ?: p.repo.parentFile) / "${p.name}-$stamp"
					dest.parentFile.ensureDir()
					moveFileAtomically(p.repo.toPath(), dest.toPath())
					archivedRepos += p.repo to dest
					logger.lifecycle("archived retired module {} -> {}", p.name, dest.path)
				}
			}
		} catch (e: Exception) {
			if (promotedRepos.isNotEmpty() || archivedRepos.isNotEmpty()) rollbackAll(merged, preMergeHeads, promotedRepos, archivedRepos)
			throw e
		}
		return archivedRepos
	}

	private fun pushMergedBranches(target: File, manifest: ViewManifest, modified: List<ViewParticipant>, useAutoSync: Boolean) {
		val pushed = mutableListOf<String>()
		modified.forEach { p ->
			try {
				p.repoGit().run("push", "origin", p.base)
				pushed += p.name
			} catch (e: GradleException) {
				val detail = p.conflictDetail(manifest.branch, emptyList(), e.message.orEmpty())
				val unpushed = modified.names().filterNot { it in pushed }
				escalate(
					manifest, target, "viewMergePush", listOf(detail),
					recoverySteps = listOf(
						"Already pushed: ${pushed.ifEmpty { listOf("none") }.csv()}; remaining unpushed: ${unpushed.csv()}",
						"git -C ${p.repo.path} fetch origin ${p.base}",
						"git -C ${p.repo.path} rebase origin/${p.base}",
						"git -C ${p.repo.path} push origin ${p.base}",
						"./gradlew viewDestroy --view=${manifest.view} --force"
					),
					summary = "Push failed in ${p.name}; already pushed: $pushed; unpushed: $unpushed.",
					headline = "Push failed in ${p.name}",
					autoSyncAttempted = useAutoSync, pushedModules = pushed, includeRecoverySteps = false, trailingDetail = e.message
				)
			}
		}
	}

	private fun validateStructuralPreFlight(manifest: ViewManifest, cloneAdded: List<ViewParticipant>, retiredParticipants: List<ViewParticipant>, activeParticipants: List<ViewParticipant>) {
		cloneAdded.forEach { p ->
			if (p.repo.exists()) fail("Cannot promote new module '${p.name}': target reactor directory already exists at ${p.repo.path}")
			if (p.worktreeGit().headSha() == null) fail("Cannot promote new module '${p.name}': create at least one commit in ${p.worktree?.path} before running viewMerge")
		}
		if (retiredParticipants.isEmpty()) return
		if (!allowRetire.isTrue) fail("View '${manifest.view}' retires reactor module(s): ${retiredParticipants.namesCsv()}.\nRe-run with --allow-retire to archive them atomically during viewMerge.")
		retiredParticipants.forEach { p ->
			if (!p.repo.isDirectory) fail("Cannot retire '${p.name}': reactor repository no longer exists at ${p.repo.path}")
			p.requireReadyBaseRepo()
		}

		val reactorRoot = manifest.resolvedReactorModulesDir()?.ifDir() ?: return
		val retiredNames = manifest.retired.toSet()
		val activeByName = activeParticipants.filter { it.kind != ViewParticipant.KIND_PRIVATE_TESTS }.associateBy { it.name }
		val remainingDirs = discoverReactorModules(reactorRoot, taskConfig.ignoredDirs()).filterNot { it.name in retiredNames }.map { activeByName[it.name]?.worktree ?: it } + cloneAdded.mapNotNull { it.worktree }
		val dangling = remainingDirs.flatMap { dir -> dir.declaredProjectDependencies().filter { it in retiredNames }.map { ":${dir.name} -> :$it" } }.distinct().sorted()
		if (dangling.isNotEmpty()) fail("Refusing to retire ${retiredNames.csv()}: remaining reactor module(s) still declare project dependencies on retired modules:\n" + dangling.joinToString("\n") { " - $it" })
	}

	private fun promoteCloneModule(p: ViewParticipant, cloneBranch: String) {
		val worktree = p.worktree ?: fail("Missing worktree for clone-added module ${p.name}")
		val parent = (p.repo.parentFile ?: fail("Invalid target repo path: ${p.repo}")).ensureDir()
		GitRepo(parent).run("clone", "--no-hardlinks", "--branch", cloneBranch, worktree.absolutePath, p.repo.absolutePath)
		val promotedGit = GitRepo(p.repo)
		if (cloneBranch != p.base) promotedGit.run("branch", "-m", cloneBranch, p.base)
		promotedGit.runOrNull("remote", "remove", "origin")
	}

	private fun failOnRemovedReactorRepos(target: File, manifest: ViewManifest, removed: List<ViewParticipant>): Nothing {
		val inspected = removed.map { p -> val (state, archive) = inspectRemovedRepo(manifest, p); Triple(p, state, archive) }
		val names = removed.namesCsv()
		escalateRemovedRepos(manifest, target, "viewMerge", inspected, "Merge blocked: reactor repo(s) removed externally ($names); 0 reactor repos mutated.", "Merge blocked: reactor repo(s) removed externally ($names); zero reactor repos were mutated.", atomicRollback = true, autoSyncAttempted = autoSync.isTrue)
	}

	private fun autoRebaseBehind(target: File, manifest: ViewManifest, modified: List<ViewParticipant>) {
		val behind = modified.filter { !it.worktreeGit().isAncestor(it.base, manifest.branch) }
		if (behind.isEmpty()) return
		val preRebaseHeads = behind.associateWith { it.worktreeGit().requireHeadSha() }
		val rebased = mutableListOf<ViewParticipant>()
		behind.forEach { p ->
			val wtGit = p.worktreeGit()
			try {
				logger.lifecycle("auto-sync rebasing {} onto {}", p.name, p.base)
				wtGit.run("rebase", p.base)
				rebased += p
			} catch (e: GradleException) {
				val files = wtGit.conflictedFiles()
				wtGit.abortRebase()
				rebased.reversed().forEach { done -> done.worktreeGit().resetHard(preRebaseHeads.getValue(done)) }
				val detail = p.conflictDetail(manifest.branch, files, "Auto-sync rebase conflict: ${e.message.orEmpty()}")
				val rolledBack = rebased.names()
				escalate(manifest, target, "viewMergeAutoSync", listOf(detail), recoverySteps(manifest, target, listOf(detail)), "Auto-sync rebase conflict in ${p.name}; clone rolled back to clean pre-sync state.", "Auto-sync conflict in ${p.name}; rolled back auto-rebased worktrees: $rolledBack", atomicRollback = true, autoSyncAttempted = true, rolledBackModules = rolledBack, includeRecoverySteps = false, trailingDetail = e.message)
			}
		}
	}

	private fun rollbackAll(merged: List<ViewParticipant>, preMergeHeads: Map<ViewParticipant, String>, promotedRepos: List<File>, archivedRepos: List<Pair<File, File>>): List<String> {
		archivedRepos.reversed().forEach { (original, archived) -> if (archived.exists() && !original.exists()) runCatching { moveFileAtomically(archived.toPath(), original.toPath()) } }
		promotedRepos.reversed().forEach { repo -> runCatching { repo.deleteRecursively() } }
		return merged.reversed().map { done -> done.repoGit().resetHard(preMergeHeads.getValue(done)); done.name }
	}

	private fun recoverySteps(manifest: ViewManifest, viewDir: File, conflicts: List<ConflictModuleDetail>): List<String> = buildList {
		add("1. Inspect conflict report: ${(viewDir / ViewEscalationNotifier.FILE_CONFLICT_REPORT).absolutePath}")
		conflicts.forEach { c ->
			val fileHint = if (c.conflictingFiles.isEmpty()) "conflicting files" else c.conflictingFiles.csv()
			add("2. In ${c.worktree}, run: git -C ${c.worktree} merge ${c.base} (resolve: $fileHint), then git add + git commit")
		}
		add("3. Verify inside clone: ${wrapperFile(viewDir).path} test")
		add("4. Re-run atomic merge: ./gradlew viewMerge --view=${manifest.view}")
	}

	private fun dumpChanges(all: List<ViewParticipant>) {
		val changes = all.mapNotNull { p ->
			val (changed, untracked) = p.worktreeGit().changedAndUntrackedFiles(p.base)
			(changed + untracked).takeIf { it.isNotEmpty() }?.let { p to it }
		}
		changes.forEach { (p, _) -> p.requireReadyBaseRepo() }
		changes.forEach { (p, paths) ->
			val worktree = p.worktree!!
			paths.forEach { path ->
				val from = worktree / path
				val to = p.repo / path
				if (from.exists()) from.copyFileTo(to) else to.delete()
			}
			logger.lifecycle("dumped {} changes into {} (uncommitted)", p.name, p.repo)
		}
	}

	companion object {
		private val ARCHIVE_STAMP_FORMAT = DateTimeFormatter.ofPattern("yyMMddHHmmss")
	}
}
