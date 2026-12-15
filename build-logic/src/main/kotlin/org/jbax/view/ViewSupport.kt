package org.jbax.view

import org.gradle.api.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*
import java.time.format.*
import java.util.concurrent.*

internal val VIEW_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMddHHmm")

internal const val DIR_RETIRED = ".retired"
internal const val DIR_PARENT_SCAFFOLD = "parent-scaffold"
internal val BUILD_DEF_FILES = listOf(ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS, ReactorConfig.FILE_GRADLE_PROPS)

internal const val FIELD_SCHEMA = "schema"
internal const val FIELD_KIND = "kind"
internal const val FIELD_VIEW = "view"
internal const val FIELD_SOURCE_VIEW = "sourceView"
internal const val FIELD_MODE = "mode"
internal const val FIELD_BRANCH = "branch"
internal const val FIELD_TIMESTAMP = "timestamp"
internal const val FIELD_TAG = "tag"
internal const val FIELD_MODULES_DIR = "modulesDir"
internal const val FIELD_REACTOR_MODULES_DIR = "reactorModulesDir"
internal const val FIELD_TARGETS = "targets"
internal const val FIELD_MODULES = "modules"
internal const val FIELD_ORDER = "order"
internal const val FIELD_CYCLES = "cycles"
internal const val FIELD_PLAN_HASH = "planHash"
internal const val FIELD_CREATED_AT = "createdAt"
internal const val FIELD_PARENT = "parent"
internal const val FIELD_PARENT_REPO = "parentRepo"
internal const val FIELD_PARENT_WORKTREE = "parentWorktree"
internal const val FIELD_PARTICIPANTS = "participants"
internal const val FIELD_RETIRED = "retired"
internal const val FIELD_RETIRED_PARTICIPANTS = "retiredParticipants"
internal const val FIELD_NAME = "name"
internal const val FIELD_ORIGIN = "origin"
internal const val FIELD_REPO = "repo"
internal const val FIELD_WORKTREE = "worktree"
internal const val FIELD_BASE = "base"
internal const val FIELD_ROLE = "role"
internal const val FIELD_MODULE = "module"

/// Classification of a participant whose backing reactor repository is missing.
internal enum class RemovedRepoState { CLEAN_ARCHIVED, COMMITTED_ARCHIVED, ORPHANED_NO_GIT }

/// Typed participant entry parsed from `.view.json`.
internal data class ViewParticipant(
	val name: String,
	val kind: String,
	val origin: String?,
	val repo: File,
	val worktree: File?,
	val base: String,
	val branch: String,
	val role: String?,
	val tag: String?,
	val module: String?,
	val raw: Map<String, Any?>
) {
	fun isCloneAdded(): Boolean = origin == ORIGIN_CLONE_ADDED
	val isPrivateTests: Boolean get() = kind == KIND_PRIVATE_TESTS
	val isMonorepo: Boolean get() = kind == KIND_MONOREPO
	fun effectiveDir(): File = worktree ?: repo
	fun worktreeUnder(viewDir: File): File = when {
		isMonorepo -> if (worktree?.name == "repo") viewDir / "repo" else viewDir.modulesDir
		isPrivateTests -> viewDir / "${ReactorConfig.DIR_TESTS}/$name"
		else -> viewDir / "${ReactorConfig.DIR_MODULES}/$name"
	}
	fun repoGit(): GitRepo = GitRepo(repo)
	fun worktreeGit(): GitRepo = GitRepo(worktree ?: fail("Missing worktree for $name"))

	fun requireReadyBaseRepo() {
		val git = repoGit()
		val current = git.branch().orEmpty()
		if (current != base) fail("$name reactor repo is on '$current', expected '$base'")
		if (!git.isClean()) fail("$name reactor repo is dirty")
		git.requireNoInProgressOperation(name)
	}

	fun conflictDetail(branch: String, files: List<String>, reason: String, sourceRef: String = base, cloneShaOverride: String? = null): ConflictModuleDetail {
		val repoGit = repoGit()
		return ConflictModuleDetail(name, repo.path, worktree?.path.orEmpty(), base, repoGit.revParseOrNull(sourceRef), cloneShaOverride ?: repoGit.revParseOrNull(branch), repoGit.mergeBase(sourceRef, branch), files, reason)
	}

	companion object {
		const val KIND_MODULE = "module"
		const val KIND_MONOREPO = "monorepo"
		const val KIND_NESTED_BUILD = "nested-build"
		const val KIND_PRIVATE_TESTS = "private-tests"
		const val ORIGIN_CLONE_ADDED = "clone-added"

		fun fromDoc(doc: JsonDocument): ViewParticipant = ViewParticipant(
			name = doc.string(FIELD_NAME, ""),
			kind = doc.string(FIELD_KIND, KIND_MODULE),
			origin = doc.string(FIELD_ORIGIN),
			repo = File(doc.string(FIELD_REPO, "")),
			worktree = doc.file(FIELD_WORKTREE),
			base = doc.string(FIELD_BASE, ReactorConfig.HEAD),
			branch = doc.string(FIELD_BRANCH, ""),
			role = doc.string(FIELD_ROLE),
			tag = doc.string(FIELD_TAG),
			module = doc.string(FIELD_MODULE),
			raw = doc.toMap()
		)
	}
}

