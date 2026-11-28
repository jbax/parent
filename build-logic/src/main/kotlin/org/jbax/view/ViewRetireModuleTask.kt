package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*

/// Explicitly retires a module (and any paired private test repo) inside a worktree clone,
/// refusing dirty or unmerged worktrees unless `--force` is passed.
/// Removes the worktree cleanly and records reactor repos in `.view.json` for atomic archival during `viewMerge --allow-retire`.
abstract class ViewRetireModuleTask : TargetViewTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val force: Property<Boolean>

	@Option(option = "module", description = "Module name to retire from the worktree clone.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "force", description = "Retire even if the worktree has uncommitted changes or unmerged commits.")
	fun setForceOption(value: Boolean) { force.set(value) }

	/// Checks clean/merged status (unless `--force`), removes the worktree and branch, and updates `.view.json`.
	@TaskAction
	fun retireModule() {
		val root = resolvedViewsRoot()
		val target = resolveWorktreeView(root, "viewRetireModule", "--module=<name> [--view=<name|path>] [--force]")
		val moduleName = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException(ViewSupport.usage("viewRetireModule", "--module=<name> [--view=<name|path>] [--force]"))

		withMergeLock(root) {
			val manifest = ViewManifest.read(target)
			manifest.requireKind(ReactorViewKind.WORKTREE, target)
			val participant = manifest.participants.firstOrNull { it.name == moduleName && it.kind != ViewParticipant.KIND_PRIVATE_TESTS }
				?: throw GradleException("Module '$moduleName' is not an active participant in view '${manifest.view}'")
			val pairedTests = manifest.participants.filter { it.kind == ViewParticipant.KIND_PRIVATE_TESTS && it.module == moduleName }
			val toRetire = listOf(participant) + pairedTests
			val isForced = force.getOrElse(false)

			if (!isForced) {
				toRetire.forEach { p ->
					val wt = p.worktree
					if (wt != null && wt.isDirectory && GitRepo(wt).isGitRepo()) {
						val git = GitRepo(wt)
						val dirty = !git.isClean()
						val unmerged = if (p.isCloneAdded()) {
							git.headSha() != null
						} else {
							manifest.branch.isNotBlank() && git.commitCount("${p.base}..${manifest.branch}") > 0
						}
						if (dirty || unmerged) {
							throw GradleException("Refusing to retire '${p.name}': dirty=$dirty unmerged=$unmerged; commit/discard or pass --force")
						}
					}
				}
			}

			toRetire.forEach { p ->
				val wt = p.worktree
				if (p.isCloneAdded()) {
					wt?.deleteRecursively()
				} else {
					if (p.repo.isDirectory && wt != null) {
						val repoGit = p.repoGit()
						repoGit.removeWorktree(wt)
						repoGit.pruneWorktrees()
						if (manifest.branch.isNotBlank()) runCatching { repoGit.deleteBranch(manifest.branch) }
					}
					wt?.deleteRecursively()
				}
			}

			val retiredNames = toRetire.map { it.name }.toSet()
			val updatedModules = manifest.modules.filterNot { it == moduleName }
			val updatedTargets = manifest.targets.filterNot { it == moduleName }.ifEmpty { updatedModules }
			val updatedRetired = if (participant.isCloneAdded()) manifest.retired else (manifest.retired + moduleName).distinct()
			val updatedRetiredParticipants = if (participant.isCloneAdded()) {
				manifest.retiredParticipants.map { it.raw }
			} else {
				(manifest.retiredParticipants.filterNot { it.name in retiredNames } + toRetire).map { it.raw }
			}
			ViewSupport.writeManifest(
				target,
				manifest.edit()
					.set(ViewManifest.FIELD_TARGETS, updatedTargets)
					.set(ViewManifest.FIELD_MODULES, updatedModules)
					.set(ViewManifest.FIELD_ORDER, manifest.order.filterNot { it == moduleName })
					.set(ViewManifest.FIELD_PARTICIPANTS, manifest.participants.filterNot { it.name in retiredNames }.map { it.raw })
					.set(ViewManifest.FIELD_RETIRED, updatedRetired)
					.set(ViewManifest.FIELD_RETIRED_PARTICIPANTS, updatedRetiredParticipants)
			)
			ViewSupport.updateViewSeeds(target, updatedTargets)
			if (participant.isCloneAdded()) {
				logger.lifecycle("Removed clone-added module '{}' from view '{}'", moduleName, manifest.view)
			} else {
				logger.lifecycle("Retired module '{}' in view '{}' (will archive reactor repo on viewMerge --allow-retire)", moduleName, manifest.view)
			}
		}
	}
}
