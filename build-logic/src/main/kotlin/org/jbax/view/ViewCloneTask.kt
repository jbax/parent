package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*
import java.time.*
import java.time.format.*

/// Creates a worktree clone from a shared plain view.
abstract class ViewCloneTask : ViewTask() {
	@get:Input @get:Optional abstract val sourceView: Property<String>
	@get:Input @get:Optional abstract val slug: Property<String>
	@get:Input @get:Optional abstract val base: Property<String>
	@get:Input @get:Optional abstract val branch: Property<String>
	@get:Input @get:Optional abstract val profile: Property<String>
	@get:Input @get:Optional abstract val lockProfile: Property<Boolean>

	@Option(option = "source-view", description = "Shared plain view directory or absolute path.")
	fun setSourceOption(value: String) { sourceView.set(value) }
	@Option(option = "slug", description = "Clone directory slug.")
	fun setSlugOption(value: String) { slug.set(value) }
	@Option(option = "base", description = "Optional base revision for all participants.")
	fun setBaseOption(value: String) { base.set(value) }
	@Option(option = "branch", description = "Optional Git branch name for all participants (defaults to view/<timestamp>-<slug>).")
	fun setBranchOption(value: String) { branch.set(value) }
	@Option(option = "profile", description = "Optional default reactor profile for this clone (written as reactor.profile in gradle.view.properties).")
	fun setProfileOption(value: String) { profile.set(value) }
	@Option(option = "lock-profile", description = "Lock the clone's default profile against CLI overrides and direct test bypasses (reactor.profile.lock=true).")
	fun setLockProfileOption(value: Boolean) { lockProfile.set(value) }

	@TaskAction
	fun cloneView() {
		val root = resolvedViewsRoot()
		withMergeLock(root) { cloneInto(root) }
	}

