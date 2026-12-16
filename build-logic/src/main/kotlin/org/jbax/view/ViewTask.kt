package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.nio.file.*

/// Resolved execution target for tasks that operate on either a pure Git worktree session or a `.view.json` reactor view.
internal sealed interface ResolvedViewTarget {
	data class Session(val context: ResolvedSessionContext) : ResolvedViewTarget
	data class ReactorView(val dir: File) : ResolvedViewTarget
}

/// Shared base task for all reactor view and Git session operations owning `--views-root`, `--caller-dir`, slug validation, and locking.
abstract class ViewTask : DefaultTask() {
	@get:Input @get:Optional abstract val viewsRoot: Property<String>
	@get:Input @get:Optional abstract val callerDir: Property<String>

	@get:Internal protected val taskRootDir: File = project.rootDir
	@get:Internal protected val taskProjectDir: File = project.projectDir
	@get:Internal protected val taskConfig: ReactorConfig = project.getReactorConfig()
	@get:Internal protected val taskModulesRoot: File = project.reactorModulesRoot()

	@Option(option = "views-root", description = "Directory that holds generated views and sessions.")
	fun setViewsRootOption(value: String) { viewsRoot.set(value) }
	@Option(option = "caller-dir", description = "Caller working directory used to resolve relative CLI paths and infer context.")
	fun setCallerDirOption(value: String) { callerDir.set(value) }

	protected fun explicitCallerDir(): File? = callerDir.text?.let { File(expandHomePath(it)) }
	protected fun callerBaseDir(): File = explicitCallerDir()?.canonicalFile ?: taskRootDir
	protected fun callerOrProjectView(): File? = explicitCallerDir()?.let(::findEnclosingView) ?: currentView(taskProjectDir)

	protected fun resolvedViewsRoot(): File {
		val override = viewsRoot.text
		if (override != null) {
			val caller = explicitCallerDir()
			if (caller != null) return resolvePath(caller, override)
			return viewsRoot(taskRootDir, taskConfig, override)
		}
		System.getenv("GIT_VIEW_ROOT").trimmedOrNull()?.let { envRoot ->
			return resolvePath(callerBaseDir(), envRoot)
		}
		return viewsRoot(taskRootDir, taskConfig, null)
	}
	protected fun withMergeLock(root: File, action: () -> Unit) = withLock(root, ReactorConfig.LOCK_MERGE, action)

	protected fun requireSlugOption(prop: Property<String>, taskName: String, argsUsage: String): String =
		prop.requireText(viewUsage(taskName, argsUsage)).also(::validateSlug)

	internal fun resolveProfileOptions(profile: Property<String>, lockProfile: Property<Boolean>, inheritedProps: Map<String, String>): ViewProfileSelection =
		resolveViewProfileSettings(taskRootDir, taskConfig.allValues(), profile.orNull, lockProfile.orNull, inheritedProps)

	internal fun MutableMap<String, String>.applySharedViewSettings(
		profileSelection: ViewProfileSelection,
		fallbackProps: Map<String, String> = emptyMap(),
		preserved: Map<String, String> = emptyMap()
	) {
		val extDirs = extensionDirectories(taskRootDir, taskConfig.allValues())
			.map { it.canonicalFile.unixPath }
			.ifEmpty { parseCsvList(fallbackProps[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty()) }
		if (extDirs.isNotEmpty()) put(ReactorConfig.KEY_EXTENSIONS_DIR, extDirs.csv(","))
		val explicitCatalog = taskConfig[ReactorConfig.KEY_CATALOG_FILE]?.let { resolvePath(taskRootDir, it).canonicalFile.unixPath }
			?: fallbackProps.trimmed(ReactorConfig.KEY_CATALOG_FILE)
		if (explicitCatalog != null) put(ReactorConfig.KEY_CATALOG_FILE, explicitCatalog)
		putAll(preserved)
		if (profileSelection.profile != null) put(ReactorConfig.KEY_PROFILE, profileSelection.profile) else remove(ReactorConfig.KEY_PROFILE)
		if (profileSelection.locked) put(ReactorConfig.KEY_PROFILE_LOCK, "true") else remove(ReactorConfig.KEY_PROFILE_LOCK)
	}
}

/// Shared base task for operations targeting an existing view directory via `--view` or a session via `--session`.
abstract class TargetViewTask : ViewTask() {
	@get:Input @get:Optional abstract val view: Property<String>
	@get:Input @get:Optional abstract val target: Property<String>
	@get:Input @get:Optional abstract val session: Property<String>
	@get:Input @get:Optional abstract val batch: Property<String>

