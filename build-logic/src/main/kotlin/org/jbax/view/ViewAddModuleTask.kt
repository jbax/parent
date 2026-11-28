package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.nio.file.*

/// Creates or adopts a brand-new module inside a worktree clone on the uniform view branch
/// and records it as `clone-added` in `.view.json` so structural splits participate cleanly
/// in branch checks, `viewStatus`, and atomic promotion during `viewMerge`.
abstract class ViewAddModuleTask : TargetViewTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val base: Property<String>

	@Option(option = "module", description = "Module directory name to create or adopt inside the clone.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "base", description = "Target reactor base branch for promotion during viewMerge (required when ambiguous or no reactor participants remain).")
	fun setBaseOption(value: String) { base.set(value) }

	/// Scaffolds or adopts `module`, initializes Git on the clone branch, and registers it in `.view.json`.
	@TaskAction
	fun addModule() {
		val root = resolvedViewsRoot()
		val target = resolveWorktreeView(root, "viewAddModule", "--module=<name> [--view=<name|path>] [--base=<branch>]")
		val moduleName = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException(ViewSupport.usage("viewAddModule", "--module=<name> [--view=<name|path>] [--base=<branch>]"))
		ViewSupport.validateSlug(moduleName)

		withMergeLock(root) {
			val manifest = ViewManifest.read(target)
			manifest.requireKind(ReactorViewKind.WORKTREE, target)
			if (manifest.participants.any { it.name == moduleName }) {
				throw GradleException("Module '$moduleName' is already a participant in view '${manifest.view}'")
			}
			val reactorModulesDir = manifest.resolvedReactorModulesDir()
				?: throw GradleException("Cannot determine reactor modules directory for view '${manifest.view}'")
			val targetReactorRepo = File(reactorModulesDir, moduleName)
			if (targetReactorRepo.exists()) {
				throw GradleException("Module '$moduleName' already exists in the reactor at ${targetReactorRepo.absolutePath}; use viewSync --attach-new instead")
			}

			val modulesDir = manifest.modulesDir ?: File(target, ReactorConfig.DIR_MODULES)
			Files.createDirectories(modulesDir.toPath())
			val worktreeDir = File(modulesDir, moduleName)
			if (!worktreeDir.exists()) {
				Files.createDirectories(File(worktreeDir, "src/main/java").toPath())
				Files.createDirectories(File(worktreeDir, ReactorConfig.DIR_TEST_JAVA).toPath())
				File(worktreeDir, ReactorConfig.FILE_BUILD).writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
				File(worktreeDir, ReactorConfig.FILE_SETTINGS).writeText("rootProject.name = \"$moduleName\"\n")
			}

			val branch = manifest.branch.trim()
			if (branch.isEmpty()) throw GradleException("View manifest at $target has no branch")
			val git = GitRepo(worktreeDir)
			if (!git.isGitRepo()) {
				git.run("init", "-b", branch)
			} else {
				git.inProgressOperation()?.let { throw GradleException("$moduleName has an in-progress Git operation: $it") }
				git.switchOrCreateBranch(branch)
			}

			val explicitBase = base.orNull?.trim()?.takeIf { it.isNotEmpty() }
			val existingBases = manifest.participants.filterNot { it.isCloneAdded() }.map { it.base }.distinct()
			val targetBase = explicitBase ?: existingBases.singleOrNull()
				?: throw GradleException(
					"Cannot determine target reactor base branch for '$moduleName' " +
						"(existing reactor participants have bases: ${existingBases.ifEmpty { listOf("none") }.joinToString(", ")}). " +
						"Pass --base=<branch> explicitly."
				)
			val newEntry = JsonDocument.create()
				.set(ViewParticipant.FIELD_NAME, moduleName)
				.set(ViewParticipant.FIELD_KIND, ViewParticipant.KIND_MODULE)
				.set(ViewParticipant.FIELD_ORIGIN, ViewParticipant.ORIGIN_CLONE_ADDED)
				.set(ViewParticipant.FIELD_REPO, targetReactorRepo.path)
				.set(ViewParticipant.FIELD_WORKTREE, worktreeDir.path)
				.set(ViewParticipant.FIELD_BASE, targetBase)
				.set(ViewParticipant.FIELD_BRANCH, branch)
			val updatedTargets = (manifest.targets + moduleName).distinct()
			ViewSupport.writeManifest(
				target,
				manifest.edit()
					.set(ViewManifest.FIELD_REACTOR_MODULES_DIR, reactorModulesDir.path)
					.set(ViewManifest.FIELD_TARGETS, updatedTargets)
					.set(ViewManifest.FIELD_MODULES, (manifest.modules + moduleName).distinct())
					.set(ViewManifest.FIELD_ORDER, (manifest.order + moduleName).distinct())
					.set(ViewManifest.FIELD_PARTICIPANTS, manifest.participants.map { it.raw } + newEntry)
					.set(ViewManifest.FIELD_RETIRED, manifest.retired.filterNot { it == moduleName })
					.set(ViewManifest.FIELD_RETIRED_PARTICIPANTS, manifest.retiredParticipants.filterNot { it.name == moduleName }.map { it.raw })
			)
			ViewSupport.updateViewSeeds(target, updatedTargets)
			logger.lifecycle("Added clone module '{}' to view '{}' on branch {} (promotes to {} [{}])", moduleName, manifest.view, branch, targetReactorRepo.path, targetBase)
		}
	}
}