internal fun Iterable<ViewParticipant>.names(): List<String> = map { it.name }
internal fun Iterable<ViewParticipant>.namesCsv(): String = names().csv()

/// Structural topology diff between a worktree clone and its backing reactor.
internal data class ViewTopologyReport(
	val untrackedCloneModules: List<File>,
	val cloneAddedParticipants: List<ViewParticipant>,
	val retiredModules: List<String>,
	val removedInReactor: List<ViewParticipant>,
	val addedInReactor: List<File>
)

/// Typed view manifest backed by `.view.json`.
internal data class ViewManifest(
	val view: String,
	val kind: ReactorViewKind?,
	val rawKind: String,
	val mode: String?,
	val branch: String,
	val timestamp: String,
	val tag: String?,
	val modulesDir: File?,
	val reactorModulesDir: File?,
	val targets: List<String>,
	val modules: List<String>,
	val order: List<String>,
	val planHash: String?,
	val createdAt: String?,
	val parentRepo: File?,
	val parentWorktree: File?,
	val participants: List<ViewParticipant>,
	val retired: List<String>,
	val retiredParticipants: List<ViewParticipant>,
	val raw: Map<String, Any?>
) {
	fun isMonorepo(): Boolean = participants.any { it.isMonorepo }

	fun requireKind(expected: ReactorViewKind, target: File) {
		if (kind != expected) fail("Expected ${expected.id} view at $target, found '$rawKind'")
	}

	fun resolvedReactorModulesDir(): File? =
		reactorModulesDir
			?: participants.firstOrNull { !it.isCloneAdded() && !it.isPrivateTests }?.repo?.parentFile
			?: retiredParticipants.firstOrNull { !it.isPrivateTests }?.repo?.parentFile
			?: if (kind == ReactorViewKind.SHARED) modulesDir else null

	fun orderedParticipants(): List<ViewParticipant> {
		val byName = participants.associateBy { it.name }
		return (order + byName.keys.filterNot { it in order }).mapNotNull { byName[it] }
	}

	/// Returns an editable [JsonDocument] initialized from this manifest's persisted fields.
	fun edit(): JsonDocument = JsonDocument.of(raw)

	/// Applies `block` to an editable copy of this manifest, writes `.view.json`, and updates view seeds when provided.
	fun save(target: File, seeds: List<String>? = null, block: JsonDocument.() -> Unit) {
		writeManifest(target, edit().apply(block))
		if (seeds != null) updateViewSeeds(target, seeds)
	}

	/// Removes `removedNames` from modules/targets/order/participants and persists `.view.json` + view seeds.
	fun removeParticipants(target: File, removedNames: Set<String>, extra: JsonDocument.() -> Unit = {}) {
		val updatedModules = modules.filterNot { it in removedNames }
		val updatedTargets = targets.filterNot { it in removedNames }.ifEmpty { updatedModules }
		save(target, seeds = updatedTargets) {
			set(FIELD_TARGETS, updatedTargets)
			set(FIELD_MODULES, updatedModules)
			set(FIELD_ORDER, order.filterNot { it in removedNames })
			set(FIELD_PARTICIPANTS, participants.filterNot { it.name in removedNames }.map { it.raw })
			extra()
		}
	}

	companion object {
		fun read(viewDir: File): ViewManifest {
			val file = viewDir.viewManifestFile.ifFile() ?: fail("Missing view manifest: ${viewDir.viewManifestFile}")
			return fromDoc(JsonDocument.read(file))
		}

		fun readOrNull(viewDir: File): ViewManifest? = runCatching { read(viewDir) }.getOrNull()

		private fun fromDoc(doc: JsonDocument): ViewManifest {
			val rawKind = doc.string(FIELD_KIND, "")
			return ViewManifest(
				view = doc.string(FIELD_VIEW, ""),
				kind = ReactorViewKind.parseOrNull(rawKind),
				rawKind = rawKind,
				mode = doc.string(FIELD_MODE),
				branch = doc.string(FIELD_BRANCH, ""),
				timestamp = doc.string(FIELD_TIMESTAMP, ""),
				tag = doc.string(FIELD_TAG),
				modulesDir = doc.file(FIELD_MODULES_DIR),
				reactorModulesDir = doc.file(FIELD_REACTOR_MODULES_DIR),
				targets = doc.strings(FIELD_TARGETS),
				modules = doc.strings(FIELD_MODULES),
				order = doc.strings(FIELD_ORDER),
				planHash = doc.string(FIELD_PLAN_HASH),
				createdAt = doc.string(FIELD_CREATED_AT),
				parentRepo = doc.file(FIELD_PARENT_REPO),
				parentWorktree = doc.file(FIELD_PARENT_WORKTREE),
				participants = doc.objects(FIELD_PARTICIPANTS).map(ViewParticipant::fromDoc),
				retired = doc.strings(FIELD_RETIRED),
				retiredParticipants = doc.objects(FIELD_RETIRED_PARTICIPANTS).map(ViewParticipant::fromDoc),
				raw = doc.toMap()
			)
		}
	}
}