	@Option(option = "view", description = "View directory name or absolute path.")
	fun setViewOption(value: String) { view.set(value) }
	@Option(option = "target", description = "External target Git repository directory.")
	fun setTargetOption(value: String) { target.set(value) }
	@Option(option = "session", description = "Worktree session name or directory.")
	fun setSessionOption(value: String) { session.set(value) }
	@Option(option = "batch", description = "Single batch name inside a worktree session.")
	fun setBatchOption(value: String) { batch.set(value) }

	internal fun resolveViewOrSession(
		root: File,
		taskName: String,
		argsUsage: String,
		availableLabel: String = "Worktree views",
		kinds: Set<ReactorViewKind> = setOf(ReactorViewKind.WORKTREE),
		inferSlotFromCwd: Boolean = false,
		fallbackToLatest: Boolean = false
	): ResolvedViewTarget {
		WorktreeSessionEngine.resolveSessionContextOrNull(
			viewsRoot = root,
			callerDir = explicitCallerDir(),
			sessionOpt = session.orNull,
			viewOpt = view.orNull,
			batchOpt = batch.orNull,
			targetOpt = target.orNull,
			inferSlotFromCwd = inferSlotFromCwd,
			taskName = taskName
		)?.let { return ResolvedViewTarget.Session(it) }

		if (fallbackToLatest && view.text == null && callerOrProjectView() == null) {
			ViewListTask.scanViews(root).firstOrNull()?.takeIf { it.kind == WorktreeSessionManifest.KIND_GIT_SESSION }?.let { newest ->
				return ResolvedViewTarget.Session(ResolvedSessionContext(File(newest.path), null))
			}
		}
		return ResolvedViewTarget.ReactorView(resolveTargetView(root, taskName, argsUsage, availableLabel, kinds, fallbackToLatest))
	}

	protected fun resolveWorktreeView(root: File, taskName: String, argsUsage: String): File =
		resolveTargetView(root, taskName, argsUsage, "Worktree views", setOf(ReactorViewKind.WORKTREE))

	internal fun withLockedWorktreeView(root: File, target: File, action: (root: File, target: File, manifest: ViewManifest) -> Unit) {
		withMergeLock(root) {
			val manifest = ViewManifest.read(target)
			manifest.requireKind(ReactorViewKind.WORKTREE, target)
			action(root, target, manifest)
		}
	}

	internal fun withLockedWorktreeView(taskName: String, argsUsage: String, action: (root: File, target: File, manifest: ViewManifest) -> Unit) {
		val root = resolvedViewsRoot()
		val target = resolveWorktreeView(root, taskName, argsUsage)
		withLockedWorktreeView(root, target, action)
	}

	internal fun escalate(
		manifest: ViewManifest,
		target: File,
		operation: String,
		conflicts: List<ConflictModuleDetail>,
		recoverySteps: List<String>,
		summary: String,
		headline: String,
		atomicRollback: Boolean = false,
		autoSyncAttempted: Boolean = false,
		rolledBackModules: List<String> = emptyList(),
		pushedModules: List<String> = emptyList(),
		includeRecoverySteps: Boolean = true,
		trailingDetail: String? = null
	): Nothing = ViewEscalationNotifier.escalate(
		taskConfig, taskRootDir, logger,
		ConflictReport(manifest.view, target, operation, manifest.branch, conflicts, recoverySteps, summary, atomicRollback, autoSyncAttempted, rolledBackModules, pushedModules),
		headline, includeRecoverySteps, trailingDetail
	)

