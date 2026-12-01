package org.jbax.view

import org.gradle.api.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*
import java.time.*
import java.util.concurrent.*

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

	fun effectiveDir(): File = worktree ?: repo

	fun worktreeUnder(viewDir: File): File =
		if (kind == KIND_PRIVATE_TESTS) File(viewDir, "${ReactorConfig.DIR_TESTS}/$name")
		else File(viewDir, "${ReactorConfig.DIR_MODULES}/$name")

	fun repoGit(): GitRepo = GitRepo(repo)

	fun worktreeGit(): GitRepo = GitRepo(worktree ?: throw GradleException("Missing worktree for $name"))

	companion object {
		const val KIND_MODULE = "module"
		const val KIND_NESTED_BUILD = "nested-build"
		const val KIND_PRIVATE_TESTS = "private-tests"
		const val ORIGIN_CLONE_ADDED = "clone-added"
		const val FIELD_NAME = "name"
		const val FIELD_KIND = "kind"
		const val FIELD_ORIGIN = "origin"
		const val FIELD_REPO = "repo"
		const val FIELD_WORKTREE = "worktree"
		const val FIELD_BASE = "base"
		const val FIELD_BRANCH = "branch"
		const val FIELD_ROLE = "role"
		const val FIELD_TAG = "tag"
		const val FIELD_MODULE = "module"

		fun fromMap(map: Map<String, Any?>): ViewParticipant = ViewParticipant(
			name = map[FIELD_NAME]?.toString().orEmpty(),
			kind = map[FIELD_KIND]?.toString() ?: KIND_MODULE,
			origin = map[FIELD_ORIGIN]?.toString(),
			repo = File(map[FIELD_REPO]?.toString().orEmpty()),
			worktree = map[FIELD_WORKTREE]?.toString()?.takeIf { it.isNotBlank() }?.let(::File),
			base = map[FIELD_BASE]?.toString() ?: ReactorConfig.HEAD,
			branch = map[FIELD_BRANCH]?.toString().orEmpty(),
			role = map[FIELD_ROLE]?.toString(),
			tag = map[FIELD_TAG]?.toString(),
			module = map[FIELD_MODULE]?.toString(),
			raw = map
		)
	}
}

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
	fun requireKind(expected: ReactorViewKind, target: File) {
		if (kind != expected) throw GradleException("Expected ${expected.id} view at $target, found '$rawKind'")
	}

	fun resolvedReactorModulesDir(): File? =
		reactorModulesDir
			?: participants.firstOrNull { !it.isCloneAdded() && it.kind != ViewParticipant.KIND_PRIVATE_TESTS }?.repo?.parentFile
			?: retiredParticipants.firstOrNull { it.kind != ViewParticipant.KIND_PRIVATE_TESTS }?.repo?.parentFile
			?: if (kind == ReactorViewKind.SHARED) modulesDir else null

	fun orderedParticipants(): List<ViewParticipant> {
		val byName = participants.associateBy { it.name }
		val resolved = order + byName.keys.filterNot { it in order }
		return resolved.mapNotNull { byName[it] }
	}

	/// Returns an editable [JsonDocument] initialized from this manifest's persisted fields.
	fun edit(): JsonDocument = JsonDocument.of(raw)

	companion object {
		const val FIELD_SCHEMA = "schema"
		const val FIELD_KIND = "kind"
		const val FIELD_VIEW = "view"
		const val FIELD_SOURCE_VIEW = "sourceView"
		const val FIELD_MODE = "mode"
		const val FIELD_BRANCH = "branch"
		const val FIELD_TIMESTAMP = "timestamp"
		const val FIELD_TAG = "tag"
		const val FIELD_MODULES_DIR = "modulesDir"
		const val FIELD_REACTOR_MODULES_DIR = "reactorModulesDir"
		const val FIELD_TARGETS = "targets"
		const val FIELD_MODULES = "modules"
		const val FIELD_ORDER = "order"
		const val FIELD_CYCLES = "cycles"
		const val FIELD_PLAN_HASH = "planHash"
		const val FIELD_CREATED_AT = "createdAt"
		const val FIELD_PARENT = "parent"
		const val FIELD_PARENT_REPO = "parentRepo"
		const val FIELD_PARENT_WORKTREE = "parentWorktree"
		const val FIELD_PARTICIPANTS = "participants"
		const val FIELD_RETIRED = "retired"
		const val FIELD_RETIRED_PARTICIPANTS = "retiredParticipants"

		fun read(viewDir: File): ViewManifest {
			val file = File(viewDir, ReactorConfig.FILE_VIEW_MANIFEST)
			if (!file.isFile) throw GradleException("Missing view manifest: $file")
			return fromMap(JsonDocument.read(file).toMap())
		}

		fun readOrNull(viewDir: File): ViewManifest? = runCatching { read(viewDir) }.getOrNull()

		@Suppress("UNCHECKED_CAST")
		fun fromMap(map: Map<String, Any?>): ViewManifest {
			val rawKind = map[FIELD_KIND]?.toString().orEmpty()
			val participantMaps = (map[FIELD_PARTICIPANTS] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
			val retiredParticipantMaps = (map[FIELD_RETIRED_PARTICIPANTS] as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()
			return ViewManifest(
				view = map[FIELD_VIEW]?.toString().orEmpty(),
				kind = ReactorViewKind.parseOrNull(rawKind),
				rawKind = rawKind,
				mode = map[FIELD_MODE]?.toString(),
				branch = map[FIELD_BRANCH]?.toString().orEmpty(),
				timestamp = map[FIELD_TIMESTAMP]?.toString().orEmpty(),
				tag = map[FIELD_TAG]?.toString(),
				modulesDir = map[FIELD_MODULES_DIR]?.toString()?.takeIf { it.isNotBlank() }?.let(::File),
				reactorModulesDir = map[FIELD_REACTOR_MODULES_DIR]?.toString()?.takeIf { it.isNotBlank() }?.let(::File),
				targets = ViewSupport.strings(map[FIELD_TARGETS]),
				modules = ViewSupport.strings(map[FIELD_MODULES]),
				order = ViewSupport.strings(map[FIELD_ORDER]),
				planHash = map[FIELD_PLAN_HASH]?.toString(),
				createdAt = map[FIELD_CREATED_AT]?.toString(),
				parentRepo = map[FIELD_PARENT_REPO]?.toString()?.takeIf { it.isNotBlank() }?.let(::File),
				parentWorktree = map[FIELD_PARENT_WORKTREE]?.toString()?.takeIf { it.isNotBlank() }?.let(::File),
				participants = participantMaps.map(ViewParticipant::fromMap),
				retired = ViewSupport.strings(map[FIELD_RETIRED]),
				retiredParticipants = retiredParticipantMaps.map(ViewParticipant::fromMap),
				raw = map
			)
		}
	}
}

internal object ViewSupport {
	const val DIR_RETIRED = ".retired"
	const val DIR_PARENT_SCAFFOLD = "parent-scaffold"
	const val LABEL_WORKTREE_VIEWS = "Worktree views"
	private val jvmLocks = ConcurrentHashMap<String, Any>()
	private val SLUG_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
	private val RELEASE_TAG_REGEX = Regex("^[A-Za-z0-9_.-]+_jdk[0-9]+\\.[0-9].*$")
	private val COPY_EXCLUDED_DIRS = ReactorConfig.GENERATED_DIRS + "logs"
	private val INCLUDE_BUILD_LOGIC_PATTERN = Regex("""includeBuild\(\s*["'](?:\./)?build-logic["']\s*\)""")

	fun viewsRoot(project: Project, override: String?): File =
		viewsRoot(project.rootDir, project.getReactorConfig(), override)

	fun viewsRoot(rootDir: File, config: ReactorConfig, override: String?): File {
		val configured = override?.takeIf { it.isNotBlank() }
			?: config.value(ReactorConfig.KEY_VIEWS_ROOT, "").takeIf { it.isNotBlank() }
		return if (configured != null) resolvePath(rootDir, configured) else File(rootDir, "build/views")
	}

	fun wrapperFile(dir: File): File =
		File(dir, if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "gradlew.bat" else "gradlew")

	fun copyWrappers(fromDir: File, toDir: File) {
		File(fromDir, "gradlew").takeIf { it.isFile }?.let { unix ->
			val dest = File(toDir, "gradlew")
			Files.copy(unix.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
			dest.setExecutable(true)
		}
		File(fromDir, "gradlew.bat").takeIf { it.isFile }?.let { win ->
			Files.copy(win.toPath(), File(toDir, "gradlew.bat").toPath(), StandardCopyOption.REPLACE_EXISTING)
		}
	}

	fun copyBuildDefinition(
		fromDir: File,
		toDir: File,
		files: List<String> = listOf(ReactorConfig.FILE_BUILD),
		dirs: List<String> = listOf(ReactorConfig.DIR_GRADLE, ReactorConfig.DIR_BUILD_LOGIC)
	) {
		toDir.mkdirs()
		copyWrappers(fromDir, toDir)
		files.forEach { name ->
			File(fromDir, name).takeIf { it.isFile }?.let { file ->
				Files.copy(file.toPath(), File(toDir, name).toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
		}
		dirs.forEach { name -> copyTree(File(fromDir, name), File(toDir, name)) }
	}

	fun requireCleanWorktree(module: String, worktree: File, expectedBranch: String, dirtyHint: String = "") {
		if (!worktree.isDirectory) throw GradleException("Missing worktree: $worktree")
		val git = GitRepo(worktree)
		git.inProgressOperation()?.let { throw GradleException("$module has an in-progress Git operation: $it") }
		val branchName = git.branch() ?: "detached:${git.abbrevRef()}"
		if (branchName != expectedBranch) {
			throw GradleException("Wrong branch in $module: $branchName (expected $expectedBranch). Fix: git -C $worktree checkout $expectedBranch")
		}
		if (!git.isClean()) throw GradleException("Dirty worktree: $worktree$dirtyHint")
	}

	/// Finds the most recent `.retired/<name>-*` archive for a removed reactor participant, if one exists.
	fun findArchivedRepo(manifest: ViewManifest, p: ViewParticipant): File? {
		val archiveRoot = manifest.resolvedReactorModulesDir()?.let { File(it, DIR_RETIRED) } ?: return null
		if (!archiveRoot.isDirectory) return null
		return archiveRoot.listFiles()
			?.filter { it.isDirectory && it.name.startsWith("${p.name}-") && GitRepo(it).isGitRepo() }
			?.maxByOrNull { it.name }
	}

	/// Classification of a participant whose backing reactor repository is missing.
	enum class RemovedRepoState { CLEAN_ARCHIVED, COMMITTED_ARCHIVED, ORPHANED_NO_GIT }

	/// Inspects a removed reactor participant by checking its `.retired/` archive (when present) or worktree Git validity.
	fun inspectRemovedRepo(manifest: ViewManifest, p: ViewParticipant): Pair<RemovedRepoState, File?> {
		val archive = findArchivedRepo(manifest, p)
		if (archive != null) {
			val archiveGit = GitRepo(archive)
			val hasBranch = archiveGit.branchExists(manifest.branch)
			val commits = if (hasBranch) archiveGit.commitCount("${p.base}..${manifest.branch}") else 0
			return (if (commits > 0) RemovedRepoState.COMMITTED_ARCHIVED else RemovedRepoState.CLEAN_ARCHIVED) to archive
		}
		return RemovedRepoState.ORPHANED_NO_GIT to null
	}

	/// Inspects structural drift between a worktree clone and its backing reactor
	/// (new modules added in clone, retired modules, modules deleted in reactor, and newly required reactor deps).
	fun inspectTopology(
		viewDir: File,
		manifest: ViewManifest,
		ignoredDirs: Set<String> = reactorIgnoredDirectories
	): ViewTopologyReport {
		val knownNames = manifest.participants.map { it.name }.toSet()
		val modulesDir = manifest.modulesDir ?: File(viewDir, ReactorConfig.DIR_MODULES)
		val untrackedClone = if (modulesDir.isDirectory) {
			discoverReactorModules(modulesDir, ignoredDirs)
				.filter { it.name !in knownNames && !Files.isSymbolicLink(it.toPath()) }
				.sortedBy { it.name }
		} else {
			emptyList()
		}
		val cloneAdded = manifest.participants.filter { it.isCloneAdded() }
		val removedInReactor = manifest.participants.filter { !it.isCloneAdded() && !it.repo.isDirectory }
		val reactorRoot = manifest.resolvedReactorModulesDir()
		val plannableMode = manifest.mode == null || manifest.mode in setOf(ReactorViewPlanner.MODE_DEPENDENCIES, ReactorViewPlanner.MODE_DEPENDENTS)
		val addedInReactor = if (manifest.kind == ReactorViewKind.WORKTREE && plannableMode && reactorRoot != null && reactorRoot.isDirectory && manifest.targets.isNotEmpty()) {
			val reactorModules = discoverReactorModules(reactorRoot, ignoredDirs)
			val existingByName = reactorModules.associateBy { it.name }
			val validTargets = manifest.targets.filter { it in existingByName }
			if (validTargets.isNotEmpty()) {
				val plan = planReactorModules(
					moduleDirs = reactorModules,
					view = manifest.view,
					targets = validTargets,
					mode = manifest.mode ?: ReactorViewPlanner.MODE_DEPENDENCIES
				)
				plan.modules
					.filter { it !in knownNames && it !in manifest.retired }
					.mapNotNull { existingByName[it] }
					.sortedBy { it.name }
			} else {
				emptyList()
			}
		} else {
			emptyList()
		}
		return ViewTopologyReport(
			untrackedCloneModules = untrackedClone,
			cloneAddedParticipants = cloneAdded,
			retiredModules = manifest.retired,
			removedInReactor = removedInReactor,
			addedInReactor = addedInReactor
		)
	}

	/// Enforces that every active module and test worktree in a cloned view sits on the exact same
	/// uniform view branch with no detached HEADs, switched branches, untracked module dirs, or in-progress Git operations.
	fun validateWorktreeTree(
		viewDir: File,
		manifest: ViewManifest,
		requireClean: Boolean = false,
		dirtyHint: String = "",
		execRunner: ((File, List<String>) -> Pair<Int, String>)? = null
	) {
		val expectedBranch = manifest.branch.trim()
		if (expectedBranch.isEmpty()) throw GradleException("Worktree view manifest at $viewDir has no expected branch")
		val violations = mutableListOf<String>()
		val checkedDirs = mutableSetOf<File>()
		val knownNames = manifest.participants.map { it.name }.toSet()

		fun checkWorktree(name: String, dir: File?) {
			if (dir == null || !dir.isDirectory) {
				violations += "$name: missing worktree directory ($dir)"
				return
			}
			checkedDirs += dir.canonicalFile
			val git = GitRepo(dir, execRunner)
			if (!git.isGitRepo()) {
				violations += "$name ($dir): not a Git worktree"
				return
			}
			git.inProgressOperation()?.let { op ->
				violations += "$name ($dir): in-progress Git operation '$op' (resolve or abort before continuing)"
				return
			}
			val actualBranch = git.branch()
			if (actualBranch != expectedBranch) {
				val state = actualBranch ?: "detached HEAD (${git.shortSha() ?: "?"})"
				violations += "$name ($dir): on '$state', expected uniform view branch '$expectedBranch' (fix: git -C $dir checkout $expectedBranch)"
			}
			if (requireClean && !git.isClean()) {
				violations += "$name ($dir): Dirty worktree$dirtyHint"
			}
		}

		manifest.orderedParticipants()
			.filterNot { it.name in manifest.retired }
			.forEach { p -> checkWorktree(p.name, p.worktree) }

		manifest.modulesDir?.takeIf { it.isDirectory }?.listFiles()
			?.filter { it.isDirectory && it.canonicalFile !in checkedDirs && !Files.isSymbolicLink(it.toPath()) }
			?.sortedBy { it.name }
			?.forEach { extra ->
				val isModuleDir = File(extra, ReactorConfig.FILE_BUILD).exists() || extra.isNestedBuild()
				if (isModuleDir && extra.name !in knownNames && extra.name !in reactorIgnoredDirectories) {
					violations += "${extra.name} ($extra): unregistered module directory in clone (register with ./gradlew viewAddModule --view=${manifest.view} --module=${extra.name})"
				} else if (GitRepo(extra, execRunner).isGitRepo()) {
					checkWorktree(extra.name, extra)
				}
			}

		if (violations.isNotEmpty()) {
			throw GradleException(
				"Worktree branch-uniformity invariant violated in view '${manifest.view}' (required branch: $expectedBranch):\n" +
					violations.joinToString("\n") { " - $it" }
			)
		}
	}

	fun requireReadyBaseRepo(module: String, repo: File, expectedBase: String) {
		val git = GitRepo(repo)
		val current = git.branch().orEmpty()
		if (current != expectedBase) throw GradleException("$module reactor repo is on '$current', expected '$expectedBase'")
		if (!git.isClean()) throw GradleException("$module reactor repo is dirty")
		git.inProgressOperation()?.let { throw GradleException("$module has an in-progress Git operation: $it") }
	}

	fun linkOrCopyParentScaffold(target: File, buildDirName: String) {
		val link = File(target, "${ReactorConfig.DIR_MODULES}/$buildDirName")
		val scaffold = File(target, DIR_PARENT_SCAFFOLD)
		try {
			Files.createSymbolicLink(link.toPath(), File("../$DIR_PARENT_SCAFFOLD").toPath())
		} catch (_: Exception) {
			copyTree(scaffold, link)
			File(link, "gradlew").takeIf { it.isFile }?.setExecutable(true)
		}
	}

	/// Links the scaffold's `build-logic` to the view's own copy so both include one build instead of two directories.
	fun linkScaffoldBuildLogic(target: File) {
		val canonical = File(target, ReactorConfig.DIR_BUILD_LOGIC)
		val scaffoldBuildLogic = File(target, "$DIR_PARENT_SCAFFOLD/${ReactorConfig.DIR_BUILD_LOGIC}")
		if (!canonical.isDirectory || scaffoldBuildLogic.exists()) return
		try {
			Files.createSymbolicLink(scaffoldBuildLogic.toPath(), File("../${ReactorConfig.DIR_BUILD_LOGIC}").toPath())
		} catch (_: Exception) {
			copyTree(canonical, scaffoldBuildLogic)
		}
	}

	/// Points the view's settings at the scaffold's `build-logic`, so a nested build and the view root include the same
	/// directory. Gradle dedupes included builds by path, so the two spellings must be identical.
	fun pointViewAtScaffoldBuildLogic(target: File, buildDirName: String) {
		val settings = File(target, ReactorConfig.FILE_SETTINGS)
		if (!settings.isFile) return
		val scaffoldModules = File(target, "${ReactorConfig.DIR_MODULES}/$buildDirName")
		if (!File(scaffoldModules, ReactorConfig.DIR_BUILD_LOGIC).isDirectory) return
		val text = settings.readText()
		val rewritten = INCLUDE_BUILD_LOGIC_PATTERN.replace(
			text,
			"includeBuild(\"${ReactorConfig.DIR_MODULES}/$buildDirName/${ReactorConfig.DIR_BUILD_LOGIC}\")"
		)
		if (rewritten != text) settings.writeText(rewritten)
	}

	fun rewriteRefreshHook(root: File, oldDir: File, targetDir: File, newSlug: String, deleteOld: Boolean = false) {
		val oldHook = File(root, "${ReactorConfig.DIR_VIEW_REFRESH}/${oldDir.name}.${ReactorConfig.FILE_SETTINGS}")
		if (!oldHook.isFile) return
		File(root, "${ReactorConfig.DIR_VIEW_REFRESH}/$newSlug.${ReactorConfig.FILE_SETTINGS}").writeText(
			oldHook.readText().replace(oldDir.absoluteFile.invariantSeparatorsPath, targetDir.absoluteFile.invariantSeparatorsPath)
		)
		val settings = File(targetDir, ReactorConfig.FILE_SETTINGS)
		if (settings.isFile) {
			settings.writeText(settings.readText().replace("/${oldDir.name}.${ReactorConfig.FILE_SETTINGS}", "/$newSlug.${ReactorConfig.FILE_SETTINGS}"))
		}
		if (deleteOld) oldHook.delete()
	}

	fun rollbackWorktrees(
		created: List<Pair<File, File>>,
		target: File,
		root: File? = null,
		slug: String? = null,
		branchesToDelete: List<File> = emptyList(),
		branchName: String? = null
	) {
		created.reversed().forEach { (repo, worktree) -> GitRepo(repo).removeWorktree(worktree) }
		(created.map { it.first } + branchesToDelete).distinct().forEach { repo -> GitRepo(repo).pruneWorktrees() }
		if (!branchName.isNullOrBlank()) {
			branchesToDelete.forEach { repo -> runCatching { GitRepo(repo).deleteBranch(branchName) } }
		}
		target.deleteRecursively()
		if (root != null && slug != null) {
			File(root, "${ReactorConfig.DIR_VIEW_REFRESH}/$slug.${ReactorConfig.FILE_SETTINGS}").delete()
		}
	}

	fun currentView(projectDir: File): File? =
		projectDir.takeIf { File(it, ReactorConfig.FILE_VIEW_MANIFEST).isFile }

	fun strings(value: Any?): List<String> = (value as? List<*>)?.map { it.toString() }.orEmpty()

	fun writeManifest(viewDir: File, manifest: JsonDocument) {
		manifest.writeTo(File(viewDir, ReactorConfig.FILE_VIEW_MANIFEST))
	}

	fun writeManifest(viewDir: File, manifest: Map<String, Any?>) {
		writeManifest(viewDir, JsonDocument.of(manifest))
	}

	fun withLock(root: File, name: String = ".reactor-view.lock", action: () -> Unit) {
		Files.createDirectories(root.toPath())
		val key = File(root, name).absolutePath
		val monitor = jvmLocks.computeIfAbsent(key) { Any() }
		synchronized(monitor) {
			RandomAccessFile(File(root, name), "rw").use { file ->
				val lock = try {
					file.channel.tryLock()
				} catch (_: java.nio.channels.OverlappingFileLockException) {
					null
				}
				if (lock == null) throw GradleException("Another reactor view operation holds $root/$name")
				lock.use { action() }
			}
		}
	}

	fun copyTree(source: File, target: File) {
		if (!source.isDirectory) return
		Files.walk(source.toPath()).use { stream ->
			stream.forEach { path ->
				val relative = source.toPath().relativize(path)
				if (relative.any { it.fileName.toString() in COPY_EXCLUDED_DIRS }) return@forEach
				val name = path.fileName.toString()
				val dest = target.toPath().resolve(relative)
				if (Files.isSymbolicLink(path)) {
					Files.createDirectories(dest.parent)
					linkOrCopyTarget(path, dest)
					return@forEach
				}
				if (Files.isDirectory(path)) {
					Files.createDirectories(dest)
					return@forEach
				}
				if (name == ReactorConfig.NOISE_FILE_DS_STORE || name.endsWith(".log")) return@forEach
				Files.createDirectories(dest.parent)
				Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING)
			}
		}
	}

	/// Recreates a link when the host allows it, else copies the linked tree so a rename never leaves an empty folder.
	private fun linkOrCopyTarget(link: Path, dest: Path) {
		if (Files.isSymbolicLink(dest)) Files.delete(dest)
		val linked = !Files.exists(dest, LinkOption.NOFOLLOW_LINKS) &&
			runCatching { Files.createSymbolicLink(dest, Files.readSymbolicLink(link)) }.isSuccess
		if (!linked) copyTree(link.toFile().canonicalFile, dest.toFile())
	}

	fun writeProperties(viewDir: File, values: Map<String, String>) {
		PropertiesFile.create().setAll(values).save(File(viewDir, ReactorConfig.FILE_VIEW_PROPS))
	}

	/// Updates `reactor.view` inside `gradle.view.properties` while preserving all other view identity keys.
	fun updateViewSeeds(viewDir: File, targets: List<String>) {
		val propsFile = File(viewDir, ReactorConfig.FILE_VIEW_PROPS)
		if (!propsFile.isFile || targets.isEmpty()) return
		PropertiesFile.read(propsFile)
			.set(ReactorConfig.KEY_VIEW, targets.distinct().joinToString(","))
			.save()
	}

	private val TAG_TOKEN_REGEX = Regex("\\{(module|jdk|version)\\}")

	private fun releaseTagRegex(module: String, tagFormat: String?): Regex {
		val trimmed = tagFormat?.trim().orEmpty()
		if (trimmed.isEmpty()) return RELEASE_TAG_REGEX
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
		sb.append('$')
		return Regex(sb.toString())
	}

	private fun timestamp(value: String?, fallback: Long): Long =
		value?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: fallback

	fun availableViews(root: File, kinds: Set<ReactorViewKind>, notBefore: Long? = null, limit: Int = 20): List<String> =
		root.listFiles()?.filter { it.isDirectory && File(it, ReactorConfig.FILE_VIEW_MANIFEST).isFile }
			?.mapNotNull { dir ->
				val manifest = ViewManifest.readOrNull(dir) ?: return@mapNotNull null
				if (manifest.kind !in kinds) return@mapNotNull null
				val stamp = timestamp(manifest.createdAt, File(dir, ReactorConfig.FILE_VIEW_MANIFEST).lastModified())
				if (notBefore != null && stamp < notBefore) return@mapNotNull null
				stamp to dir.name
			}?.sortedWith(compareByDescending<Pair<Long, String>> { it.first }.thenBy { it.second })
			?.take(limit)?.map { it.second }.orEmpty()

	fun context(root: File): Pair<Long?, Set<String>> {
		val views = root.listFiles()?.filter { it.isDirectory && File(it, ReactorConfig.FILE_VIEW_MANIFEST).isFile }.orEmpty()
		val newest = views.maxByOrNull { File(it, ReactorConfig.FILE_VIEW_MANIFEST).lastModified() } ?: return null to emptySet()
		val manifest = ViewManifest.readOrNull(newest) ?: return null to emptySet()
		val stamp = timestamp(manifest.createdAt, File(newest, ReactorConfig.FILE_VIEW_MANIFEST).lastModified())
		return stamp to manifest.modules.toSet()
	}

	fun availableTags(reactorRoot: File, after: Long? = null, modules: Set<String> = emptySet(), limit: Int = 20, tagFormat: String? = null): List<String> =
		reactorRoot.listFiles()?.filter { it.isDirectory && GitRepo(it).isGitRepo() && (modules.isEmpty() || it.name in modules) }
			?.flatMap { repo ->
				val pattern = releaseTagRegex(repo.name, tagFormat)
				runCatching {
					GitRepo(repo).run("for-each-ref", "--sort=-creatordate", "--format=%(creatordate:iso-strict)\t%(refname:short)", "refs/tags")
						.lineSequence().mapNotNull { line ->
							val parts = line.split('\t', limit = 2)
							if (parts.size != 2) return@mapNotNull null
							val tag = parts[1]
							if (!pattern.matches(tag)) return@mapNotNull null
							val at = timestamp(parts[0], File(repo, ReactorConfig.DIR_GIT).lastModified())
							if (after != null && at < after) return@mapNotNull null
							at to tag
						}.toList()
				}.getOrDefault(emptyList())
			}?.sortedByDescending { it.first }?.map { it.second }?.distinct()?.take(limit).orEmpty()

	fun validateSlug(value: String) {
		if (!SLUG_REGEX.matches(value) || value.contains("..")) {
			throw GradleException("Invalid slug '$value': use letters/digits followed by letters, digits, '.', '_' or '-'")
		}
	}

	fun validateBranchName(value: String) {
		val invalid = value.isEmpty() ||
			value.startsWith("-") || value.startsWith("/") || value.endsWith("/") ||
			value.startsWith(".") || value.endsWith(".") || value.endsWith(".lock") ||
			value.contains("..") || value.contains("//") || value.contains("@{") ||
			value.contains("/.") || value.contains(".lock/") ||
			value.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f || it in "~^:?*[\\" }
		if (invalid) {
			throw GradleException("Invalid Git branch name '$value'")
		}
	}

	fun usage(task: String, args: String) = "Usage: ./gradlew $task $args"

	fun availableLine(label: String, values: List<String>) =
		if (values.isEmpty()) "$label: none" else "$label (most recent first): ${values.joinToString(", ")}"

	fun destroy(viewDir: File, root: File, force: Boolean = false, keepBranches: Boolean = false) {
		val manifest = ViewManifest.read(viewDir)
		if (manifest.kind != ReactorViewKind.WORKTREE && manifest.kind != ReactorViewKind.RELEASE_TAG) {
			throw GradleException("Refusing to destroy view kind: ${manifest.rawKind}")
		}
		val entries = manifest.participants.mapNotNull { p ->
			val wt = p.worktree
			if (wt != null && wt.isDirectory) p to wt else null
		}
		if (!force) {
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
				if (dirty || unmerged || inProgress) {
					throw GradleException("Refusing to destroy $worktree: dirty=$dirty unmerged=$unmerged inProgress=$inProgress; commit or pass --force")
				}
			}
			val untracked = inspectTopology(viewDir, manifest).untrackedCloneModules
			if (untracked.isNotEmpty()) {
				throw GradleException("Refusing to destroy $viewDir: unregistered new module(s) present: ${untracked.joinToString(", ") { it.name }}; register with viewAddModule or pass --force")
			}
		}
		val worktreesToRemove = entries
			.filter { (p, _) -> !p.isCloneAdded() && p.repo.isDirectory }
			.map { (p, wt) -> p.repo to wt } +
			listOfNotNull(manifest.parentRepo?.takeIf { it.isDirectory }?.let { pr -> manifest.parentWorktree?.let { pw -> pr to pw } })
		val branchesToDelete = if (manifest.branch.isNotBlank() && !keepBranches) {
			manifest.participants.filter { !it.isCloneAdded() && it.repo.isDirectory }.map { it.repo }
		} else emptyList()
		rollbackWorktrees(worktreesToRemove, viewDir, root, viewDir.name, branchesToDelete, manifest.branch)
		manifest.participants.filter { !it.isCloneAdded() && it.repo.isDirectory }.map { it.repo }.distinct().forEach { GitRepo(it).pruneWorktrees() }
	}
}
