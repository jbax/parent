package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.time.*

/// Creates a `.view.json` reactor worktree clone from a shared plain view, or provisions a pure Git worktree session
/// for any Git repository, nested subdirectory, or multi-repo directory.
abstract class ViewCloneTask : ViewTask() {
	@get:Input @get:Optional abstract val sourceView: Property<String>
	@get:Input @get:Optional abstract val slug: Property<String>
	@get:Input @get:Optional abstract val base: Property<String>
	@get:Input @get:Optional abstract val branch: Property<String>
	@get:Input @get:Optional abstract val profile: Property<String>
	@get:Input @get:Optional abstract val lockProfile: Property<Boolean>
	@get:Input @get:Optional abstract val target: Property<String>
	@get:Input @get:Optional abstract val session: Property<String>
	@get:Input @get:Optional abstract val batches: Property<String>
	@get:Input @get:Optional abstract val count: Property<String>
	@get:Input @get:Optional abstract val repos: Property<String>
	@get:Input @get:Optional abstract val setupCmd: Property<String>
	@get:Input @get:Optional abstract val verifyCmd: Property<String>
	@get:Input @get:Optional abstract val preMergeCmd: Property<String>

	@Option(option = "source-view", description = "Shared plain reactor view directory or absolute path.")
	fun setSourceOption(value: String) { sourceView.set(value) }
	@Option(option = "slug", description = "Clone directory slug.")
	fun setSlugOption(value: String) { slug.set(value) }
	@Option(option = "base", description = "Optional base local branch or revision for all participants.")
	fun setBaseOption(value: String) { base.set(value) }
	@Option(option = "branch", description = "Optional Git branch name for all participants (defaults to view/<timestamp>-<slug>).")
	fun setBranchOption(value: String) { branch.set(value) }
	@Option(option = "profile", description = "Optional default reactor profile for a reactor clone (written as reactor.profile in gradle.view.properties).")
	fun setProfileOption(value: String) { profile.set(value) }
	@Option(option = "lock-profile", description = "Lock the reactor clone's default profile against CLI overrides and direct test bypasses.")
	fun setLockProfileOption(value: Boolean) { lockProfile.set(value) }
	@Option(option = "target", description = "Target Git repository, subdirectory inside a repo, or multi-repo directory.")
	fun setTargetOption(value: String) { target.set(value) }
	@Option(option = "session", description = "Session directory name for a pure Git worktree session.")
	fun setSessionOption(value: String) { session.set(value) }
	@Option(option = "batches", description = "Comma-separated slot/batch names to provision from the same base commit.")
	fun setBatchesOption(value: String) { batches.set(value) }
	@Option(option = "count", description = "Number of worktree slots (batch-1..batch-K) to provision from the same base commit.")
	fun setCountOption(value: String) { count.set(value) }
	@Option(option = "repos", description = "Optional comma-separated relative child Git repository paths under a multi-repo target directory.")
	fun setReposOption(value: String) { repos.set(value) }
	@Option(option = "setup-cmd", description = "Optional opt-in shell command executed once after creating each worktree slot.")
	fun setSetupCmdOption(value: String) { setupCmd.set(value) }
	@Option(option = "verify-cmd", description = "Optional opt-in shell command executed during viewVerify.")
	fun setVerifyCmdOption(value: String) { verifyCmd.set(value) }
	@Option(option = "pre-merge-cmd", description = "Optional opt-in shell command executed inside the merge transaction before commit.")
	fun setPreMergeCmdOption(value: String) { preMergeCmd.set(value) }

	@TaskAction
	fun cloneView() {
		val root = resolvedViewsRoot()
		withMergeLock(root) { cloneInto(root) }
	}

	private fun cloneInto(root: File) {
		val caller = explicitCallerDir()
		val isSessionRequest = target.text != null || batches.text != null || count.text != null ||
			session.text != null || repos.text != null || setupCmd.text != null ||
			verifyCmd.text != null || preMergeCmd.text != null ||
			(sourceView.text == null && caller != null && findEnclosingView(caller) == null)

		if (isSessionRequest) {
			val targetDir = target.text?.let { resolvePath(callerBaseDir(), it) } ?: caller ?: taskModulesRoot
			val slotNames = WorktreeSessionEngine.resolveSlotNames(batches.text, count.text, slug.text ?: "batch-1")
			WorktreeSessionEngine.createSession(
				SessionCloneRequest(
					viewsRoot = root,
					targetDir = targetDir,
					sessionName = session.text ?: slug.text,
					slots = slotNames,
					explicitRepos = parseCsvList(repos.text.orEmpty()),
					baseBranch = base.text,
					explicitBranch = branch.text,
					setupCmdOverride = setupCmd.text,
					verifyCmdOverride = verifyCmd.text,
					preMergeCmdOverride = preMergeCmd.text
				),
				logger
			)
			return
		}

		cloneReactorSharedView(root)
	}