	internal fun escalateRemovedRepos(manifest: ViewManifest, target: File, operation: String, inspected: List<Triple<ViewParticipant, RemovedRepoState, File?>>, summary: String, headline: String, includeReplayStep: Boolean = false, atomicRollback: Boolean = false, autoSyncAttempted: Boolean = false): Nothing =
		escalate(manifest, target, operation, buildRemovedRepoConflictDetails(manifest, inspected), removedRepoRecoverySteps(target, manifest, inspected, includeReplayStep), summary, headline, atomicRollback, autoSyncAttempted)

	protected fun resolveTargetView(root: File, taskName: String, argsUsage: String, availableLabel: String, kinds: Set<ReactorViewKind>, fallbackToLatest: Boolean = false): File {
		val value = view.text
			?: callerOrProjectView()?.path
			?: (if (fallbackToLatest) availableViews(root, kinds).firstOrNull() else null)
			?: fail(if (fallbackToLatest) viewUsage(taskName, argsUsage) else "${viewUsage(taskName, argsUsage)}\n${availableLine(availableLabel, availableViews(root, kinds))}")
		return resolvePath(root, value)
	}
}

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
		when (val resolved = resolveViewOrSession(root, "viewDestroy", "[--view=<name|path>] [--force] [--keep-branches]", "Views", setOf(ReactorViewKind.WORKTREE, ReactorViewKind.RELEASE_TAG))) {
			is ResolvedViewTarget.Session -> {
				withMergeLock(root) { WorktreeSessionEngine.destroySession(resolved.context.sessionDir, force.isTrue, keepBranches.isTrue, logger) }
				logger.lifecycle("View session destroyed: {}", resolved.context.sessionDir.absolutePath)
			}
			is ResolvedViewTarget.ReactorView -> {
				withMergeLock(root) { destroyView(resolved.dir, force.isTrue, keepBranches.isTrue) }
				logger.lifecycle("View destroyed: {}", resolved.dir.absolutePath)
			}
		}
	}
}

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
		val usage = "--module=<name> [--view=<name|path>] [--base=<branch>]"
		val moduleName = requireSlugOption(module, "viewAddModule", usage)
		withLockedWorktreeView("viewAddModule", usage) { _, target, manifest ->
			if (manifest.participants.any { it.name == moduleName }) fail("Module '$moduleName' is already a participant in view '${manifest.view}'")
			val reactorModulesDir = manifest.resolvedReactorModulesDir() ?: fail("Cannot determine reactor modules directory for view '${manifest.view}'")
			val targetReactorRepo = reactorModulesDir / moduleName
			if (targetReactorRepo.exists()) fail("Module '$moduleName' already exists in the reactor at ${targetReactorRepo.absolutePath}; use viewSync --attach-new instead")

			val worktreeDir = (manifest.modulesDir ?: target.modulesDir).ensureDir() / moduleName
			if (!worktreeDir.exists()) {
				(worktreeDir / "src/main/java").ensureDir()
				(worktreeDir / ReactorConfig.DIR_TEST_JAVA).ensureDir()
				worktreeDir.buildFile.writeUtf8("plugins { id(\"org.jbax.internal-conventions\") }\n")
				worktreeDir.settingsFile.writeUtf8("rootProject.name = \"$moduleName\"\n")
			}

			val branch = manifest.branch.trimmedOrNull() ?: fail("View manifest at $target has no branch")
			val git = GitRepo(worktreeDir)
			if (!git.isGitRepo()) git.run("init", "-b", branch)
			else {
				git.requireNoInProgressOperation(moduleName)
				git.switchOrCreateBranch(branch)
			}

			val existingBases = manifest.participants.filterNot { it.isCloneAdded() }.map { it.base }.distinct()
			val targetBase = base.text ?: existingBases.singleOrNull()
				?: fail("Cannot determine target reactor base branch for '$moduleName' (existing reactor participants have bases: ${existingBases.ifEmpty { listOf("none") }.csv()}). Pass --base=<branch> explicitly.")
			val newParticipant = ViewParticipant(
				name = moduleName,
				kind = ViewParticipant.KIND_MODULE,
				origin = ViewParticipant.ORIGIN_CLONE_ADDED,
				repo = targetReactorRepo,
				worktree = worktreeDir,
				baseRef = targetBase,
				branch = branch
			)
			manifest.copy(
				reactorModulesDir = reactorModulesDir,
				targets = (manifest.targets + moduleName).distinct(),
				modules = (manifest.modules + moduleName).distinct(),
				order = (manifest.order + moduleName).distinct(),
				participants = manifest.participants + newParticipant,
				retired = manifest.retired.filterNot { it == moduleName },
				retiredParticipants = manifest.retiredParticipants.filterNot { it.name == moduleName }
			).save(target, updateSeeds = true)
			logger.lifecycle("Added clone module '{}' to view '{}' on branch {} (promotes to {} [{}])", moduleName, manifest.view, branch, targetReactorRepo.path, targetBase)
		}
	}
}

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
		val usage = "--module=<name> [--view=<name|path>] [--force]"
		val moduleName = requireSlugOption(module, "viewRetireModule", usage)
		withLockedWorktreeView("viewRetireModule", usage) { _, target, manifest ->
			val participant = manifest.participants.firstOrNull { it.name == moduleName && !it.isPrivateTests }
				?: fail("Module '$moduleName' is not an active participant in view '${manifest.view}'")
			val toRetire = listOf(participant) + manifest.participants.filter { it.isPrivateTests && it.module == moduleName }

			if (!force.isTrue) {
				requireSafeToRemoveWorktrees(manifest, toRetire.mapNotNull { p -> p.worktree?.ifDir()?.let { p to it } }, "retire") { p, _ -> "'${p.name}'" }
			}

			val worktrees = toRetire.mapNotNull { p ->
				val wt = p.worktree ?: return@mapNotNull null
				if (!p.isCloneAdded() && p.repo.isDirectory) p.repo to wt else { wt.deleteTree(); null }
			}
			val branches = if (manifest.branch.isNotBlank()) {
				toRetire.filter { !it.isCloneAdded() && it.repo.isDirectory }.map { it.repo to manifest.branch }
			} else emptyList()
			GitWorktreeOps.cleanupWorktrees(worktrees, branches, forceDeleteBranches = false)

			val retiredNames = toRetire.names().toSet()
			manifest.removeParticipants(target, retiredNames) { updated ->
				if (participant.isCloneAdded()) updated
				else updated.copy(
					retired = (manifest.retired + moduleName).distinct(),
					retiredParticipants = manifest.retiredParticipants.filterNot { it.name in retiredNames } + toRetire
				)
			}
			if (participant.isCloneAdded()) logger.lifecycle("Removed clone-added module '{}' from view '{}'", moduleName, manifest.view)
			else logger.lifecycle("Retired module '{}' in view '{}' (will archive reactor repo on viewMerge --allow-retire)", moduleName, manifest.view)
		}
	}
}