	private fun cloneInto(root: File) {
		val usage = ViewSupport.usage("viewClone", "--source-view=<name|path> --slug=<slug> [--branch=<name>] [--base=<rev>] [--profile=<name>] [--lock-profile] [--views-root=<dir>]")
		val sourceValue = sourceView.orNull?.takeIf { it.isNotBlank() }
			?: ViewSupport.currentView(taskProjectDir)?.path
			?: throw GradleException("$usage\n${ViewSupport.availableLine("Shared views", ViewSupport.availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		val slugValue = slug.orNull?.takeIf { it.isNotBlank() } ?: throw GradleException(usage)
		ViewSupport.validateSlug(slugValue)
		val explicitBranch = branch.orNull?.trim()?.takeIf { it.isNotEmpty() }
		if (explicitBranch != null) ViewSupport.validateBranchName(explicitBranch)
		val source = resolvePath(root, sourceValue)
		val target = File(root, slugValue)
		if (!File(source, ReactorConfig.FILE_VIEW_MANIFEST).isFile) {
			throw GradleException("Not a shared plain view: $source\n${ViewSupport.availableLine("Shared views", ViewSupport.availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		}
		val sourceViewProps = readPropertiesFile(File(source, ReactorConfig.FILE_VIEW_PROPS))
		val profileSelection = resolveViewProfileSettings(
			rootDir = taskRootDir,
			configValues = taskConfig.allValues(),
			explicitProfileRaw = profile.orNull,
			explicitLock = lockProfile.orNull,
			inheritedProps = sourceViewProps
		)
		if (target.exists()) throw GradleException("Clone already exists: $target")
		val manifest = ViewManifest.read(source)
		manifest.requireKind(ReactorViewKind.SHARED, source)
		val sourceModules = manifest.modulesDir?.takeIf { it.isDirectory }
			?: throw GradleException("Source modulesDir missing: ${manifest.modulesDir}")
		val plan = planReactorModules(
			moduleDirs = discoverReactorModules(sourceModules, taskConfig.ignoredDirs()),
			view = slugValue,
			targets = manifest.targets,
			mode = manifest.mode ?: ReactorViewPlanner.MODE_DEPENDENCIES
		)
		val planKind = plan.participants.associate { it.name to it.kind }
		val privateSources = plan.modules.mapNotNull { module ->
			privateTestDirectoryFor(taskRootDir, taskConfig, module, File(sourceModules, module), logger)
				?.takeIf { GitRepo(it).isGitRepo() }?.let { module to it }
		}
		val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyMMddHHmm"))
		val targetBranch = explicitBranch ?: "view/$stamp-$slugValue"
		val sourceParticipants = manifest.participants.associateBy { it.name }
		val created = mutableListOf<Pair<File, File>>()
		val createdBranches = mutableListOf<File>()
		val cloneParticipants = mutableListOf<Map<String, Any?>>()

		fun addParticipantWorktree(repo: File, worktree: File, label: String, extra: Map<String, Any?>) {
			val git = GitRepo(repo)
			if (!git.isGitRepo()) throw GradleException("$label is not a Git repository: $repo")
			val participantBase = git.resolveBase(base.orNull)
			if (explicitBranch != null && git.branchExists(targetBranch)) {
				git.run("worktree", "add", worktree.path, targetBranch)
				created += repo to worktree
			} else {
				git.run("worktree", "add", "-b", targetBranch, worktree.path, participantBase)
				created += repo to worktree
				createdBranches += repo
			}
			cloneParticipants += extra + mapOf(
				ViewParticipant.FIELD_REPO to repo.path, ViewParticipant.FIELD_WORKTREE to worktree.path,
				ViewParticipant.FIELD_BASE to participantBase, ViewParticipant.FIELD_BRANCH to targetBranch
			)
		}

		try {
			ViewSupport.copyBuildDefinition(source, target, listOf(ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS, ReactorConfig.FILE_GRADLE_PROPS))
			Files.createDirectories(File(target, ReactorConfig.DIR_MODULES).toPath())
			plan.modules.forEach { module ->
				val sourceParticipant = sourceParticipants[module]
				val repo = sourceParticipant?.repo ?: File(sourceModules, module)
				addParticipantWorktree(
					repo = repo,
					worktree = File(target, "${ReactorConfig.DIR_MODULES}/$module"),
					label = "Participant",
					extra = mapOf(
						ViewParticipant.FIELD_NAME to module,
						ViewParticipant.FIELD_KIND to (planKind[module] ?: sourceParticipant?.kind ?: ViewParticipant.KIND_MODULE)
					)
				)
			}
			if (privateSources.isNotEmpty()) Files.createDirectories(File(target, ReactorConfig.DIR_TESTS).toPath())
			privateSources.forEach { (module, tests) ->
				addParticipantWorktree(
					repo = tests,
					worktree = File(target, "${ReactorConfig.DIR_TESTS}/${tests.name}"),
					label = "Private test participant",
					extra = mapOf(
						ViewParticipant.FIELD_NAME to tests.name,
						ViewParticipant.FIELD_KIND to ViewParticipant.KIND_PRIVATE_TESTS,
						ViewParticipant.FIELD_MODULE to module
					)
				)
			}
			writeProperties(sourceViewProps, target, manifest, slugValue, stamp, targetBranch, cloneParticipants, profileSelection)
			ViewSupport.rewriteRefreshHook(root, source, target, slugValue)
			if (cloneParticipants.any { it[ViewParticipant.FIELD_KIND] == ViewParticipant.KIND_NESTED_BUILD }) {
				val buildDirName = taskConfig.value(ReactorConfig.KEY_BUILD_DIR, ReactorConfig.DEFAULT_BUILD_DIR)
				ViewSupport.copyBuildDefinition(target, File(target, ViewSupport.DIR_PARENT_SCAFFOLD), listOf(ReactorConfig.FILE_GRADLE_PROPS), listOf(ReactorConfig.DIR_GRADLE))
				ViewSupport.linkScaffoldBuildLogic(target)
				ViewSupport.linkOrCopyParentScaffold(target, buildDirName)
				ViewSupport.pointViewAtScaffoldBuildLogic(target, buildDirName)
			}
			ViewSupport.writeManifest(
				target,
				JsonDocument.create()
					.set(ViewManifest.FIELD_SCHEMA, 1)
					.set(ViewManifest.FIELD_KIND, ReactorViewKind.WORKTREE.id)
					.set(ViewManifest.FIELD_VIEW, slugValue)
					.set(ViewManifest.FIELD_SOURCE_VIEW, manifest.view)
					.set(ViewManifest.FIELD_TARGETS, manifest.targets)
					.set(ViewManifest.FIELD_MODE, manifest.mode)
					.set(ViewManifest.FIELD_MODULES_DIR, File(target, ReactorConfig.DIR_MODULES).path)
					.set(ViewManifest.FIELD_REACTOR_MODULES_DIR, sourceModules.path)
					.set(ViewManifest.FIELD_MODULES, plan.modules)
					.set(ViewManifest.FIELD_ORDER, plan.order)
					.set(ViewManifest.FIELD_CYCLES, plan.cycles)
					.set(ViewManifest.FIELD_PLAN_HASH, plan.planHash)
					.set(ViewManifest.FIELD_BRANCH, targetBranch)
					.set(ViewManifest.FIELD_TIMESTAMP, stamp)
					.set(ViewManifest.FIELD_CREATED_AT, OffsetDateTime.now().toString())
					.set(ViewManifest.FIELD_PARTICIPANTS, cloneParticipants)
					.set(ViewManifest.FIELD_RETIRED, emptyList<String>())
					.set(ViewManifest.FIELD_RETIRED_PARTICIPANTS, emptyList<Map<String, Any?>>())
			)
			logger.lifecycle("View clone ready: {}", target.absolutePath)
			logger.lifecycle("Branch: {}", targetBranch)
		} catch (e: Exception) {
			ViewSupport.rollbackWorktrees(created, target, root, slugValue, createdBranches, targetBranch)
			throw e
		}
	}

	private fun writeProperties(
		sourceViewProps: Map<String, String>,
		target: File,
		manifest: ViewManifest,
		slugValue: String,
		stamp: String,
		branch: String,
		participants: List<Map<String, Any?>>,
		profileSelection: ViewProfileSelection
	) {
		val props = linkedMapOf(
			ReactorConfig.KEY_NAME to "$slugValue-view",
			ReactorConfig.KEY_VIEW to manifest.targets.joinToString(","),
			ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.WORKTREE.id,
			ReactorConfig.KEY_MODULES_DIR to File(target, ReactorConfig.DIR_MODULES).invariantSeparatorsPath,
			ReactorConfig.KEY_VIEW_BRANCH to branch,
			ReactorConfig.KEY_VERSION_QUALIFIER to "$stamp-$slugValue"
		).apply {
			if (manifest.mode == ReactorViewPlanner.MODE_DEPENDENTS) put(ReactorConfig.KEY_VIEW_DEPENDENTS, "true")
			if (participants.any { it[ViewParticipant.FIELD_KIND] == ViewParticipant.KIND_PRIVATE_TESTS }) put(ReactorConfig.KEY_PRIVATE_TEST_ROOT, ReactorConfig.DIR_TESTS)
			val extDirs = resolvedExtensionsDirs(taskRootDir, taskConfig).map { it.canonicalFile.invariantSeparatorsPath }
				.ifEmpty { parseCsvList(sourceViewProps[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty()) }
			if (extDirs.isNotEmpty()) put(ReactorConfig.KEY_EXTENSIONS_DIR, extDirs.joinToString(","))
			if (profileSelection.profile != null) put(ReactorConfig.KEY_PROFILE, profileSelection.profile)
			if (profileSelection.locked) put(ReactorConfig.KEY_PROFILE_LOCK, "true")
		}
		ViewSupport.writeProperties(target, props)
	}
}