private val viewJvmLocks = ConcurrentHashMap<String, Any>()
private val SLUG_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
private val RELEASE_TAG_REGEX = Regex("^[A-Za-z0-9_.-]+_jdk[0-9]+\\.[0-9].*$")
private val COPY_EXCLUDED_DIRS = ReactorConfig.GENERATED_DIRS + "logs"
private val INCLUDE_BUILD_LOGIC_PATTERN = Regex("""includeBuild\(\s*["'](?:\./)?build-logic["']\s*\)""")
private val REAL_PARENT_LINE_REGEX = Regex("""(?m)^val\s+realParent\s*=\s*File\("((?:[^"\\]|\\.)*)"\)\s*$""")
private val TAG_TOKEN_REGEX = Regex("\\{(module|jdk|version)\\}")

internal fun viewsRoot(project: Project, override: String?): File = viewsRoot(project.rootDir, project.getReactorConfig(), override)

internal fun viewsRoot(rootDir: File, config: ReactorConfig, override: String?): File {
	val configured = override.trimmedOrNull() ?: config.viewsRoot
	return if (configured != null) resolvePath(rootDir, configured) else rootDir / "build/views"
}

private fun copyWrappers(fromDir: File, toDir: File) {
	(fromDir / "gradlew").ifFile()?.copyFileTo(toDir / "gradlew")?.setExecutable(true)
	(fromDir / "gradlew.bat").ifFile()?.copyFileTo(toDir / "gradlew.bat")
}

internal fun copyBuildDefinition(fromDir: File, toDir: File, files: List<String> = listOf(ReactorConfig.FILE_BUILD), dirs: List<String> = listOf(ReactorConfig.DIR_GRADLE, ReactorConfig.DIR_BUILD_LOGIC)) {
	toDir.ensureDir()
	copyWrappers(fromDir, toDir)
	files.forEach { name -> (fromDir / name).ifFile()?.copyFileTo(toDir / name) }
	dirs.forEach { name -> copyTree(fromDir / name, toDir / name) }
}

/// Finds the most recent `.retired/<name>-*` archive for a removed reactor participant, if one exists.
internal fun findArchivedRepo(manifest: ViewManifest, p: ViewParticipant): File? {
	val archiveRoot = manifest.resolvedReactorModulesDir()?.let { it / DIR_RETIRED }?.ifDir() ?: return null
	return archiveRoot.childDirs.filter { it.name.startsWith("${p.name}-") && GitRepo(it).isGitRepo() }.maxByOrNull { it.name }
}

/// Inspects a removed reactor participant by checking its `.retired/` archive (when present) or worktree Git validity.
internal fun inspectRemovedRepo(manifest: ViewManifest, p: ViewParticipant): Pair<RemovedRepoState, File?> {
	val archive = findArchivedRepo(manifest, p) ?: return RemovedRepoState.ORPHANED_NO_GIT to null
	val archiveGit = GitRepo(archive)
	val commits = if (archiveGit.branchExists(manifest.branch)) archiveGit.commitCount("${p.base}..${manifest.branch}") else 0
	return (if (commits > 0) RemovedRepoState.COMMITTED_ARCHIVED else RemovedRepoState.CLEAN_ARCHIVED) to archive
}

