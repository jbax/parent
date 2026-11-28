package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*

/// Shared base task for all reactor view operations owning `--views-root` and locking.
abstract class ViewTask : DefaultTask() {
	@get:Input @get:Optional abstract val viewsRoot: Property<String>

	@get:Internal protected val taskRootDir: File = project.rootDir
	@get:Internal protected val taskProjectDir: File = project.projectDir
	@get:Internal protected val taskConfig: ReactorConfig = project.getReactorConfig()
	@get:Internal protected val taskModulesRoot: File = project.reactorModulesRoot()
	@get:Internal protected val taskSubprojectNames: List<String> = project.subprojects.map { it.name }.sorted()

	@Option(option = "views-root", description = "Directory that holds generated views.")
	fun setViewsRootOption(value: String) { viewsRoot.set(value) }

	protected fun resolvedViewsRoot(): File = ViewSupport.viewsRoot(taskRootDir, taskConfig, viewsRoot.orNull)

	protected fun withMergeLock(root: File, action: () -> Unit) =
		ViewSupport.withLock(root, ReactorConfig.LOCK_MERGE, action)
}

/// Shared base task for operations targeting an existing view directory via `--view`.
abstract class TargetViewTask : ViewTask() {
	@get:Input @get:Optional abstract val view: Property<String>

	@Option(option = "view", description = "View directory name or absolute path.")
	fun setViewOption(value: String) { view.set(value) }

	protected fun resolveWorktreeView(root: File, taskName: String, argsUsage: String): File =
		resolveTargetView(root, taskName, argsUsage, ViewSupport.LABEL_WORKTREE_VIEWS, setOf(ReactorViewKind.WORKTREE))

	protected fun resolveTargetView(
		root: File,
		taskName: String,
		argsUsage: String,
		availableLabel: String,
		kinds: Set<ReactorViewKind>
	): File {
		val value = view.orNull?.takeIf { it.isNotBlank() }
			?: ViewSupport.currentView(taskProjectDir)?.path
			?: throw GradleException(
				"${ViewSupport.usage(taskName, argsUsage)}\n" +
					ViewSupport.availableLine(availableLabel, ViewSupport.availableViews(root, kinds))
			)
		return resolvePath(root, value)
	}
}