	/// Existing `.view.json` reactor view-clone scaffolding (kept isolated from generic Git sessions).
	private fun cloneReactorSharedView(root: File) {
		val argsUsage = "--source-view=<name|path> --slug=<slug> [--branch=<name>] [--base=<rev>] [--profile=<name>] [--lock-profile] [--views-root=<dir>]"
		val sourceValue = sourceView.text ?: callerOrProjectView()?.path
			?: fail("${viewUsage("viewClone", argsUsage)}\n${availableLine("Shared views", availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		val slugValue = requireSlugOption(slug, "viewClone", argsUsage)
		val explicitBranch = branch.text?.also(::validateBranchName)
		val source = resolvePath(root, sourceValue)
		val targetDir = root / slugValue
		if (!source.viewManifestFile.isFile) fail("Not a shared plain view: $source\n${availableLine("Shared views", availableViews(root, setOf(ReactorViewKind.SHARED)))}")
		val sourceViewProps = readPropertiesFile(source.viewPropsFile)
		val profileSelection = resolveProfileOptions(profile, lockProfile, sourceViewProps)
		targetDir.requireAbsent("Clone")
		val manifest = ViewManifest.read(source)
		manifest.requireKind(ReactorViewKind.SHARED, source)
		val sourceModules = manifest.modulesDir?.ifDir() ?: fail("Source modulesDir missing: ${manifest.modulesDir}")
		val plan = planReactorModules(discoverReactorModules(sourceModules, taskConfig.ignoredDirs()), slugValue, manifest.targets, manifest.mode ?: ReactorViewPlanner.MODE_DEPENDENCIES, reactorName = taskConfig.baseReactorName)
		val planKind = plan.participants.associate { it.name to it.kind }
		val privateSources = discoverPrivateTestRepos(taskRootDir, taskConfig, plan.modules.associateWith { sourceModules / it }, logger)
		val stamp = LocalDateTime.now().format(VIEW_STAMP_FORMAT)
		val targetBranch = explicitBranch ?: "view/$stamp-$slugValue"
		val sourceParticipants = manifest.participants.associateBy { it.name }
		val cloneParticipants = mutableListOf<ViewParticipant>()
		var hasNestedBuild = false

		val monorepoRoot = if (plan.modules.none { (sourceModules / it).gitDir.exists() }) GitRepo(sourceModules).showTopLevel() else null
		val monorepoSubpath = monorepoRoot?.let { repoRoot ->
			if (sourceModules.canonicalFile == repoRoot) "" else sourceModules.canonicalFile.invariantRelativePath(repoRoot)
		}.orEmpty()
		val effectiveModulesDir = when {
			monorepoRoot == null -> targetDir.modulesDir
			monorepoSubpath.isEmpty() -> targetDir.modulesDir
			else -> targetDir / "repo/$monorepoSubpath"
		}

		val buildDefSource = resolveBuildDefinitionSource(source, sourceViewProps)
		WorktreeProvisioningTx().run(targetDir = targetDir) { tx ->
			fun addParticipantWorktree(name: String, kind: String, repo: File, worktree: File, label: String, module: String? = null) {
				val git = GitRepo(repo)
				git.requireGitRepo("$label is not a Git repository: $repo")
				val participantBase = git.resolveBase(base.orNull)
				if (explicitBranch != null && git.branchExists(targetBranch)) {
					tx.addWorktree(repo, worktree, targetBranch)
				} else {
					tx.addWorktree(repo, worktree, participantBase, newBranch = targetBranch)
				}
				if (kind == ViewParticipant.KIND_NESTED_BUILD) hasNestedBuild = true
				cloneParticipants += ViewParticipant(
					name = name,
					kind = kind,
					repo = repo,
					worktree = worktree,
					baseRef = participantBase,
					branch = targetBranch,
					module = module
				)
			}

			if (buildDefSource != source) {
				copyBuildDefinition(buildDefSource, targetDir, dirs = listOf(ReactorConfig.DIR_GRADLE))
				val heap = readPropertiesFile(source.gradlePropsFile).trimmed("org.gradle.jvmargs")
					?: readPropertiesFile(buildDefSource.gradlePropsFile).trimmed("org.gradle.jvmargs").orEmpty()
				ViewRefreshSync.writeViewBuildFiles(buildDefSource, targetDir, heap)
			} else {
				val dirsToCopy = if (sourceViewProps.trimmed(ReactorConfig.KEY_VIEW_PARENT_DIR) != null) listOf(ReactorConfig.DIR_GRADLE) else listOf(ReactorConfig.DIR_GRADLE, ReactorConfig.DIR_BUILD_LOGIC)
				copyBuildDefinition(source, targetDir, BUILD_DEF_FILES, dirs = dirsToCopy)
			}
			if (monorepoRoot != null) {
				val worktreeDir = if (monorepoSubpath.isEmpty()) targetDir.modulesDir else targetDir / "repo"
				worktreeDir.parentFile.ensureDir()
				addParticipantWorktree(monorepoRoot.name, ViewParticipant.KIND_MONOREPO, monorepoRoot, worktreeDir, "Monorepo")
			} else {
				targetDir.modulesDir.ensureDir()
				plan.modules.forEach { module ->
					val sourceParticipant = sourceParticipants[module]
					addParticipantWorktree(module, planKind[module] ?: sourceParticipant?.kind ?: ViewParticipant.KIND_MODULE, sourceParticipant?.repo ?: (sourceModules / module), targetDir.modulesDir / module, "Participant")
				}
			}
			if (privateSources.isNotEmpty()) targetDir.testsDir.ensureDir()
			privateSources.forEach { (module, tests) ->
				addParticipantWorktree(tests.name, ViewParticipant.KIND_PRIVATE_TESTS, tests, targetDir.testsDir / tests.name, "Private test participant", module)
			}
			val parentDirForRefresh = if (buildDefSource != source) buildDefSource else sourceViewProps.trimmed(ReactorConfig.KEY_VIEW_PARENT_DIR)?.let { resolvePath(source, it).ifDir() }
			writeProperties(sourceViewProps, targetDir, effectiveModulesDir, manifest, slugValue, stamp, targetBranch, privateSources.isNotEmpty(), parentDirForRefresh, profileSelection)
			if (hasNestedBuild) wireNestedBuildScaffold(targetDir, taskConfig.buildDir, copyFromTarget = true, externalBuildLogic = parentDirForRefresh?.buildLogicDir?.ifDir())
			ViewManifest(
				view = slugValue,
				rawKind = ReactorViewKind.WORKTREE.id,
				sourceView = manifest.view,
				mode = manifest.mode,
				branch = targetBranch,
				timestamp = stamp,
				modulesDir = effectiveModulesDir,
				reactorModulesDir = sourceModules,
				targets = manifest.targets,
				modules = plan.modules,
				order = plan.order,
				cycles = plan.cycles,
				planHash = plan.planHash,
				createdAt = OffsetDateTime.now().toString(),
				participants = cloneParticipants
			).save(targetDir)
			logger.lifecycle("View clone ready: {}", targetDir.absolutePath)
			logger.lifecycle("Branch: {}", targetBranch)
		}
	}

	private fun writeProperties(sourceViewProps: Map<String, String>, targetDir: File, effectiveModulesDir: File, manifest: ViewManifest, slugValue: String, stamp: String, branch: String, hasPrivateTests: Boolean, parentDirForRefresh: File?, profileSelection: ViewProfileSelection) {
		val props = linkedMapOf(
			ReactorConfig.KEY_NAME to "$slugValue-view",
			ReactorConfig.KEY_VIEW to manifest.targets.csv(","),
			ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.WORKTREE.id,
			ReactorConfig.KEY_MODULES_DIR to effectiveModulesDir.unixPath,
			ReactorConfig.KEY_VIEW_BRANCH to branch,
			ReactorConfig.KEY_VERSION_QUALIFIER to "$stamp-$slugValue"
		).apply {
			if (parentDirForRefresh != null) put(ReactorConfig.KEY_VIEW_PARENT_DIR, parentDirForRefresh.absoluteFile.unixPath)
			if (manifest.mode == ReactorViewPlanner.MODE_DEPENDENTS) put(ReactorConfig.KEY_VIEW_DEPENDENTS, "true")
			if (hasPrivateTests) put(ReactorConfig.KEY_PRIVATE_TEST_ROOT, ReactorConfig.DIR_TESTS)
			applySharedViewSettings(profileSelection, fallbackProps = sourceViewProps)
		}
		writePropertiesFile(targetDir.viewPropsFile, props)
	}

	private fun resolveBuildDefinitionSource(source: File, sourceViewProps: Map<String, String>): File {
		val configuredParent = sourceViewProps.trimmed(ReactorConfig.KEY_VIEW_PARENT_DIR)?.let { resolvePath(source, it).ifDir() }
		if (configuredParent != null && configuredParent.settingsFile.isFile) return configuredParent
		if (currentView(taskRootDir) == null && taskRootDir.settingsFile.isFile && (taskRootDir.buildLogicDir.isDirectory || taskRootDir.gradleDir.isDirectory)) {
			return taskRootDir
		}
		return source
	}
}