/// Inspects structural drift between a worktree clone and its backing reactor
/// (new modules added in clone, retired modules, modules deleted in reactor, and newly required reactor deps).
internal fun inspectTopology(viewDir: File, manifest: ViewManifest, ignoredDirs: Set<String> = reactorIgnoredDirectories): ViewTopologyReport {
	val cloneAdded = manifest.participants.filter { it.isCloneAdded() }
	val removedInReactor = manifest.participants.filter { !it.isCloneAdded() && !it.repo.isDirectory }
	if (manifest.isMonorepo()) {
		return ViewTopologyReport(emptyList(), cloneAdded, manifest.retired, removedInReactor, emptyList())
	}
	val knownNames = manifest.participants.names().toSet()
	val modulesDir = manifest.modulesDir ?: viewDir.modulesDir
	val untrackedClone = modulesDir.ifDir()?.let { discoverReactorModules(it, ignoredDirs).filter { dir -> dir.name !in knownNames && !Files.isSymbolicLink(dir.toPath()) } }.orEmpty()
	val reactorRoot = manifest.resolvedReactorModulesDir()
	val plannableMode = manifest.mode == null || manifest.mode in setOf(ReactorViewPlanner.MODE_DEPENDENCIES, ReactorViewPlanner.MODE_DEPENDENTS)
	val addedInReactor = if (manifest.kind == ReactorViewKind.WORKTREE && plannableMode && reactorRoot?.isDirectory == true && manifest.targets.isNotEmpty()) {
		val reactorModules = discoverReactorModules(reactorRoot, ignoredDirs)
		val existingByName = reactorModules.associateBy { it.name }
		val validTargets = manifest.targets.filter { it in existingByName }
		if (validTargets.isNotEmpty()) {
			val plan = planReactorModules(reactorModules, manifest.view, validTargets, manifest.mode ?: ReactorViewPlanner.MODE_DEPENDENCIES)
			plan.modules.filter { it !in knownNames && it !in manifest.retired }.mapNotNull { existingByName[it] }.sortedBy { it.name }
		} else emptyList()
	} else emptyList()
	return ViewTopologyReport(untrackedClone, cloneAdded, manifest.retired, removedInReactor, addedInReactor)
}

/// Enforces that every active module and test worktree in a cloned view sits on the exact same
/// uniform view branch with no detached HEADs, switched branches, untracked module dirs, or in-progress Git operations.
internal fun validateWorktreeTree(viewDir: File, manifest: ViewManifest, requireClean: Boolean = false, dirtyHint: String = "", execRunner: ((File, List<String>) -> Pair<Int, String>)? = null) {
	val expectedBranch = manifest.branch.trimmedOrNull() ?: fail("Worktree view manifest at $viewDir has no expected branch")
	val violations = mutableListOf<String>()
	val checkedDirs = mutableSetOf<File>()
	val knownNames = manifest.participants.names().toSet()

	fun checkWorktree(name: String, dir: File?) {
		if (dir == null || !dir.isDirectory) { violations += "$name: missing worktree directory ($dir)"; return }
		checkedDirs += dir.canonicalFile
		val git = GitRepo(dir, execRunner)
		if (!git.isGitRepo()) { violations += "$name ($dir): not a Git worktree"; return }
		git.inProgressOperation()?.let { violations += "$name ($dir): in-progress Git operation '$it' (resolve or abort before continuing)"; return }
		val actualBranch = git.branch()
		if (actualBranch != expectedBranch) {
			val state = actualBranch ?: "detached HEAD (${git.shortSha() ?: "?"})"
			violations += "$name ($dir): on '$state', expected uniform view branch '$expectedBranch' (fix: git -C $dir checkout $expectedBranch)"
		}
		if (requireClean && !git.isClean()) violations += "$name ($dir): Dirty worktree$dirtyHint"
	}

	manifest.orderedParticipants().filterNot { it.name in manifest.retired }.forEach { checkWorktree(it.name, it.worktree) }

	if (!manifest.isMonorepo()) {
		manifest.modulesDir?.ifDir()?.childDirs
			?.filter { it.canonicalFile !in checkedDirs && !Files.isSymbolicLink(it.toPath()) }
			?.forEach { extra ->
				if ((extra.buildFile.exists() || extra.isNestedBuild()) && extra.name !in knownNames && extra.name !in reactorIgnoredDirectories) {
					violations += "${extra.name} ($extra): unregistered module directory in clone (register with ./gradlew viewAddModule --view=${manifest.view} --module=${extra.name})"
				} else if (GitRepo(extra, execRunner).isGitRepo()) checkWorktree(extra.name, extra)
			}
	}

	if (violations.isNotEmpty()) fail("Worktree branch-uniformity invariant violated in view '${manifest.view}' (required branch: $expectedBranch):\n" + violations.joinToString("\n") { " - $it" })
}

private fun copyTreeWithExecutableWrapper(fromDir: File, toDir: File) {
	copyTree(fromDir, toDir)
	(toDir / "gradlew").ifFile()?.setExecutable(true)
}

