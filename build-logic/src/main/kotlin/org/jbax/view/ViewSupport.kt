package org.jbax.view

import com.fasterxml.jackson.annotation.*
import org.gradle.api.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*
import java.time.*
import java.time.format.*
import java.util.concurrent.*

internal val VIEW_STAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMddHHmm")

internal const val DIR_RETIRED = ".retired"
internal const val DIR_PARENT_SCAFFOLD = "parent-scaffold"
internal val BUILD_DEF_FILES = listOf(ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS, ReactorConfig.FILE_GRADLE_PROPS)

/// Classification of a participant whose backing reactor repository is missing.
internal enum class RemovedRepoState { CLEAN_ARCHIVED, COMMITTED_ARCHIVED, ORPHANED_NO_GIT }

/// Typed participant entry persisted inside `.view.json`.
internal data class ViewParticipant(
	val name: String = "",
	val kind: String = KIND_MODULE,
	val origin: String? = null,
	val repo: File = File(""),
	val worktree: File? = null,
	@JsonProperty("base") val baseRef: String? = null,
	@JsonInclude(JsonInclude.Include.NON_EMPTY) val branch: String = "",
	val role: String? = null,
	val tag: String? = null,
	val module: String? = null,
	val git: Boolean? = null
) {
	@get:JsonIgnore val base: String get() = baseRef ?: ReactorConfig.HEAD
	@JsonIgnore fun isCloneAdded(): Boolean = origin == ORIGIN_CLONE_ADDED
	@get:JsonIgnore val isPrivateTests: Boolean get() = kind == KIND_PRIVATE_TESTS
	@get:JsonIgnore val isMonorepo: Boolean get() = kind == KIND_MONOREPO
	fun effectiveDir(): File = worktree ?: repo

	fun worktreeUnder(viewDir: File): File = when {
		isMonorepo -> if (worktree?.name == "repo") viewDir / "repo" else viewDir.modulesDir
		isPrivateTests -> viewDir / "${ReactorConfig.DIR_TESTS}/$name"
		else -> viewDir / "${ReactorConfig.DIR_MODULES}/$name"
	}

	fun repoGit(): GitRepo = GitRepo(repo)
	fun worktreeGit(): GitRepo = GitRepo(worktree ?: fail("Missing worktree for $name"))

	fun requireReadyBaseRepo() {
		GitWorktreeOps.requireReadyBaseRepo(name, repo, base)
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

		fun fromPlanParticipant(p: PlanParticipant): ViewParticipant = ViewParticipant(
			name = p.name,
			kind = p.kind,
			repo = File(p.repo),
			module = p.module,
			git = p.git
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

/// Typed view manifest backed by `.view.json` with Jackson 3 serialization for `shared`, `worktree`, and `release-tag` views.
internal data class ViewManifest(
	val view: String = "",
	@JsonProperty("kind") val rawKind: String = "",
	val schema: Int = ReactorViewPlan.SCHEMA,
	val sourceView: String? = null,
	val mode: String? = null,
	@JsonInclude(JsonInclude.Include.NON_EMPTY) val branch: String = "",
	@JsonInclude(JsonInclude.Include.NON_EMPTY) val timestamp: String = "",
	val tag: String? = null,
	val parent: String? = null,
	val modulesDir: File? = null,
	val reactorModulesDir: File? = null,
	val targets: List<String> = emptyList(),
	val modules: List<String> = emptyList(),
	val order: List<String> = emptyList(),
	val cycles: List<List<String>> = emptyList(),
	val planHash: String? = null,
	val createdAt: String? = OffsetDateTime.now().toString(),
	val parentRepo: File? = null,
	val parentWorktree: File? = null,
	val participants: List<ViewParticipant> = emptyList(),
	val retired: List<String> = emptyList(),
	val retiredParticipants: List<ViewParticipant> = emptyList()
) {
	@get:JsonIgnore val kind: ReactorViewKind? get() = ReactorViewKind.parseOrNull(rawKind)

	@JsonIgnore fun isMonorepo(): Boolean = participants.any { it.isMonorepo }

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

	fun toJson(): String = toJson(this)

	/// Writes `.view.json` atomically and optionally updates `reactor.view` inside `gradle.view.properties`.
	fun save(target: File, updateSeeds: Boolean = false): ViewManifest {
		writeFileAtomically(target.viewManifestFile, toJson())
		if (updateSeeds) updateViewSeeds(target, targets)
		return this
	}

	/// Removes `removedNames` from modules/targets/order/participants, applies `transform`, and persists `.view.json` + view seeds.
	fun removeParticipants(target: File, removedNames: Set<String>, transform: (ViewManifest) -> ViewManifest = { it }): ViewManifest {
		val updatedModules = modules.filterNot { it in removedNames }
		val updatedTargets = targets.filterNot { it in removedNames }.ifEmpty { updatedModules }
		return transform(
			copy(
				targets = updatedTargets,
				modules = updatedModules,
				order = order.filterNot { it in removedNames },
				participants = participants.filterNot { it.name in removedNames }
			)
		).save(target, updateSeeds = true)
	}

	companion object {
		fun shared(
			view: String,
			targets: List<String>,
			mode: String,
			modulesDir: File,
			modules: List<String>,
			participants: List<ViewParticipant> = emptyList(),
			order: List<String>,
			cycles: List<List<String>>,
			planHash: String,
			createdAt: String = OffsetDateTime.now().toString()
		): ViewManifest = ViewManifest(
			view = view,
			rawKind = ReactorViewKind.SHARED.id,
			mode = mode,
			modulesDir = modulesDir,
			targets = targets,
			modules = modules,
			order = order,
			cycles = cycles,
			planHash = planHash,
			createdAt = createdAt,
			participants = participants
		)

		fun read(viewDir: File): ViewManifest {
			val file = viewDir.viewManifestFile.ifFile() ?: fail("Missing view manifest: ${viewDir.viewManifestFile}")
			return readJson(file)
		}

		fun readOrNull(viewDir: File): ViewManifest? = runCatching { read(viewDir) }.getOrNull()
	}
}

private val viewJvmLocks = ConcurrentHashMap<String, Any>()
private val SLUG_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
private val RELEASE_TAG_REGEX = Regex("^[A-Za-z0-9_.-]+_jdk[0-9]+\\.[0-9].*$")
internal val COPY_EXCLUDED_DIRS = ReactorConfig.GENERATED_DIRS + "logs"
private val INCLUDE_BUILD_LOGIC_PATTERN = Regex("""includeBuild\(\s*["']([^"']*build-logic)["']\s*\)""")
private val TAG_TOKEN_REGEX = Regex("\\{(module|jdk|version)\\}")

internal fun viewsRoot(project: Project, override: String?): File = viewsRoot(project.rootDir, project.getReactorConfig(), override)

internal fun viewsRoot(rootDir: File, config: ReactorConfig, override: String?): File {
	val configured = override.trimmedOrNull() ?: config.viewsRoot
	return if (configured != null) resolvePath(rootDir, configured) else rootDir / "build/views"
}

internal fun copyWrappers(fromDir: File, toDir: File, onlyIfChanged: Boolean = false) {
	fun copy(name: String, executable: Boolean = false) {
		val src = (fromDir / name).ifFile() ?: return
		val dest = toDir / name
		if (onlyIfChanged) src.copyIfChangedTo(dest) else src.copyFileTo(dest)
		if (executable) dest.setExecutable(true)
	}
	copy("gradlew", executable = true)
	copy("gradlew.bat")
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
		if (dir != null && dir.isDirectory) checkedDirs += dir.canonicalFile
		GitWorktreeOps.checkWorktreeIntegrity(
			label = name,
			worktreeDir = dir,
			expectedBranch = expectedBranch,
			requireClean = requireClean,
			expectedBranchPrefix = "expected uniform view branch",
			dirtyHint = dirtyHint,
			execRunner = execRunner
		)?.let { violations += it }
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

/// Links the scaffold's `build-logic` to the canonical `build-logic` directory (live parent or view copy)
/// so the view root and nested builds share a single included build.
internal fun linkScaffoldBuildLogic(target: File, externalBuildLogic: File? = null) {
	val canonical = externalBuildLogic?.ifDir()?.canonicalFile ?: target.buildLogicDir.ifDir() ?: return
	val scaffoldBuildLogic = target / "$DIR_PARENT_SCAFFOLD/${ReactorConfig.DIR_BUILD_LOGIC}"
	val linkTarget = if (externalBuildLogic != null) canonical.toPath() else File("../${ReactorConfig.DIR_BUILD_LOGIC}").toPath()
	if (Files.isSymbolicLink(scaffoldBuildLogic.toPath()) && runCatching { scaffoldBuildLogic.canonicalFile == canonical.canonicalFile }.getOrDefault(false)) return
	if (scaffoldBuildLogic.toPath().existsNoFollow()) {
		if (externalBuildLogic == null && scaffoldBuildLogic.isDirectory) return
		scaffoldBuildLogic.deleteTree()
	}
	scaffoldBuildLogic.parentFile?.ensureDir()
	try { Files.createSymbolicLink(scaffoldBuildLogic.toPath(), linkTarget) }
	catch (_: Exception) { copyTree(canonical, scaffoldBuildLogic) }
}

internal fun rewriteBuildLogicInclude(text: String, targetPath: String): String =
	INCLUDE_BUILD_LOGIC_PATTERN.replace(text) { "includeBuild(\"${targetPath.replace('\\', '/')}\")" }

/// Points the view's settings at the scaffold's `build-logic`, so a nested build and the view root include the same directory.
internal fun pointViewAtScaffoldBuildLogic(target: File, buildDirName: String) {
	val settings = target.settingsFile.ifFile() ?: return
	if (!(target / "${ReactorConfig.DIR_MODULES}/$buildDirName").buildLogicDir.isDirectory) return
	settings.writeUtf8IfChanged(rewriteBuildLogicInclude(settings.readUtf8(), "${ReactorConfig.DIR_MODULES}/$buildDirName/${ReactorConfig.DIR_BUILD_LOGIC}"))
}

internal fun wireNestedBuildScaffold(target: File, buildDirName: String, copyFromTarget: Boolean, externalBuildLogic: File? = null) {
	if (copyFromTarget) {
		copyBuildDefinition(target, target / DIR_PARENT_SCAFFOLD, listOf(ReactorConfig.FILE_GRADLE_PROPS), listOf(ReactorConfig.DIR_GRADLE))
		linkScaffoldBuildLogic(target, externalBuildLogic)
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

internal fun currentView(projectDir: File): File? = projectDir.takeIf { it.viewManifestFile.isFile }

/// Walks `dir` and its ancestors returning the nearest enclosing directory containing `.view.json`, or null.
internal fun findEnclosingView(dir: File): File? =
	runCatching { dir.canonicalFile }.getOrDefault(dir).findAncestorDir { it.viewManifestFile.isFile }
internal fun viewDirs(root: File): List<File> = root.childDirs.filter { it.viewManifestFile.isFile }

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
		GitWorktreeOps.checkRemovalHazard(worktree, p.repo, p.base, manifest.branch, cloneAdded = p.isCloneAdded())?.let { h ->
			fail("Refusing to $verb ${label(p, worktree)}: dirty=${h.dirty} unmerged=${h.unmerged} inProgress=${h.inProgress}; commit or pass --force")
		}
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
			val dest = target.toPath().resolve(relative)
			when {
				Files.isSymbolicLink(path) -> { Files.createDirectories(dest.parent); linkOrCopyTarget(path, dest) }
				Files.isDirectory(path) -> Files.createDirectories(dest)
				path.toFile().isNoiseFile() -> {}
				else -> path.toFile().copyFileTo(dest.toFile())
			}
		}
	}
}

/// Recreates a link when the host allows it, else copies the linked tree so a rename never leaves an empty folder.
private fun linkOrCopyTarget(link: Path, dest: Path) {
	if (Files.isSymbolicLink(dest)) Files.delete(dest)
	val linked = !dest.existsNoFollow() && runCatching { Files.createSymbolicLink(dest, Files.readSymbolicLink(link)) }.isSuccess
	if (!linked) copyTree(link.toFile().canonicalFile, dest.toFile())
}

/// Updates `reactor.view` inside `gradle.view.properties` while preserving all other view identity keys.
private fun updateViewSeeds(viewDir: File, targets: List<String>) {
	val propsFile = viewDir.viewPropsFile.ifFile() ?: return
	if (targets.isNotEmpty()) editPropertiesFile(propsFile) { setProperty(ReactorConfig.KEY_VIEW, targets.distinct().csv(",")) }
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

internal fun destroyView(viewDir: File, force: Boolean = false, keepBranches: Boolean = false) {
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
	val branchesToDelete = if (manifest.branch.isNotBlank() && !keepBranches) {
		manifest.participants.filter { !it.isCloneAdded() && it.repo.isDirectory }.map { it.repo to manifest.branch }
	} else emptyList()
	GitWorktreeOps.cleanupWorktrees(worktreesToRemove, branchesToDelete, targetDir = viewDir, forceDeleteBranches = false)
}
