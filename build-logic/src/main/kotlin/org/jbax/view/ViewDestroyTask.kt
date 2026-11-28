package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*

/// Removes a worktree or release-tag view with safety checks.
abstract class ViewDestroyTask : TargetViewTask() {
	@get:Input @get:Optional abstract val force: Property<Boolean>
	@get:Input @get:Optional abstract val keepBranches: Property<Boolean>

	@Option(option = "force", description = "Destroy even when worktrees are dirty or branches are unmerged.")
	fun setForceOption(value: Boolean) { force.set(value) }
	@Option(option = "keep-branches", description = "Keep the view branch after removing worktrees.")
	fun setKeepBranchesOption(value: Boolean) { keepBranches.set(value) }

	@TaskAction
	fun destroy() {
		val root = resolvedViewsRoot()
		val target = resolveTargetView(
			root, "viewDestroy", "[--view=<name|path>] [--force] [--keep-branches]",
			"Views", setOf(ReactorViewKind.WORKTREE, ReactorViewKind.RELEASE_TAG)
		)
		withMergeLock(root) {
			ViewSupport.destroy(target, root, force.getOrElse(false), keepBranches.getOrElse(false))
		}
		logger.lifecycle("View destroyed: {}", target.absolutePath)
	}
}