private fun linkOrCopyParentScaffold(target: File, buildDirName: String) {
	val link = target / "${ReactorConfig.DIR_MODULES}/$buildDirName"
	try { Files.createSymbolicLink(link.toPath(), File("../$DIR_PARENT_SCAFFOLD").toPath()) }
	catch (_: Exception) { copyTreeWithExecutableWrapper(target / DIR_PARENT_SCAFFOLD, link) }
}

/// Links the scaffold's `build-logic` to the view's own copy so both include one build instead of two directories.
private fun linkScaffoldBuildLogic(target: File) {
	val canonical = target.buildLogicDir
	val scaffoldBuildLogic = target / "$DIR_PARENT_SCAFFOLD/${ReactorConfig.DIR_BUILD_LOGIC}"
	if (!canonical.isDirectory || scaffoldBuildLogic.exists()) return
	try { Files.createSymbolicLink(scaffoldBuildLogic.toPath(), File("../${ReactorConfig.DIR_BUILD_LOGIC}").toPath()) }
	catch (_: Exception) { copyTree(canonical, scaffoldBuildLogic) }
}

/// Points the view's settings at the scaffold's `build-logic`, so a nested build and the view root include the same directory.
internal fun pointViewAtScaffoldBuildLogic(target: File, buildDirName: String) {
	val settings = target.settingsFile.ifFile() ?: return
	if (!(target / "${ReactorConfig.DIR_MODULES}/$buildDirName").buildLogicDir.isDirectory) return
	val text = settings.readUtf8()
	val rewritten = INCLUDE_BUILD_LOGIC_PATTERN.replace(text, "includeBuild(\"${ReactorConfig.DIR_MODULES}/$buildDirName/${ReactorConfig.DIR_BUILD_LOGIC}\")")
	if (rewritten != text) settings.writeUtf8(rewritten)
}

private fun escapeKotlinStringLiteral(value: String): String =
	value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")

private fun unescapeKotlinStringLiteral(value: String): String =
	value.replace("\\$", "$").replace("\\\"", "\"").replace("\\\\", "\\")

internal fun readRefreshHookParent(hookFile: File): File? {
	if (!hookFile.isFile) return null
	val raw = REAL_PARENT_LINE_REGEX.find(hookFile.readUtf8())?.groupValues?.get(1) ?: return null
	return File(unescapeKotlinStringLiteral(raw)).ifDir()
}

/// Writes a view's `gradle.properties`, `settings.gradle.kts` (with refresh hook apply), and `.view-refresh/<name>.settings.gradle.kts`.
internal fun writeViewBuildFilesWithRefreshHook(realParent: File, viewsRoot: File, viewDir: File, viewName: String, heap: String) {
	PropertiesFile.read(realParent.gradlePropsFile)
		.removeIf { it.startsWith("reactor.") || it == "org.gradle.jvmargs" }
		.setIfNotBlank("org.gradle.jvmargs", heap)
		.save(viewDir.gradlePropsFile)
	viewDir.settingsFile.writeUtf8(
		"${realParent.settingsFile.readUtf8().trimEnd()}\napply(from = \"../${ReactorConfig.DIR_VIEW_REFRESH}/$viewName.${ReactorConfig.FILE_SETTINGS}\")\n"
	)
	val template = readClasspathResourceText(ViewManifest::class.java, "/org/jbax/view-refresh.settings.gradle.kts.template", "Missing view refresh template resource.")
	viewsRoot.refreshHookFile(viewName).writeUtf8(
		template
			.replace("@@REAL_PARENT@@", escapeKotlinStringLiteral(realParent.absoluteFile.unixPath))
			.replace("@@VIEW_DIR@@", escapeKotlinStringLiteral(viewDir.absoluteFile.unixPath))
			.replace("@@VIEW_JVMARGS@@", escapeKotlinStringLiteral(heap))
	)
}

internal fun rewriteRefreshHook(root: File, oldDir: File, targetDir: File, newSlug: String, deleteOld: Boolean = false) {
	val oldHook = root.refreshHookFile(oldDir.name).ifFile() ?: return
	root.refreshHookFile(newSlug).writeUtf8(oldHook.readUtf8().replace(oldDir.absoluteFile.unixPath, targetDir.absoluteFile.unixPath))
	targetDir.settingsFile.ifFile()?.let { settings ->
		settings.writeUtf8(settings.readUtf8().replace("/${oldDir.name}.${ReactorConfig.FILE_SETTINGS}", "/$newSlug.${ReactorConfig.FILE_SETTINGS}"))
	}
	if (deleteOld) oldHook.delete()
}

