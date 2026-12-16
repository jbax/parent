package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*

/// Rebases or merges reactor base changes into a worktree clone in dependency order.
/// Reconciles reactor-side module removals (`--prune-removed`, plus `--force` for externally deleted repos)
/// and new split dependencies (`--attach-new`), writing `.view-conflict.json` and firing alerts if work would be lost.
abstract class ViewSyncTask : TargetViewTask() {
	@get:Input @get:Optional abstract val merge: Property<Boolean>
	@get:Input @get:Optional abstract val fetch: Property<Boolean>
	@get:Input @get:Optional abstract val diffTool: Property<Boolean>
	@get:Input @get:Optional abstract val pruneRemoved: Property<Boolean>
	@get:Input @get:Optional abstract val attachNew: Property<Boolean>
	@get:Input @get:Optional abstract val force: Property<Boolean>

	@Option(option = "merge", description = "Merge instead of rebase.")
	fun setMergeOption(value: Boolean) { merge.set(value) }
	@Option(option = "fetch", description = "Fetch the base branch before syncing.")
	fun setFetchOption(value: Boolean) { fetch.set(value) }
	@Option(option = "diff", description = "Open a visual diff for conflicted files.")
	fun setDiffOption(value: Boolean) { diffTool.set(value) }
	@Option(option = "prune-removed", description = "Prune unmodified worktrees whose backing reactor repository was removed.")
	fun setPruneRemovedOption(value: Boolean) { pruneRemoved.set(value) }
	@Option(option = "attach-new", description = "Attach newly required reactor modules (e.g. from a split) onto the uniform view branch.")
	fun setAttachNewOption(value: Boolean) { attachNew.set(value) }
	@Option(option = "force", description = "Permit --prune-removed to drop orphaned worktrees whose backing Git repo was deleted externally.")
	fun setForceOption(value: Boolean) { force.set(value) }

	/// Reconciles removed reactor repos, syncs each participant worktree from its base branch, and optionally attaches new split modules.
	@TaskAction
	fun sync() {
		val root = resolvedViewsRoot()
		val usage = "[--view=<name|path>] [--merge] [--fetch] [--prune-removed] [--attach-new]"
		when (val resolved = resolveViewOrSession(root, "viewSync", usage)) {
			is ResolvedViewTarget.Session -> {
				withMergeLock(root) { WorktreeSessionEngine.syncSession(resolved.context.sessionDir, batch.text, merge.isTrue, fetch.isTrue, logger) }
			}
			is ResolvedViewTarget.ReactorView -> {
				withLockedWorktreeView(root, resolved.dir) { _, target, initialManifest ->
					var manifest = initialManifest
					val topology = inspectTopology(target, manifest, taskConfig.ignoredDirs())
					if (topology.removedInReactor.isNotEmpty()) manifest = handleRemovedReactorRepos(target, manifest, topology.removedInReactor)

					validateWorktreeTree(target, manifest, requireClean = true)

					val syncTargets = manifest.orderedParticipants()
						.filterNot { it.isCloneAdded() }
						.map { p -> GitWorktreeOps.SyncTarget(p, p.repo, p.worktree!!, p.base) }

					val operation = if (merge.isTrue) "merge" else "rebase"
					GitWorktreeOps.syncWorktrees(
						targets = syncTargets,
						useMerge = merge.isTrue,
						fetch = fetch.isTrue,
						onConflict = { syncTarget, wtGit, files, e ->
							val p = syncTarget.item
							val worktree = syncTarget.worktree
							val source = if (fetch.isTrue) "origin/${p.base}" else p.base
							if (diffTool.isTrue) ExternalDiff.openConflicts(worktree, logger)
							val detail = p.conflictDetail(manifest.branch, files, e.message.orEmpty(), sourceRef = source, cloneShaOverride = wtGit.headSha())
							escalate(
								manifest, target, "viewSync", listOf(detail),
								recoverySteps = listOf(
									"1. Resolve conflicts in ${worktree.path} (${files.ifEmpty { listOf("see git status") }.csv()})",
									"2. Stage and continue: git -C ${worktree.path} add -A && git -C ${worktree.path} $operation --continue",
									"   OR abort: git -C ${worktree.path} $operation --abort",
									"3. Re-run: ./gradlew viewSync --view=${manifest.view}"
								),
								summary = "viewSync ($operation) conflict in ${p.name}: ${files.csv()}",
								headline = "Conflict in ${p.name}; resolve or abort with: git -C $worktree $operation --abort",
								includeRecoverySteps = false, trailingDetail = e.message
							)
						},
						onSynced = { syncTarget, source, op ->
							logger.lifecycle("synced {} from {} ({})", syncTarget.item.name, source, op)
						}
					)

					if (attachNew.isTrue) {
						val added = inspectTopology(target, manifest, taskConfig.ignoredDirs()).addedInReactor
						if (added.isNotEmpty()) attachNewReactorModules(target, manifest, added)
					}
					ViewEscalationNotifier.clearConflictReport(target)
				}
			}
		}
	}

