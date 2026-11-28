package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.nio.file.*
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

	/// Validates topology, branch uniformity, and structural pre-flight checks, then merges, promotes, and archives atomically.
	@TaskAction
	fun mergeView() {
		val root = resolvedViewsRoot()
		val target = resolveWorktreeView(root, "viewMerge", "[--view=<name|path>] [--merge-dry-run] [--verify] [--auto-sync] [--allow-retire] [--push] [--keep]")
		withMergeLock(root) {
			val manifest = ViewManifest.read(target)
			manifest.requireKind(ReactorViewKind.WORKTREE, target)
			val isDumpOver = dumpOver.getOrElse(false)
			val topology = ViewSupport.inspectTopology(target, manifest, taskConfig.ignoredDirs())

			if (topology.removedInReactor.isNotEmpty()) {
				failOnRemovedReactorRepos(target, manifest, topology.removedInReactor)
			}

			ViewSupport.validateWorktreeTree(
				target, manifest,
				requireClean = !isDumpOver,
				dirtyHint = "; commit/stash changes or use --dump-over"
			)

			val all = manifest.orderedParticipants()
			if (isDumpOver) {
				dumpChanges(all.filterNot { it.isCloneAdded() })
				return@withMergeLock
			}

			val cloneAdded = all.filter { it.isCloneAdded() }
			val retiredParticipants = manifest.retiredParticipants
			validateStructuralPreFlight(manifest, cloneAdded, retiredParticipants, all)

			val modified = all.filter { p ->
				if (p.isCloneAdded()) return@filter false
				val git = p.worktreeGit()
				if (git.commitCount("${p.base}..${manifest.branch}") == 0) {
					logger.lifecycle("skip {} (no commits)", p.name)
					return@filter false
				}
				ViewSupport.requireReadyBaseRepo(p.name, p.repo, p.base)
				true
			}
			if (modified.isEmpty() && cloneAdded.isEmpty() && retiredParticipants.isEmpty()) {
				logger.lifecycle("Nothing to merge from {}", target)
				ViewEscalationNotifier.clearConflictReport(target)
				if (!keep.getOrElse(false) && !dryRun.getOrElse(false)) ViewSupport.destroy(target, root)
				return@withMergeLock
			}

			val useAutoSync = autoSync.getOrElse(false)
			if (useAutoSync) {
				autoRebaseBehind(target, manifest, modified)
			} else if (verify.getOrElse(false)) {
				modified.forEach { p ->
					if (!p.worktreeGit().isAncestor(p.base, manifest.branch)) {
						throw GradleException("${p.name} clone is behind ${p.base}; run viewSync first or pass --auto-sync")
					}
				}
			}

			if (dryRun.getOrElse(false)) {
				modified.forEach { logger.lifecycle("would merge {} ({} <- {})", it.name, it.base, manifest.branch) }
				cloneAdded.forEach { logger.lifecycle("would promote new module {} -> {} [{}]", it.name, it.repo.path, it.base) }
				retiredParticipants.forEach { logger.lifecycle("would retire module {} ({})", it.name, it.repo.path) }
				return@withMergeLock
			}

			/// Phase 1: Zero-mutation pre-flight merge simulation across ALL modified repos
			/// so a conflict in repo #N never leaves repos #1..N-1 half-merged.
			if (!diffTool.getOrElse(false)) {
				val simulatedConflicts = modified.mapNotNull { p ->
					val files = p.repoGit().simulateMerge(p.base, manifest.branch) ?: return@mapNotNull null
					conflictDetail(p, manifest.branch, files, "3-way merge conflict detected before mutating reactor repos")
				}
				if (simulatedConflicts.isNotEmpty()) {
					val modules = simulatedConflicts.joinToString(", ") { it.module }
					val report = ConflictReport(
						view = manifest.view, viewDir = target, operation = "viewMerge",
						branch = manifest.branch, atomicRollback = true, autoSyncAttempted = useAutoSync,
						rolledBackModules = emptyList(), pushedModules = emptyList(),
						conflicts = simulatedConflicts,
						recoverySteps = recoverySteps(manifest, target, simulatedConflicts),
						summary = "Atomic merge pre-flight blocked: Conflict in $modules (0 reactor repos mutated)."
					)
					val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
					throw GradleException(
						"Conflict in $modules; zero reactor repos were mutated.\n" +
							"Conflict report: ${reportFile.absolutePath}\n" +
							report.recoverySteps.joinToString("\n") { "  $it" }
					)
				}
			}

			if (verify.getOrElse(false)) {
				logger.lifecycle("running clone verification")
				val process = ProcessBuilder(ViewSupport.wrapperFile(target).path, "--console=plain", "test")
					.directory(target).redirectErrorStream(true).start()
				val output = process.inputStream.bufferedReader().readText()
				if (process.waitFor() != 0) throw GradleException("Clone verification failed:\n$output")
			}

			/// Phase 2: Atomic merge + structural promotion/retirement with full rollback on any failure.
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
						if (diffTool.getOrElse(false)) ExternalDiff.openConflicts(p.repo, logger)
						repoGit.runOrNull("merge", "--abort")
						val rolledBack = rollbackAll(merged, preMergeHeads, promotedRepos, archivedRepos)
						val detail = conflictDetail(p, manifest.branch, files, e.message.orEmpty())
						val report = ConflictReport(
							view = manifest.view, viewDir = target, operation = "viewMerge",
							branch = manifest.branch, atomicRollback = true, autoSyncAttempted = useAutoSync,
							rolledBackModules = rolledBack, pushedModules = emptyList(),
							conflicts = listOf(detail),
							recoverySteps = recoverySteps(manifest, target, listOf(detail)),
							summary = "Conflict in ${p.name}; atomically rolled back: ${rolledBack.ifEmpty { listOf("none") }.joinToString(", ")}."
						)
						val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
						throw GradleException(
							"Conflict in ${p.name}; rolled back already merged repos: $rolledBack\n" +
								"Conflict report: ${reportFile.absolutePath}\n${e.message}"
						)
					}
				}

				cloneAdded.forEach { p ->
					promoteCloneModule(p, manifest.branch)
					promotedRepos += p.repo
					logger.lifecycle("promoted new module {} into {} [{}]", p.name, p.repo.path, p.base)
				}

				val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyMMddHHmmss"))
				val archiveRoot = manifest.resolvedReactorModulesDir()?.let { File(it, ViewSupport.DIR_RETIRED) }
				retiredParticipants.forEach { p ->
					if (p.repo.isDirectory) {
						GitRepo(p.repo).pruneWorktrees()
						val dest = File(archiveRoot ?: p.repo.parentFile, "${p.name}-$stamp")
						Files.createDirectories(dest.parentFile.toPath())
						Files.move(p.repo.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
						archivedRepos += p.repo to dest
						logger.lifecycle("archived retired module {} -> {}", p.name, dest.path)
					}
				}
			} catch (e: Exception) {
				if (promotedRepos.isNotEmpty() || archivedRepos.isNotEmpty()) {
					rollbackAll(merged, preMergeHeads, promotedRepos, archivedRepos)
				}
				throw e
			}

			if (purgeRetired.getOrElse(false)) {
				archivedRepos.forEach { (_, archived) ->
					archived.deleteRecursively()
					archived.parentFile?.takeIf { it.name == ViewSupport.DIR_RETIRED && it.list()?.isEmpty() == true }?.delete()
				}
			}

			/// Phase 3: Push merged base branches, keeping clone alive & reporting exact partial state if push fails.
			if (push.getOrElse(false)) {
				val pushed = mutableListOf<String>()
				modified.forEach { p ->
					try {
						p.repoGit().run("push", "origin", p.base)
						pushed += p.name
					} catch (e: GradleException) {
						val detail = conflictDetail(p, manifest.branch, emptyList(), e.message.orEmpty())
						val unpushed = modified.map { it.name }.filterNot { it in pushed }
						val report = ConflictReport(
							view = manifest.view, viewDir = target, operation = "viewMergePush",
							branch = manifest.branch, atomicRollback = false, autoSyncAttempted = useAutoSync,
							rolledBackModules = emptyList(), pushedModules = pushed,
							conflicts = listOf(detail),
							recoverySteps = listOf(
								"Already pushed: ${pushed.ifEmpty { listOf("none") }.joinToString(", ")}; remaining unpushed: ${unpushed.joinToString(", ")}",
								"git -C ${p.repo.path} fetch origin ${p.base}",
								"git -C ${p.repo.path} rebase origin/${p.base}",
								"git -C ${p.repo.path} push origin ${p.base}",
								"./gradlew viewDestroy --view=${manifest.view} --force"
							),
							summary = "Push failed in ${p.name}; already pushed: $pushed; unpushed: $unpushed."
						)
						val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
						throw GradleException("Push failed in ${p.name} (report: ${reportFile.absolutePath}): ${e.message}")
					}
				}
			}

			ViewEscalationNotifier.clearConflictReport(target)
			if (!keep.getOrElse(false)) ViewSupport.destroy(target, root, force = cloneAdded.isNotEmpty())
			logger.lifecycle("merged {} module(s), promoted {} new module(s), retired {} module(s)", modified.size, cloneAdded.size, retiredParticipants.size)
		}
	}

	private fun validateStructuralPreFlight(
		manifest: ViewManifest,
		cloneAdded: List<ViewParticipant>,
		retiredParticipants: List<ViewParticipant>,
		activeParticipants: List<ViewParticipant>
	) {
		cloneAdded.forEach { p ->
			if (p.repo.exists()) {
				throw GradleException("Cannot promote new module '${p.name}': target reactor directory already exists at ${p.repo.path}")
			}
			val wtGit = p.worktreeGit()
			if (wtGit.headSha() == null) {
				throw GradleException("Cannot promote new module '${p.name}': create at least one commit in ${p.worktree?.path} before running viewMerge")
			}
		}

		if (retiredParticipants.isEmpty()) return
		if (!allowRetire.getOrElse(false)) {
			val names = retiredParticipants.joinToString(", ") { it.name }
			throw GradleException(
				"View '${manifest.view}' retires reactor module(s): $names.\n" +
					"Re-run with --allow-retire to archive them atomically during viewMerge."
			)
		}
		retiredParticipants.forEach { p ->
			if (!p.repo.isDirectory) {
				throw GradleException("Cannot retire '${p.name}': reactor repository no longer exists at ${p.repo.path}")
			}
			ViewSupport.requireReadyBaseRepo(p.name, p.repo, p.base)
		}

		val reactorRoot = manifest.resolvedReactorModulesDir() ?: return
		if (!reactorRoot.isDirectory) return
		val retiredNames = manifest.retired.toSet()
		val activeByName = activeParticipants.filter { it.kind != ViewParticipant.KIND_PRIVATE_TESTS }.associateBy { it.name }
		val remainingDirs = discoverReactorModules(reactorRoot, taskConfig.ignoredDirs())
			.filterNot { it.name in retiredNames }
			.map { reactorDir -> activeByName[reactorDir.name]?.worktree ?: reactorDir } +
			cloneAdded.mapNotNull { it.worktree }

		val dangling = remainingDirs.flatMap { dir ->
			dir.declaredProjectDependencies()
				.filter { it in retiredNames }
				.map { ":${dir.name} -> :$it" }
		}.distinct().sorted()

		if (dangling.isNotEmpty()) {
			throw GradleException(
				"Refusing to retire ${retiredNames.joinToString(", ")}: remaining reactor module(s) still declare project dependencies on retired modules:\n" +
					dangling.joinToString("\n") { " - $it" }
			)
		}
	}

	private fun promoteCloneModule(p: ViewParticipant, cloneBranch: String) {
		val worktree = p.worktree ?: throw GradleException("Missing worktree for clone-added module ${p.name}")
		val parent = p.repo.parentFile ?: throw GradleException("Invalid target repo path: ${p.repo}")
		Files.createDirectories(parent.toPath())
		GitRepo(parent).run("clone", "--no-hardlinks", "--branch", cloneBranch, worktree.absolutePath, p.repo.absolutePath)
		val promotedGit = GitRepo(p.repo)
		if (cloneBranch != p.base) {
			promotedGit.run("branch", "-m", cloneBranch, p.base)
		}
		promotedGit.runOrNull("remote", "remove", "origin")
	}

	private fun failOnRemovedReactorRepos(target: File, manifest: ViewManifest, removed: List<ViewParticipant>): Nothing {
		val inspected = removed.map { p ->
			val (state, archive) = ViewSupport.inspectRemovedRepo(manifest, p)
			Triple(p, state, archive)
		}
		val details = inspected.map { (p, state, archive) ->
			val wt = p.worktree
			val reason = when (state) {
				ViewSupport.RemovedRepoState.COMMITTED_ARCHIVED ->
					"Reactor repo archived at ${archive?.path} while clone still has unmerged commits."
				ViewSupport.RemovedRepoState.CLEAN_ARCHIVED ->
					"Reactor repo archived at ${archive?.path} (0 clone commits)."
				ViewSupport.RemovedRepoState.ORPHANED_NO_GIT ->
					"Reactor repo deleted externally; backing .git metadata is gone (orphaned worktree at ${wt?.path})."
			}
			ConflictModuleDetail(
				module = p.name, repo = p.repo.path, worktree = wt?.path.orEmpty(), base = p.base,
				baseSha = null, cloneSha = archive?.let { GitRepo(it).revParseOrNull(manifest.branch) },
				mergeBaseSha = null, conflictingFiles = emptyList(),
				reason = reason
			)
		}
		val steps = buildList {
			add("1. Inspect conflict report: ${File(target, ViewEscalationNotifier.FILE_CONFLICT_REPORT).absolutePath}")
			inspected.forEach { (p, state, archive) ->
				when (state) {
					ViewSupport.RemovedRepoState.COMMITTED_ARCHIVED ->
						add("2. Salvage commits from ${p.name}: git -C ${archive!!.path} format-patch ${p.base}..${manifest.branch} -o ${File(target, "salvage-${p.name}").path}")
					ViewSupport.RemovedRepoState.CLEAN_ARCHIVED ->
						add("2. Prune unmodified archived repo ${p.name}: ./gradlew viewSync --view=${manifest.view} --prune-removed")
					ViewSupport.RemovedRepoState.ORPHANED_NO_GIT ->
						add("2. Salvage any modified files from ${p.worktree?.path}, then prune orphaned repo ${p.name}: ./gradlew viewSync --view=${manifest.view} --prune-removed --force")
				}
			}
		}
		val names = removed.joinToString(", ") { it.name }
		val report = ConflictReport(
			view = manifest.view, viewDir = target, operation = "viewMerge",
			branch = manifest.branch, atomicRollback = true, autoSyncAttempted = autoSync.getOrElse(false),
			rolledBackModules = emptyList(), pushedModules = emptyList(),
			conflicts = details, recoverySteps = steps,
			summary = "Merge blocked: reactor repo(s) removed externally ($names); 0 reactor repos mutated."
		)
		val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
		throw GradleException(
			"Merge blocked: reactor repo(s) removed externally ($names); zero reactor repos were mutated.\n" +
				"Conflict report: ${reportFile.absolutePath}\n" +
				steps.joinToString("\n") { "  $it" }
		)
	}

	private fun autoRebaseBehind(target: File, manifest: ViewManifest, modified: List<ViewParticipant>) {
		val behind = modified.filter { p -> !p.worktreeGit().isAncestor(p.base, manifest.branch) }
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
				wtGit.runOrNull("rebase", "--abort")
				rebased.reversed().forEach { done -> done.worktreeGit().run("reset", "--hard", preRebaseHeads.getValue(done)) }
				val detail = conflictDetail(p, manifest.branch, files, "Auto-sync rebase conflict: ${e.message.orEmpty()}")
				val report = ConflictReport(
					view = manifest.view, viewDir = target, operation = "viewMergeAutoSync",
					branch = manifest.branch, atomicRollback = true, autoSyncAttempted = true,
					rolledBackModules = rebased.map { it.name }, pushedModules = emptyList(),
					conflicts = listOf(detail),
					recoverySteps = recoverySteps(manifest, target, listOf(detail)),
					summary = "Auto-sync rebase conflict in ${p.name}; clone rolled back to clean pre-sync state."
				)
				val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
				throw GradleException(
					"Auto-sync conflict in ${p.name}; rolled back auto-rebased worktrees: ${rebased.map { it.name }}\n" +
						"Conflict report: ${reportFile.absolutePath}\n${e.message}"
				)
			}
		}
	}

	private fun rollbackAll(
		merged: List<ViewParticipant>,
		preMergeHeads: Map<ViewParticipant, String>,
		promotedRepos: List<File>,
		archivedRepos: List<Pair<File, File>>
	): List<String> {
		archivedRepos.reversed().forEach { (original, archived) ->
			if (archived.exists() && !original.exists()) {
				runCatching { Files.move(archived.toPath(), original.toPath(), StandardCopyOption.ATOMIC_MOVE) }
			}
		}
		promotedRepos.reversed().forEach { repo -> runCatching { repo.deleteRecursively() } }
		return merged.reversed().map { done ->
			done.repoGit().run("reset", "--hard", preMergeHeads.getValue(done))
			done.name
		}
	}

	private fun conflictDetail(p: ViewParticipant, branch: String, files: List<String>, reason: String): ConflictModuleDetail {
		val repoGit = p.repoGit()
		return ConflictModuleDetail(
			module = p.name,
			repo = p.repo.path,
			worktree = p.worktree?.path.orEmpty(),
			base = p.base,
			baseSha = repoGit.revParseOrNull(p.base),
			cloneSha = repoGit.revParseOrNull(branch),
			mergeBaseSha = repoGit.mergeBase(p.base, branch),
			conflictingFiles = files,
			reason = reason
		)
	}

	private fun recoverySteps(manifest: ViewManifest, viewDir: File, conflicts: List<ConflictModuleDetail>): List<String> =
		buildList {
			add("1. Inspect conflict report: ${File(viewDir, ViewEscalationNotifier.FILE_CONFLICT_REPORT).absolutePath}")
			conflicts.forEach { c ->
				val fileHint = if (c.conflictingFiles.isEmpty()) "conflicting files" else c.conflictingFiles.joinToString(", ")
				add("2. In ${c.worktree}, run: git -C ${c.worktree} merge ${c.base} (resolve: $fileHint), then git add + git commit")
			}
			add("3. Verify inside clone: ${ViewSupport.wrapperFile(viewDir).path} test")
			add("4. Re-run atomic merge: ./gradlew viewMerge --view=${manifest.view}")
		}

	private fun dumpChanges(all: List<ViewParticipant>) {
		val changes = all.mapNotNull { p ->
			val git = p.worktreeGit()
			val changed = git.run("diff", "--name-status", "--no-renames", "-z", p.base)
				.split('\u0000').filter { it.isNotBlank() }.chunked(2).mapNotNull { if (it.size == 2) it[1] else null }
			val untracked = git.run("ls-files", "-o", "--exclude-standard", "-z").split('\u0000').filter { it.isNotBlank() }
			val paths = changed + untracked
			if (paths.isEmpty()) null else p to paths
		}
		changes.forEach { (p, _) -> ViewSupport.requireReadyBaseRepo(p.name, p.repo, p.base) }
		changes.forEach { (p, paths) ->
			val worktree = p.worktree!!
			paths.forEach { path ->
				val to = File(p.repo, path)
				val from = File(worktree, path)
				if (from.exists()) {
					to.parentFile.mkdirs()
					Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
				} else {
					to.delete()
				}
			}
			logger.lifecycle("dumped {} changes into {} (uncommitted)", p.name, p.repo)
		}
	}
}