internal fun rollbackWorktrees(created: List<Pair<File, File>>, target: File, root: File? = null, slug: String? = null, branchesToDelete: List<File> = emptyList(), branchName: String? = null) {
	created.reversed().forEach { (repo, worktree) -> GitRepo(repo).removeWorktree(worktree) }
	(created.map { it.first } + branchesToDelete).distinct().forEach { GitRepo(it).pruneWorktrees() }
	if (!branchName.isNullOrBlank()) branchesToDelete.forEach { repo -> runCatching { GitRepo(repo).deleteBranch(branchName) } }
	target.deleteRecursively()
	if (root != null && slug != null) root.refreshHookFile(slug).delete()
}

internal fun wireNestedBuildScaffold(target: File, buildDirName: String, copyFromTarget: Boolean) {
	if (copyFromTarget) {
		copyBuildDefinition(target, target / DIR_PARENT_SCAFFOLD, listOf(ReactorConfig.FILE_GRADLE_PROPS), listOf(ReactorConfig.DIR_GRADLE))
		linkScaffoldBuildLogic(target)
	}
	linkOrCopyParentScaffold(target, buildDirName)
	pointViewAtScaffoldBuildLogic(target, buildDirName)
}

internal fun copyParentScaffoldLink(oldDir: File, targetDir: File, buildDirName: String) {
	val oldLink = oldDir / "${ReactorConfig.DIR_MODULES}/$buildDirName"
	val newLink = targetDir / "${ReactorConfig.DIR_MODULES}/$buildDirName"
	when {
		Files.isSymbolicLink(oldLink.toPath()) -> Files.createSymbolicLink(newLink.toPath(), Files.readSymbolicLink(oldLink.toPath()))
		oldLink.isDirectory -> copyTreeWithExecutableWrapper(oldLink, newLink)
	}
}

internal fun participantJson(name: String, kind: String, repo: File, worktree: File, base: String? = null, branch: String? = null, origin: String? = null, module: String? = null, role: String? = null, tag: String? = null): JsonDocument =
	JsonDocument.create()
		.set(FIELD_NAME, name)
		.set(FIELD_KIND, kind)
		.setIfNotNull(FIELD_ORIGIN, origin)
		.setIfNotNull(FIELD_ROLE, role)
		.set(FIELD_REPO, repo.path)
		.set(FIELD_WORKTREE, worktree.path)
		.setIfNotNull(FIELD_BASE, base)
		.setIfNotNull(FIELD_BRANCH, branch)
		.setIfNotNull(FIELD_TAG, tag)
		.setIfNotNull(FIELD_MODULE, module)

internal fun currentView(projectDir: File): File? = projectDir.takeIf { it.viewManifestFile.isFile }
internal fun viewDirs(root: File): List<File> = root.childDirs.filter { it.viewManifestFile.isFile }
internal fun writeManifest(viewDir: File, manifest: JsonDocument) { writeFileAtomically(viewDir.viewManifestFile, manifest.render()) }
internal fun writeManifest(viewDir: File, manifest: Map<String, Any?>) { writeManifest(viewDir, JsonDocument.of(manifest)) }

internal fun buildRemovedRepoConflictDetails(manifest: ViewManifest, inspected: List<Triple<ViewParticipant, RemovedRepoState, File?>>): List<ConflictModuleDetail> = inspected.map { (p, state, archive) ->
	val reason = when (state) {
		RemovedRepoState.COMMITTED_ARCHIVED -> "Reactor repo was archived at ${archive?.path} while clone still has unmerged commits on ${manifest.branch}."
		RemovedRepoState.CLEAN_ARCHIVED -> "Reactor repo archived at ${archive?.path} (0 clone commits)."
		RemovedRepoState.ORPHANED_NO_GIT -> "Reactor repo was deleted externally; backing .git metadata is gone (orphaned worktree at ${p.worktree?.path})."
	}
	ConflictModuleDetail(p.name, p.repo.path, p.worktree?.path.orEmpty(), p.base, null, archive?.let { GitRepo(it).revParseOrNull(manifest.branch) }, null, emptyList(), reason)
}

internal fun removedRepoRecoverySteps(target: File, manifest: ViewManifest, inspected: List<Triple<ViewParticipant, RemovedRepoState, File?>>, includeReplayStep: Boolean = false): List<String> = buildList {
	add("1. Inspect conflict report: ${(target / ViewEscalationNotifier.FILE_CONFLICT_REPORT).absolutePath}")
	inspected.forEach { (p, state, archive) ->
		when (state) {
			RemovedRepoState.COMMITTED_ARCHIVED -> add("2. Salvage commits from ${p.name}: git -C ${archive!!.path} format-patch ${p.base}..${manifest.branch} -o ${(target / "salvage-${p.name}").path}")
			RemovedRepoState.CLEAN_ARCHIVED -> add("2. Prune unmodified archived repo ${p.name}: ./gradlew viewSync --view=${manifest.view} --prune-removed")
			RemovedRepoState.ORPHANED_NO_GIT -> add("2. Salvage any modified files from ${p.worktree?.path ?: "<missing>"}, then prune orphaned repo ${p.name}: ./gradlew viewSync --view=${manifest.view} --prune-removed --force")
		}
	}
	if (includeReplayStep) add("3. Replay salvaged work onto the replacement module(s) in the reactor or a fresh viewClone.")
}