/// Renames a worktree clone while preserving its timestamp and lane.
abstract class ViewRenameTask : TargetViewTask() {
	@get:Input @get:Optional abstract val newSlug: Property<String>

	@Option(option = "new-slug", description = "New clone slug.")
	fun setNewSlugOption(value: String) { newSlug.set(value) }

	@TaskAction
	fun renameView() {
		val usage = "--new-slug=<slug> [--view=<name|path>]"
		val slug = requireSlugOption(newSlug, "viewRename", usage)
		withLockedWorktreeView("viewRename", usage) { root, old, manifest ->
			val target = root / slug
			if (!old.isDirectory) fail("Clone does not exist: $old")
			target.requireAbsent("Target")
			val newBranch = "view/${manifest.timestamp}-$slug"
			manifest.participants.forEach { p ->
				val branchGit = if (p.isCloneAdded()) GitRepo(p.worktreeUnder(old)) else p.repoGit()
				if (branchGit.branchExists(newBranch)) fail("Branch $newBranch already exists in ${branchGit.dir}")
			}
			if (!manifest.isMonorepo()) target.modulesDir.ensureDir() else target.ensureDir()
			if (manifest.participants.any { it.kind == ViewParticipant.KIND_PRIVATE_TESTS }) target.testsDir.ensureDir()
			val moved = mutableListOf<Triple<ViewParticipant, File, File>>()
			try {
				manifest.participants.forEach { p ->
					val oldWorktree = p.worktreeUnder(old)
					val newWorktree = p.worktreeUnder(target)
					if (p.isCloneAdded()) Files.move(oldWorktree.toPath(), newWorktree.toPath()) else p.repoGit().moveWorktree(oldWorktree, newWorktree)
					moved += Triple(p, oldWorktree, newWorktree)
					GitRepo(newWorktree).renameCurrentBranch(newBranch)
				}
				copyParentScaffoldLink(old, target, taskConfig.buildDir)
				val targetModulesDir = manifest.modulesDir?.let { oldMods ->
					val rel = oldMods.canonicalFile.invariantRelativePath(old.canonicalFile)
					if (rel != oldMods.canonicalFile.unixPath) target / rel else target.modulesDir
				} ?: target.modulesDir
				Files.list(old.toPath()).use { stream ->
					stream.filter { it.fileName.toString() !in setOf(ReactorConfig.DIR_MODULES, ReactorConfig.DIR_TESTS, "repo") }.forEach { path ->
						val dest = target / old.toPath().relativize(path).toString()
						if (Files.isDirectory(path)) copyTree(path.toFile(), dest) else path.toFile().copyFileTo(dest)
					}
				}
				target.viewPropsFile.ifFile()?.let { props ->
					editPropertiesFile(props) {
						setProperty(ReactorConfig.KEY_MODULES_DIR, targetModulesDir.unixPath)
						setProperty(ReactorConfig.KEY_VIEW_BRANCH, newBranch)
						setProperty(ReactorConfig.KEY_VERSION_QUALIFIER, "${manifest.timestamp}-$slug")
						setProperty(ReactorConfig.KEY_NAME, "$slug-view")
					}
				}
				manifest.copy(
					view = slug,
					branch = newBranch,
					modulesDir = targetModulesDir,
					participants = manifest.participants.map { p -> p.copy(worktree = p.worktreeUnder(target), branch = newBranch) }
				).save(target)
				manifest.participants.forEach { p ->
					val movedDir = p.worktreeUnder(target)
					if (p.isCloneAdded()) {
						if (!movedDir.isDirectory || GitRepo(movedDir).branch() != newBranch) fail("Moved clone-added module ${p.name} is not on $newBranch at $movedDir")
					} else if (!p.repoGit().run("worktree", "list").contains(movedDir.canonicalPath)) fail("Worktree move not visible in ${p.repo}")
				}
				old.deleteTree()
			} catch (e: Exception) {
				moved.reversed().forEach { (p, oldWorktree, newWorktree) ->
					if (p.isCloneAdded()) runCatching { Files.move(newWorktree.toPath(), oldWorktree.toPath()) }
					else p.repoGit().moveWorktreeOrNull(newWorktree, oldWorktree)
					GitRepo(oldWorktree).renameCurrentBranchOrNull(manifest.branch)
					if (!p.isCloneAdded()) p.repoGit().pruneWorktrees()
				}
				target.deleteTree()
				throw e
			}
			logger.lifecycle("renamed {} -> {}; branch {}", old.absolutePath, target.absolutePath, newBranch)
		}
	}
}
