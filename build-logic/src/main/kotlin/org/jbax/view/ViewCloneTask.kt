package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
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
		val argsUsage = "--source-view=<name|path> --slug=<slug> [--branch=<name>] [--base=<rev>] [--profile=<name>] [--lock-profile] [--views-root=<dir>]"
		val sourceValue = sourceView.text ?: currentView(taskProjectDir)?.path
			?: fail("${viewUsage("viewClone", argsUsage)}\n${availableLine("Shared views", availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		val slugValue = requireSlugOption(slug, "viewClone", argsUsage)
		val explicitBranch = branch.text?.also(::validateBranchName)
		val source = resolvePath(root, sourceValue)
		val target = root / slugValue
		if (!source.viewManifestFile.isFile) fail("Not a shared plain view: $source\n${availableLine("Shared views", availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		val sourceViewProps = readPropertiesFile(source.viewPropsFile)
		val profileSelection = resolveProfileOptions(profile, lockProfile, sourceViewProps)
		if (target.exists()) fail("Clone already exists: $target")
		val manifest = ViewManifest.read(source)
		manifest.requireKind(ReactorViewKind.SHARED, source)
		val sourceModules = manifest.modulesDir?.ifDir() ?: fail("Source modulesDir missing: ${manifest.modulesDir}")
		val plan = planReactorModules(discoverReactorModules(sourceModules, taskConfig.ignoredDirs()), slugValue, manifest.targets, manifest.mode ?: ReactorViewPlanner.MODE_DEPENDENCIES)
		val planKind = plan.participants.associate { it.name to it.kind }
		val privateSources = discoverPrivateTestRepos(taskRootDir, taskConfig, plan.modules.associateWith { sourceModules / it }, logger)
		val stamp = LocalDateTime.now().format(CLONE_STAMP_FORMAT)
		val targetBranch = explicitBranch ?: "view/$stamp-$slugValue"
		val sourceParticipants = manifest.participants.associateBy { it.name }
		val created = mutableListOf<Pair<File, File>>()
		val createdBranches = mutableListOf<File>()
		val cloneParticipants = mutableListOf<JsonDocument>()
		var hasNestedBuild = false

		fun addParticipantWorktree(name: String, kind: String, repo: File, worktree: File, label: String, module: String? = null) {
			val git = GitRepo(repo)
			if (!git.isGitRepo()) fail("$label is not a Git repository: $repo")
			val participantBase = git.resolveBase(base.orNull)
			if (explicitBranch != null && git.branchExists(targetBranch)) {
				git.addWorktree(worktree, targetBranch)
				created += repo to worktree
			} else {
				git.addWorktree(worktree, participantBase, newBranch = targetBranch)
				created += repo to worktree
				createdBranches += repo
			}
			if (kind == ViewParticipant.KIND_NESTED_BUILD) hasNestedBuild = true
			cloneParticipants += participantJson(name, kind, repo, worktree, base = participantBase, branch = targetBranch, module = module)
		}

		try {
			copyBuildDefinition(source, target, BUILD_DEF_FILES)
			target.modulesDir.ensureDir()
			plan.modules.forEach { module ->
				val sourceParticipant = sourceParticipants[module]
				addParticipantWorktree(module, planKind[module] ?: sourceParticipant?.kind ?: ViewParticipant.KIND_MODULE, sourceParticipant?.repo ?: (sourceModules / module), target.modulesDir / module, "Participant")
			}
			if (privateSources.isNotEmpty()) target.testsDir.ensureDir()
			privateSources.forEach { (module, tests) ->
				addParticipantWorktree(tests.name, ViewParticipant.KIND_PRIVATE_TESTS, tests, target.testsDir / tests.name, "Private test participant", module)
			}
			writeProperties(sourceViewProps, target, manifest, slugValue, stamp, targetBranch, privateSources.isNotEmpty(), profileSelection)
			rewriteRefreshHook(root, source, target, slugValue)
			if (hasNestedBuild) wireNestedBuildScaffold(target, taskConfig.buildDir, copyFromTarget = true)
			writeManifest(target, JsonDocument.create()
				.set(FIELD_SCHEMA, 1)
				.set(FIELD_KIND, ReactorViewKind.WORKTREE.id)
				.set(FIELD_VIEW, slugValue)
				.set(FIELD_SOURCE_VIEW, manifest.view)
				.set(FIELD_TARGETS, manifest.targets)
				.set(FIELD_MODE, manifest.mode)
				.set(FIELD_MODULES_DIR, target.modulesDir.path)
				.set(FIELD_REACTOR_MODULES_DIR, sourceModules.path)
				.set(FIELD_MODULES, plan.modules)
				.set(FIELD_ORDER, plan.order)
				.set(FIELD_CYCLES, plan.cycles)
				.set(FIELD_PLAN_HASH, plan.planHash)
				.set(FIELD_BRANCH, targetBranch)
				.set(FIELD_TIMESTAMP, stamp)
				.set(FIELD_CREATED_AT, OffsetDateTime.now().toString())
				.set(FIELD_PARTICIPANTS, cloneParticipants)
				.set(FIELD_RETIRED, emptyList<String>())
				.set(FIELD_RETIRED_PARTICIPANTS, emptyList<Map<String, Any?>>()))
			logger.lifecycle("View clone ready: {}", target.absolutePath)
			logger.lifecycle("Branch: {}", targetBranch)
		} catch (e: Exception) {
			rollbackWorktrees(created, target, root, slugValue, createdBranches, targetBranch)
			throw e
		}
	}

	private fun writeProperties(sourceViewProps: Map<String, String>, target: File, manifest: ViewManifest, slugValue: String, stamp: String, branch: String, hasPrivateTests: Boolean, profileSelection: ViewProfileSelection) {
		val props = linkedMapOf(
			ReactorConfig.KEY_NAME to "$slugValue-view",
			ReactorConfig.KEY_VIEW to manifest.targets.csv(","),
			ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.WORKTREE.id,
			ReactorConfig.KEY_MODULES_DIR to target.modulesDir.unixPath,
			ReactorConfig.KEY_VIEW_BRANCH to branch,
			ReactorConfig.KEY_VERSION_QUALIFIER to "$stamp-$slugValue"
		).apply {
			if (manifest.mode == ReactorViewPlanner.MODE_DEPENDENTS) put(ReactorConfig.KEY_VIEW_DEPENDENTS, "true")
			if (hasPrivateTests) put(ReactorConfig.KEY_PRIVATE_TEST_ROOT, ReactorConfig.DIR_TESTS)
			val extDirs = extensionDirectories(taskRootDir, taskConfig.allValues()).map { it.canonicalFile.unixPath }.ifEmpty { parseCsvList(sourceViewProps[ReactorConfig.KEY_EXTENSIONS_DIR].orEmpty()) }
			if (extDirs.isNotEmpty()) put(ReactorConfig.KEY_EXTENSIONS_DIR, extDirs.csv(","))
			if (profileSelection.profile != null) put(ReactorConfig.KEY_PROFILE, profileSelection.profile)
			if (profileSelection.locked) put(ReactorConfig.KEY_PROFILE_LOCK, "true")
		}
		writeProperties(target, props)
	}

	companion object {
		private val CLONE_STAMP_FORMAT = DateTimeFormatter.ofPattern("yyMMddHHmm")
	}
}