internal fun requireSafeToRemoveWorktrees(manifest: ViewManifest, entries: List<Pair<ViewParticipant, File>>, verb: String, label: (ViewParticipant, File) -> String = { _, wt -> wt.toString() }) {
	entries.forEach { (p, worktree) ->
		val git = GitRepo(worktree)
		if (!git.isGitRepo()) return@forEach
		val dirty = !git.isClean()
		val unmerged = when {
			p.isCloneAdded() -> !p.repo.isDirectory && git.headSha() != null
			manifest.branch.isBlank() -> false
			!p.repo.isDirectory -> git.commitCount("${p.base}..${manifest.branch}") > 0
			else -> git.commitCountOrNull("${p.base}..${manifest.branch}")?.let { it > 0 } ?: true
		}
		val inProgress = git.inProgressOperation() != null
		if (dirty || unmerged || inProgress) fail("Refusing to $verb ${label(p, worktree)}: dirty=$dirty unmerged=$unmerged inProgress=$inProgress; commit or pass --force")
	}
}

internal fun withLock(root: File, name: String = ".reactor-view.lock", action: () -> Unit) {
	root.ensureDir()
	val lockFile = root / name
	synchronized(viewJvmLocks.computeIfAbsent(lockFile.absolutePath) { Any() }) {
		RandomAccessFile(lockFile, "rw").use { file ->
			val lock = try { file.channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
			if (lock == null) fail("Another reactor view operation holds $root/$name")
			lock.use { action() }
		}
	}
}

internal fun copyTree(source: File, target: File) {
	if (!source.isDirectory) return
	Files.walk(source.toPath()).use { stream ->
		stream.forEach { path ->
			val relative = source.toPath().relativize(path)
			if (relative.any { it.fileName.toString() in COPY_EXCLUDED_DIRS }) return@forEach
			val name = path.fileName.toString()
			val dest = target.toPath().resolve(relative)
			when {
				Files.isSymbolicLink(path) -> { Files.createDirectories(dest.parent); linkOrCopyTarget(path, dest) }
				Files.isDirectory(path) -> Files.createDirectories(dest)
				name == ReactorConfig.NOISE_FILE_DS_STORE || name.endsWith(".log") -> {}
				else -> path.toFile().copyFileTo(dest.toFile())
			}
		}
	}
}

/// Recreates a link when the host allows it, else copies the linked tree so a rename never leaves an empty folder.
private fun linkOrCopyTarget(link: Path, dest: Path) {
	if (Files.isSymbolicLink(dest)) Files.delete(dest)
	val linked = !Files.exists(dest, LinkOption.NOFOLLOW_LINKS) && runCatching { Files.createSymbolicLink(dest, Files.readSymbolicLink(link)) }.isSuccess
	if (!linked) copyTree(link.toFile().canonicalFile, dest.toFile())
}

internal fun writeProperties(viewDir: File, values: Map<String, String>) { PropertiesFile.create().setAll(values).save(viewDir.viewPropsFile) }

/// Updates `reactor.view` inside `gradle.view.properties` while preserving all other view identity keys.
private fun updateViewSeeds(viewDir: File, targets: List<String>) {
	val propsFile = viewDir.viewPropsFile.ifFile() ?: return
	if (targets.isNotEmpty()) PropertiesFile.read(propsFile).set(ReactorConfig.KEY_VIEW, targets.distinct().csv(",")).save()
}

private fun releaseTagRegex(module: String, tagFormat: String?): Regex {
	val trimmed = tagFormat.trimmedOrNull() ?: return RELEASE_TAG_REGEX
	val sb = StringBuilder("^")
	var pos = 0
	TAG_TOKEN_REGEX.findAll(trimmed).forEach { match ->
		if (match.range.first > pos) sb.append(Regex.escape(trimmed.substring(pos, match.range.first)))
		when (match.groupValues[1]) {
			"module" -> sb.append(Regex.escape(module))
			"jdk" -> sb.append("[0-9]+")
			"version" -> sb.append("[0-9].*")
		}
		pos = match.range.last + 1
	}
	if (pos < trimmed.length) sb.append(Regex.escape(trimmed.substring(pos)))
	return Regex(sb.append('$').toString())
}

private fun isoOrFallbackMillis(value: String?, fallback: Long): Long = parseIsoTimestampOrNull(value)?.toEpochMilli() ?: fallback

internal fun availableViews(root: File, kinds: Set<ReactorViewKind>, notBefore: Long? = null, limit: Int = 20): List<String> =
	viewDirs(root).mapNotNull { dir ->
		val manifest = ViewManifest.readOrNull(dir)?.takeIf { it.kind in kinds } ?: return@mapNotNull null
		val stamp = isoOrFallbackMillis(manifest.createdAt, dir.viewManifestFile.lastModified())
		if (notBefore != null && stamp < notBefore) null else stamp to dir.name
	}.sortedWith(compareByDescending<Pair<Long, String>> { it.first }.thenBy { it.second }).take(limit).map { it.second }

internal fun viewContext(root: File): Pair<Long?, Set<String>> {
	val newest = viewDirs(root).maxByOrNull { it.viewManifestFile.lastModified() } ?: return null to emptySet()
	val manifest = ViewManifest.readOrNull(newest) ?: return null to emptySet()
	return isoOrFallbackMillis(manifest.createdAt, newest.viewManifestFile.lastModified()) to manifest.modules.toSet()
}

internal fun availableTags(reactorRoot: File, after: Long? = null, modules: Set<String> = emptySet(), limit: Int = 20, tagFormat: String? = null): List<String> =
	reactorRoot.childDirs.filter { GitRepo(it).isGitRepo() && (modules.isEmpty() || it.name in modules) }.flatMap { repo ->
		val pattern = releaseTagRegex(repo.name, tagFormat)
		runCatching {
			GitRepo(repo).run("for-each-ref", "--sort=-creatordate", "--format=%(creatordate:iso-strict)\t%(refname:short)", "refs/tags")
				.lineSequence().mapNotNull { line ->
					val parts = line.split('\t', limit = 2)
					if (parts.size != 2 || !pattern.matches(parts[1])) return@mapNotNull null
					val at = isoOrFallbackMillis(parts[0], repo.gitDir.lastModified())
					if (after != null && at < after) null else at to parts[1]
				}.toList()
		}.getOrDefault(emptyList())
	}.sortedByDescending { it.first }.map { it.second }.distinct().take(limit)

internal fun validateSlug(value: String) {
	if (!SLUG_REGEX.matches(value) || ".." in value) fail("Invalid slug '$value': use letters/digits followed by letters, digits, '.', '_' or '-'")
}

internal fun validateBranchName(value: String) {
	val invalid = value.isEmpty() || value.startsWith("-") || value.startsWith("/") || value.endsWith("/") ||
		value.startsWith(".") || value.endsWith(".") || value.endsWith(".lock") || ".." in value || "//" in value ||
		"@{" in value || "/." in value || ".lock/" in value || value.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f || it in "~^:?*[\\" }
	if (invalid) fail("Invalid Git branch name '$value'")
}