	private fun handleRemovedReactorRepos(target: File, manifest: ViewManifest, removed: List<ViewParticipant>): ViewManifest {
		val blocked = mutableListOf<Triple<ViewParticipant, RemovedRepoState, File?>>()
		val cleanRemoved = mutableListOf<ViewParticipant>()
		val allowOrphanForce = pruneRemoved.isTrue && force.isTrue

		removed.forEach { p ->
			val (state, archive) = inspectRemovedRepo(manifest, p)
			when (state) {
				RemovedRepoState.CLEAN_ARCHIVED -> cleanRemoved += p
				RemovedRepoState.COMMITTED_ARCHIVED -> blocked += Triple(p, state, archive)
				RemovedRepoState.ORPHANED_NO_GIT -> if (allowOrphanForce) cleanRemoved += p else blocked += Triple(p, state, null)
			}
		}

		if (blocked.isNotEmpty()) {
			val names = blocked.map { it.first.name }.csv()
			escalateRemovedRepos(manifest, target, "viewSync", blocked, "Reactor repo(s) removed externally with unmerged or unverifiable local work: $names", "Cannot sync view '${manifest.view}': reactor repo(s) removed externally with unmerged or unverifiable local changes ($names).", includeReplayStep = true)
		}

		if (!pruneRemoved.isTrue) fail("Reactor repo(s) removed externally with 0 local commits in clone: ${cleanRemoved.namesCsv()}.\nRe-run with: ./gradlew viewSync --view=${manifest.view} --prune-removed")

		cleanRemoved.forEach { p ->
			p.worktree?.deleteTree()
			logger.lifecycle("pruned removed reactor module '{}' from clone '{}'", p.name, manifest.view)
		}
		return manifest.removeParticipants(target, cleanRemoved.names().toSet())
	}

	private fun attachNewReactorModules(target: File, manifest: ViewManifest, added: List<File>) {
		val modulesDir = manifest.modulesDir ?: target.modulesDir
		val branch = manifest.branch
		val newParticipants = mutableListOf<ViewParticipant>()
		val addedNames = mutableListOf<String>()
		added.forEach { repo ->
			val git = GitRepo(repo)
			if (!git.isGitRepo()) return@forEach
			val base = git.resolveBase()
			val worktree = modulesDir / repo.name
			if (worktree.exists()) return@forEach
			git.addWorktree(worktree, base, newBranch = branch)
			newParticipants += ViewParticipant(
				name = repo.name,
				kind = if (repo.isNestedBuild()) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE,
				repo = repo,
				worktree = worktree,
				baseRef = base,
				branch = branch
			)
			addedNames += repo.name
			logger.lifecycle("attached new reactor module '{}' to clone '{}' on {}", repo.name, manifest.view, branch)
		}
		if (newParticipants.isEmpty()) return
		manifest.copy(
			modules = (manifest.modules + addedNames).distinct(),
			order = (manifest.order + addedNames).distinct(),
			participants = manifest.participants + newParticipants
		).save(target)
	}
}
