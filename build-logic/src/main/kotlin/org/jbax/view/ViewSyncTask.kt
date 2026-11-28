package org.jbax.view

import org.gradle.api.*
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
		val target = resolveWorktreeView(root, "viewSync", "[--view=<name|path>] [--merge] [--fetch] [--prune-removed] [--attach-new]")
		withMergeLock(root) {
			var manifest = ViewManifest.read(target)
			manifest.requireKind(ReactorViewKind.WORKTREE, target)
			val topology = ViewSupport.inspectTopology(target, manifest, taskConfig.ignoredDirs())

			if (topology.removedInReactor.isNotEmpty()) {
				manifest = handleRemovedReactorRepos(target, manifest, topology.removedInReactor)
			}

			ViewSupport.validateWorktreeTree(target, manifest, requireClean = true)

			val ordered = manifest.orderedParticipants().filterNot { it.isCloneAdded() }
			val operation = if (merge.getOrElse(false)) "merge" else "rebase"
			ordered.forEach { p ->
				val worktree = p.worktree!!
				val source = if (fetch.getOrElse(false)) {
					p.repoGit().run("fetch", "origin", p.base)
					"origin/${p.base}"
				} else p.base
				val wtGit = GitRepo(worktree)
				try {
					if (operation == "merge") wtGit.run("merge", "--no-edit", source)
					else wtGit.run("rebase", source)
				} catch (e: GradleException) {
					val files = wtGit.conflictedFiles()
					if (diffTool.getOrElse(false)) ExternalDiff.openConflicts(worktree, logger)
					val repoGit = p.repoGit()
					val detail = ConflictModuleDetail(
						module = p.name, repo = p.repo.path, worktree = worktree.path, base = p.base,
						baseSha = repoGit.revParseOrNull(source),
						cloneSha = wtGit.headSha(),
						mergeBaseSha = repoGit.mergeBase(source, manifest.branch),
						conflictingFiles = files,
						reason = e.message.orEmpty()
					)
					val report = ConflictReport(
						view = manifest.view, viewDir = target, operation = "viewSync",
						branch = manifest.branch, atomicRollback = false, autoSyncAttempted = false,
						rolledBackModules = emptyList(), pushedModules = emptyList(),
						conflicts = listOf(detail),
						recoverySteps = listOf(
							"1. Resolve conflicts in ${worktree.path} (${files.ifEmpty { listOf("see git status") }.joinToString(", ")})",
							"2. Stage and continue: git -C ${worktree.path} add -A && git -C ${worktree.path} $operation --continue",
							"   OR abort: git -C ${worktree.path} $operation --abort",
							"3. Re-run: ./gradlew viewSync --view=${manifest.view}"
						),
						summary = "viewSync ($operation) conflict in ${p.name}: ${files.joinToString(", ")}"
					)
					val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
					throw GradleException(
						"Conflict in ${p.name}; resolve or abort with: git -C $worktree $operation --abort\n" +
							"Conflict report: ${reportFile.absolutePath}\n${e.message}"
					)
				}
				logger.lifecycle("synced {} from {} ({})", p.name, source, operation)
			}

			if (attachNew.getOrElse(false)) {
				val refreshedTopology = ViewSupport.inspectTopology(target, manifest, taskConfig.ignoredDirs())
				if (refreshedTopology.addedInReactor.isNotEmpty()) {
					attachNewReactorModules(target, manifest, refreshedTopology.addedInReactor)
				}
			}

			ViewEscalationNotifier.clearConflictReport(target)
		}
	}

	private fun handleRemovedReactorRepos(target: File, manifest: ViewManifest, removed: List<ViewParticipant>): ViewManifest {
		val blocked = mutableListOf<Triple<ViewParticipant, ViewSupport.RemovedRepoState, File?>>()
		val cleanRemoved = mutableListOf<ViewParticipant>()
		val allowOrphanForce = pruneRemoved.getOrElse(false) && force.getOrElse(false)

		removed.forEach { p ->
			val (state, archive) = ViewSupport.inspectRemovedRepo(manifest, p)
			when (state) {
				ViewSupport.RemovedRepoState.CLEAN_ARCHIVED -> cleanRemoved += p
				ViewSupport.RemovedRepoState.COMMITTED_ARCHIVED -> blocked += Triple(p, state, archive)
				ViewSupport.RemovedRepoState.ORPHANED_NO_GIT -> {
					if (allowOrphanForce) cleanRemoved += p else blocked += Triple(p, state, null)
				}
			}
		}

		if (blocked.isNotEmpty()) {
			val details = blocked.map { (p, state, archive) ->
				val reason = when (state) {
					ViewSupport.RemovedRepoState.COMMITTED_ARCHIVED ->
						"Reactor repo was archived at ${archive?.path} while clone still has unmerged commits on ${manifest.branch}."
					else ->
						"Reactor repo was deleted externally; backing .git metadata is gone so unmerged edits in ${p.worktree?.path} cannot be verified automatically."
				}
				ConflictModuleDetail(
					module = p.name, repo = p.repo.path, worktree = p.worktree?.path.orEmpty(), base = p.base,
					baseSha = null, cloneSha = archive?.let { GitRepo(it).revParseOrNull(manifest.branch) },
					mergeBaseSha = null, conflictingFiles = emptyList(),
					reason = reason
				)
			}
			val steps = buildList {
				add("1. Inspect conflict report: ${File(target, ViewEscalationNotifier.FILE_CONFLICT_REPORT).absolutePath}")
				blocked.forEach { (p, state, archive) ->
					if (state == ViewSupport.RemovedRepoState.COMMITTED_ARCHIVED && archive != null) {
						add("2. Salvage commits from ${p.name}: git -C ${archive.path} format-patch ${p.base}..${manifest.branch} -o ${File(target, "salvage-${p.name}").path}")
					} else {
						val wt = p.worktree?.path ?: "<missing>"
						add("2. Salvage any modified files from orphaned worktree ${wt}, then prune with: ./gradlew viewSync --view=${manifest.view} --prune-removed --force")
					}
				}
				add("3. Replay salvaged work onto the replacement module(s) in the reactor or a fresh viewClone.")
			}
			val names = blocked.joinToString(", ") { it.first.name }
			val report = ConflictReport(
				view = manifest.view, viewDir = target, operation = "viewSync",
				branch = manifest.branch, atomicRollback = false, autoSyncAttempted = false,
				rolledBackModules = emptyList(), pushedModules = emptyList(),
				conflicts = details, recoverySteps = steps,
				summary = "Reactor repo(s) removed externally with unmerged or unverifiable local work: $names"
			)
			val reportFile = ViewEscalationNotifier.writeAndNotify(taskConfig, taskRootDir, logger, report)
			throw GradleException(
				"Cannot sync view '${manifest.view}': reactor repo(s) removed externally with unmerged or unverifiable local changes ($names).\n" +
					"Conflict report: ${reportFile.absolutePath}\n" +
					steps.joinToString("\n") { "  $it" }
			)
		}

		if (!pruneRemoved.getOrElse(false)) {
			val names = cleanRemoved.joinToString(", ") { it.name }
			throw GradleException(
				"Reactor repo(s) removed externally with 0 local commits in clone: $names.\n" +
					"Re-run with: ./gradlew viewSync --view=${manifest.view} --prune-removed"
			)
		}

		val prunedNames = cleanRemoved.map { it.name }.toSet()
		cleanRemoved.forEach { p ->
			p.worktree?.deleteRecursively()
			logger.lifecycle("pruned removed reactor module '{}' from clone '{}'", p.name, manifest.view)
		}
		val updatedModules = manifest.modules.filterNot { it in prunedNames }
		val updatedTargets = manifest.targets.filterNot { it in prunedNames }.ifEmpty { updatedModules }
		ViewSupport.writeManifest(
			target,
			manifest.edit()
				.set(ViewManifest.FIELD_TARGETS, updatedTargets)
				.set(ViewManifest.FIELD_MODULES, updatedModules)
				.set(ViewManifest.FIELD_ORDER, manifest.order.filterNot { it in prunedNames })
				.set(ViewManifest.FIELD_PARTICIPANTS, manifest.participants.filterNot { it.name in prunedNames }.map { it.raw })
		)
		ViewSupport.updateViewSeeds(target, updatedTargets)
		return ViewManifest.read(target)
	}

	private fun attachNewReactorModules(target: File, manifest: ViewManifest, added: List<File>) {
		val modulesDir = manifest.modulesDir ?: File(target, ReactorConfig.DIR_MODULES)
		val branch = manifest.branch
		val newEntries = mutableListOf<JsonDocument>()
		val addedNames = mutableListOf<String>()
		added.forEach { repo ->
			val git = GitRepo(repo)
			if (!git.isGitRepo()) return@forEach
			val base = git.resolveBase()
			val worktree = File(modulesDir, repo.name)
			if (worktree.exists()) return@forEach
			git.run("worktree", "add", "-b", branch, worktree.path, base)
			newEntries += JsonDocument.create()
				.set(ViewParticipant.FIELD_NAME, repo.name)
				.set(ViewParticipant.FIELD_KIND, if (repo.isNestedBuild()) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE)
				.set(ViewParticipant.FIELD_REPO, repo.path)
				.set(ViewParticipant.FIELD_WORKTREE, worktree.path)
				.set(ViewParticipant.FIELD_BASE, base)
				.set(ViewParticipant.FIELD_BRANCH, branch)
			addedNames += repo.name
			logger.lifecycle("attached new reactor module '{}' to clone '{}' on {}", repo.name, manifest.view, branch)
		}
		if (newEntries.isEmpty()) return
		ViewSupport.writeManifest(
			target,
			manifest.edit()
				.set(ViewManifest.FIELD_MODULES, (manifest.modules + addedNames).distinct())
				.set(ViewManifest.FIELD_ORDER, (manifest.order + addedNames).distinct())
				.set(ViewManifest.FIELD_PARTICIPANTS, manifest.participants.map { it.raw } + newEntries)
		)
	}
}