internal fun viewUsage(task: String, args: String): String = "Usage: ./gradlew $task $args"

internal fun availableLine(label: String, values: List<String>): String = if (values.isEmpty()) "$label: none" else "$label (most recent first): ${values.csv()}"

internal fun destroyView(viewDir: File, root: File, force: Boolean = false, keepBranches: Boolean = false) {
	val manifest = ViewManifest.read(viewDir)
	if (manifest.kind != ReactorViewKind.WORKTREE && manifest.kind != ReactorViewKind.RELEASE_TAG) fail("Refusing to destroy view kind: ${manifest.rawKind}")
	val entries = manifest.participants.mapNotNull { p -> p.worktree?.ifDir()?.let { p to it } }
	if (!force) {
		requireSafeToRemoveWorktrees(manifest, entries, "destroy")
		val untracked = inspectTopology(viewDir, manifest).untrackedCloneModules
		if (untracked.isNotEmpty()) fail("Refusing to destroy $viewDir: unregistered new module(s) present: ${untracked.namesCsv()}; register with viewAddModule or pass --force")
	}
	val worktreesToRemove = entries.filter { (p, _) -> !p.isCloneAdded() && p.repo.isDirectory }.map { (p, wt) -> p.repo to wt } +
		listOfNotNull(manifest.parentRepo?.ifDir()?.let { pr -> manifest.parentWorktree?.let { pw -> pr to pw } })
	val branchesToDelete = if (manifest.branch.isNotBlank() && !keepBranches) manifest.participants.filter { !it.isCloneAdded() && it.repo.isDirectory }.map { it.repo } else emptyList()
	rollbackWorktrees(worktreesToRemove, viewDir, root, viewDir.name, branchesToDelete, manifest.branch)
}
