package org.jbax.view

import org.gradle.api.logging.*
import org.jbax.*
import java.io.*
import java.time.*

/// Participating Git repository tracked inside a pure Git worktree session.
internal data class SessionRepoEntry(
	val name: String,
	val path: File,
	val baseBranch: String,
	val baseCommit: String
)

/// Single parallel worktree slot tracked inside a session.
internal data class SessionSlotEntry(
	val name: String,
	val path: File,
	val branch: String,
	val verifiedCommits: Map<String, String> = emptyMap(),
	val merged: Boolean = false
) {
	fun worktreeFor(repo: SessionRepoEntry, multiRepo: Boolean): File = if (multiRepo) path / repo.name else path

	fun singleVerifiedCommit(): String? = if (verifiedCommits.size == 1) verifiedCommits.values.single() else null
}

/// Resolved session directory and optional slot inferred from the caller's working directory.
internal data class ResolvedSessionContext(
	val sessionDir: File,
	val inferredSlot: String?
)

/// Persistent session manifest stored at `<viewsDir>/<session>/session.properties` using standard
/// lossless `java.util.Properties` escaping.
internal data class WorktreeSessionManifest(
	val sessionDir: File,
	val session: String,
	val targetDir: File,
	val multiRepo: Boolean,
	val subpath: String,
	val repos: List<SessionRepoEntry>,
	val slots: List<SessionSlotEntry>,
	val setupCommand: String?,
	val verifyCommand: String?,
	val preMergeCommand: String?,
	val createdAt: String
) {
	val targetRepo: File get() = if (multiRepo) targetDir else repos.single().path
	val baseBranch: String get() = repos.first().baseBranch
	val baseCommit: String get() = repos.first().baseCommit

	fun slot(name: String): SessionSlotEntry =
		slots.firstOrNull { it.name == name } ?: fail("Unknown slot '$name' in session '$session' (available: ${slots.map { it.name }.csv()})")

	fun metaFile(slotName: String): File = sessionDir / "$DIR_META/$slotName.properties"
	fun scratchDir(slotName: String, repoName: String? = null): File =
		if (multiRepo && repoName != null) sessionDir / "$DIR_SCRATCH/$slotName/$repoName" else sessionDir / "$DIR_SCRATCH/$slotName"

	fun hookContext(slot: SessionSlotEntry, repo: SessionRepoEntry): GitViewHookContext {
		val wtRoot = slot.worktreeFor(repo, multiRepo)
		val workDir = if (subpath.isEmpty()) wtRoot else wtRoot / subpath
		return GitViewHookContext(
			session = session,
			slot = slot.name,
			repoName = repo.name,
			worktreeRoot = wtRoot,
			workDir = workDir,
			targetRepo = repo.path,
			scratchDir = scratchDir(slot.name, repo.name),
			baseBranch = repo.baseBranch,
			branch = slot.branch,
			subpath = subpath
		)
	}

	fun withSlotUpdate(slotName: String, transform: (SessionSlotEntry) -> SessionSlotEntry): WorktreeSessionManifest =
		copy(slots = slots.map { if (it.name == slotName) transform(it) else it })

	fun save() {
		val entries = linkedMapOf<String, String>()
		entries[KEY_SCHEMA] = "1"
		entries[KEY_KIND] = KIND_GIT_SESSION
		entries[KEY_SESSION] = session
		entries[KEY_TARGET_DIR] = targetDir.canonicalPath
		entries[KEY_TARGET_REPO] = targetRepo.canonicalPath
		entries[KEY_MULTI_REPO] = multiRepo.toString()
		if (subpath.isNotEmpty()) entries[KEY_SUBPATH] = subpath
		if (!multiRepo) {
			entries[KEY_BASE_BRANCH] = repos.single().baseBranch
			entries[KEY_BASE_COMMIT] = repos.single().baseCommit
		}
		entries[KEY_REPOS] = repos.map { it.name }.csv(",")
		repos.forEach { r ->
			entries["repo.${r.name}.path"] = r.path.canonicalPath
			entries["repo.${r.name}.baseBranch"] = r.baseBranch
			entries["repo.${r.name}.baseCommit"] = r.baseCommit
		}
		setupCommand?.let { entries[KEY_SETUP_COMMAND] = it }
		verifyCommand?.let { entries[KEY_VERIFY_COMMAND] = it }
		preMergeCommand?.let { entries[KEY_PRE_MERGE_COMMAND] = it }
		entries[KEY_CREATED_AT] = createdAt
		entries[KEY_SLOTS] = slots.map { it.name }.csv(",")
		slots.forEach { s ->
			entries["slot.${s.name}.path"] = s.path.canonicalPath
			entries["slot.${s.name}.branch"] = s.branch
			if (!multiRepo) s.singleVerifiedCommit()?.let { entries["slot.${s.name}.verifiedCommit"] = it }
			s.verifiedCommits.entries.sortedBy { it.key }.forEach { (repoName, sha) ->
				entries["slot.${s.name}.verifiedCommit.$repoName"] = sha
			}
			if (s.merged) entries["slot.${s.name}.merged"] = "true"
		}
		writePropertiesFile(sessionDir / FILE_SESSION_PROPS, entries)
	}

	fun writeSlotMeta(entry: SessionSlotEntry, verifiedAt: String? = null) {
		val entries = linkedMapOf<String, String>()
		entries[KEY_SESSION] = session
		entries["slot"] = entry.name
		entries["path"] = entry.path.canonicalPath
		entries["branch"] = entry.branch
		if (!multiRepo) {
			entries[KEY_BASE_COMMIT] = repos.single().baseCommit
			entry.singleVerifiedCommit()?.let { entries["verifiedCommit"] = it }
		}
		entry.verifiedCommits.entries.sortedBy { it.key }.forEach { (repoName, sha) ->
			entries["verifiedCommit.$repoName"] = sha
		}
		verifiedAt?.let { entries["verifiedAt"] = it }
		writePropertiesFile(metaFile(entry.name), entries)
	}

	companion object {
		const val FILE_SESSION_PROPS = "session.properties"
		const val DIR_META = ".meta"
		const val DIR_SCRATCH = ".scratch"
		const val KIND_GIT_SESSION = "git-session"
		const val KEY_SCHEMA = "schema"
		const val KEY_KIND = "kind"
		const val KEY_SESSION = "session"
		const val KEY_TARGET_DIR = "targetDir"
		const val KEY_TARGET_REPO = "targetRepo"
		const val KEY_MULTI_REPO = "multiRepo"
		const val KEY_SUBPATH = "subpath"
		const val KEY_BASE_BRANCH = "baseBranch"
		const val KEY_BASE_COMMIT = "baseCommit"
		const val KEY_REPOS = "repos"
		const val KEY_SETUP_COMMAND = "setupCommand"
		const val KEY_VERIFY_COMMAND = "verifyCommand"
		const val KEY_PRE_MERGE_COMMAND = "preMergeCommand"
		const val KEY_CREATED_AT = "createdAt"
		const val KEY_SLOTS = "slots"

		fun isSessionDir(dir: File): Boolean = (dir / FILE_SESSION_PROPS).isFile

		fun read(sessionDir: File): WorktreeSessionManifest {
			val file = (sessionDir / FILE_SESSION_PROPS).ifFile() ?: fail("Missing session manifest: ${(sessionDir / FILE_SESSION_PROPS).absolutePath}")
			val props = readPropertiesFile(file)
			val session = props.trimmed(KEY_SESSION) ?: sessionDir.name
			val targetDir = File(props.trimmed(KEY_TARGET_DIR) ?: props.trimmed(KEY_TARGET_REPO) ?: fail("Missing '$KEY_TARGET_DIR' in ${file.absolutePath}"))
			val multiRepo = props.optionalBoolean(KEY_MULTI_REPO)
			val subpath = props.trimmed(KEY_SUBPATH).orEmpty()
			val repoNames = parseCsvList(props[KEY_REPOS].orEmpty())
			val repos = if (repoNames.isNotEmpty()) {
				repoNames.map { rName ->
					val path = File(props.trimmed("repo.$rName.path") ?: fail("Missing 'repo.$rName.path' in ${file.absolutePath}"))
					val baseBranch = props.trimmed("repo.$rName.baseBranch") ?: fail("Missing 'repo.$rName.baseBranch' in ${file.absolutePath}")
					val baseCommit = props.trimmed("repo.$rName.baseCommit") ?: fail("Missing 'repo.$rName.baseCommit' in ${file.absolutePath}")
					SessionRepoEntry(rName, path, baseBranch, baseCommit)
				}
			} else {
				val baseBranch = props.trimmed(KEY_BASE_BRANCH) ?: fail("Missing '$KEY_BASE_BRANCH' in ${file.absolutePath}")
				val baseCommit = props.trimmed(KEY_BASE_COMMIT) ?: fail("Missing '$KEY_BASE_COMMIT' in ${file.absolutePath}")
				listOf(SessionRepoEntry(targetDir.name, targetDir, baseBranch, baseCommit))
			}
			val slotNames = parseCsvList(props[KEY_SLOTS].orEmpty())
			val slots = slotNames.map { sName ->
				val path = props.trimmed("slot.$sName.path")?.let(::File) ?: (sessionDir / sName)
				val branch = props.trimmed("slot.$sName.branch") ?: "view/$session/$sName"
				val merged = props.optionalBoolean("slot.$sName.merged")
				val verified = linkedMapOf<String, String>()
				repos.forEach { r ->
					props.trimmed("slot.$sName.verifiedCommit.${r.name}")?.let { verified[r.name] = it }
				}
				if (verified.isEmpty() && !multiRepo) {
					props.trimmed("slot.$sName.verifiedCommit")?.let { verified[repos.single().name] = it }
				}
				SessionSlotEntry(sName, path, branch, verified, merged)
			}
			return WorktreeSessionManifest(
				sessionDir = sessionDir.canonicalFile,
				session = session,
				targetDir = targetDir,
				multiRepo = multiRepo,
				subpath = subpath,
				repos = repos,
				slots = slots,
				setupCommand = props.trimmed(KEY_SETUP_COMMAND),
				verifyCommand = props.trimmed(KEY_VERIFY_COMMAND),
				preMergeCommand = props.trimmed(KEY_PRE_MERGE_COMMAND),
				createdAt = props.trimmed(KEY_CREATED_AT) ?: OffsetDateTime.now().toString()
			)
		}

		fun readOrNull(sessionDir: File): WorktreeSessionManifest? = runCatching { read(sessionDir) }.getOrNull()
	}
}

/// Request parameters for provisioning a pure Git worktree session.
internal data class SessionCloneRequest(
	val viewsRoot: File,
	val targetDir: File,
	val sessionName: String?,
	val slots: List<String>,
	val explicitRepos: List<String> = emptyList(),
	val baseBranch: String? = null,
	val explicitBranch: String? = null,
	val setupCmdOverride: String? = null,
	val verifyCmdOverride: String? = null,
	val preMergeCmdOverride: String? = null,
	val hook: GitViewLifecycleHook? = null
)

/// Pure Git worktree session engine with zero language, build-tool, or domain assumptions.
internal object WorktreeSessionEngine {
	/// Resolves slot names from `--batches`, `--count`, or single-clone defaults.
	fun resolveSlotNames(batchesCsv: String?, countRaw: String?, fallbackSingle: String): List<String> {
		val parsed = batchesCsv.trimmedOrNull()?.let(::parseCsvList).orEmpty()
		val count = countRaw.trimmedOrNull()?.let { parseBoundedInt(it, "viewCount", min = 1) }
		if (parsed.isNotEmpty() && count != null) fail("Specify either --batches / -PviewBatches or --count / -PviewCount, not both.")
		val names = when {
			parsed.isNotEmpty() -> parsed
			count != null -> (1..count).map { "batch-$it" }
			else -> listOf(fallbackSingle)
		}
		if (names.isEmpty()) fail("At least one slot/batch name is required.")
		names.forEach(::validateSlug)
		val duplicates = names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
		if (duplicates.isNotEmpty()) fail("Duplicate slot/batch name(s): ${duplicates.csv()}")
		return names
	}

	fun sessionDirs(viewsRoot: File): List<File> =
		viewsRoot.childDirs.filter(WorktreeSessionManifest::isSessionDir)

	fun availableSessions(viewsRoot: File): List<String> =
		sessionDirs(viewsRoot).sortedByDescending { (it / WorktreeSessionManifest.FILE_SESSION_PROPS).lastModified() }.names()

	/// Auto-resolves a session (and optional slot from CWD) from explicit flags or caller context.
	/// Returns `null` when the invocation does not address a generic Git session (allowing `.view.json` reactor tasks to handle it).
	fun resolveSessionContextOrNull(
		viewsRoot: File,
		callerDir: File?,
		sessionOpt: String?,
		viewOpt: String?,
		batchOpt: String?,
		targetOpt: String?,
		inferSlotFromCwd: Boolean,
		taskName: String
	): ResolvedSessionContext? {
		val baseForRelative = callerDir ?: viewsRoot
		sessionOpt.trimmedOrNull()?.let { raw ->
			val dir = resolveSessionPath(viewsRoot, baseForRelative, raw)
			if (!WorktreeSessionManifest.isSessionDir(dir)) {
				fail("Not a worktree session directory: ${dir.absolutePath}\n${availableLine("Sessions", availableSessions(viewsRoot))}")
			}
			return ResolvedSessionContext(dir.canonicalFile, null)
		}

		viewOpt.trimmedOrNull()?.let { raw ->
			val dir = resolveSessionPath(viewsRoot, baseForRelative, raw)
			if (WorktreeSessionManifest.isSessionDir(dir)) return ResolvedSessionContext(dir.canonicalFile, null)
			return null
		}

		val probeDir = targetOpt.trimmedOrNull()?.let { resolvePath(baseForRelative, it) } ?: callerDir
		if (probeDir != null && probeDir.exists()) {
			val canonicalProbe = probeDir.canonicalFile
			findEnclosingSession(canonicalProbe)?.let { (sessionDir, inferred) ->
				return ResolvedSessionContext(sessionDir, if (inferSlotFromCwd) inferred else null)
			}
			matchSessionByTargetDir(viewsRoot, canonicalProbe, failOnMissing = targetOpt.trimmedOrNull() != null || batchOpt.trimmedOrNull() != null)?.let {
				return ResolvedSessionContext(it, null)
			}
		}

		if (batchOpt.trimmedOrNull() != null) {
			fail("Usage: ./gradlew $taskName --session=<name> [--batch=<name>] [--views-root=<dir>]\n${availableLine("Sessions", availableSessions(viewsRoot))}")
		}
		return null
	}

	/// Provisions one or more isolated worktree slots across a single Git repo, a subdirectory inside a Git repo,
	/// or a multi-repo directory, recording lossless metadata in `session.properties`.
	fun createSession(request: SessionCloneRequest, logger: Logger): WorktreeSessionManifest {
		val targetDir = request.targetDir.ifDir()?.canonicalFile
			?: fail("Target directory does not exist: ${request.targetDir.absolutePath}")
		val (resolvedTargetDir, multiRepo, subpath, rawRepos) = resolveTargetTopology(targetDir, request.explicitRepos)

		val repoEntries = rawRepos.map { (name, repoPath) ->
			val git = GitRepo(repoPath)
			git.requireNoInProgressOperation(name)
			val baseBranch = resolveValidatedLocalBranch(git, request.baseBranch, repoPath)
			val baseCommit = git.resolveCommit("refs/heads/$baseBranch")
			SessionRepoEntry(name, repoPath, baseBranch, baseCommit)
		}

		val stamp = LocalDateTime.now().format(VIEW_STAMP_FORMAT)
		val sessionName = (request.sessionName.trimmedOrNull() ?: "${resolvedTargetDir.name}-$stamp").also(::validateSlug)
		val sessionDir = request.viewsRoot / sessionName
		sessionDir.requireAbsent("Session directory", sessionDir.absolutePath)
		val canonicalSessionDir = request.viewsRoot.canonicalFile / sessionName
		repoEntries.forEach { repo -> requireViewsLocationNotUntrackedInRepo(canonicalSessionDir, repo.path) }
		if (request.explicitBranch != null && request.slots.size > 1) fail("Cannot use a single explicit --branch across multiple slots.")
		request.explicitBranch?.let(::validateBranchName)

		val plannedSlots = request.slots.map { slotName ->
			val branch = request.explicitBranch ?: "view/$sessionName/$slotName"
			validateBranchName(branch)
			repoEntries.forEach { repo ->
				if (GitRepo(repo.path).branchExists(branch)) fail("Branch '$branch' already exists in ${repo.path.absolutePath}")
			}
			SessionSlotEntry(slotName, sessionDir / slotName, branch)
		}

		return WorktreeProvisioningTx().run(targetDir = sessionDir, extraRepos = repoEntries.map { it.path }) { tx ->
			sessionDir.ensureDir()
			val manifest = WorktreeSessionManifest(
				sessionDir = sessionDir.canonicalFile,
				session = sessionName,
				targetDir = resolvedTargetDir,
				multiRepo = multiRepo,
				subpath = subpath,
				repos = repoEntries,
				slots = plannedSlots,
				setupCommand = request.setupCmdOverride.trimmedOrNull(),
				verifyCommand = request.verifyCmdOverride.trimmedOrNull(),
				preMergeCommand = request.preMergeCmdOverride.trimmedOrNull(),
				createdAt = OffsetDateTime.now().toString()
			)
			plannedSlots.forEach { slot ->
				if (multiRepo) slot.path.ensureDir()
				repoEntries.forEach { repo ->
					val wtDir = slot.worktreeFor(repo, multiRepo)
					tx.addWorktree(repo.path, wtDir, repo.baseCommit, newBranch = slot.branch)
					val hook = resolveHook(request.hook, wtDir, manifest.subpath, manifest.setupCommand, manifest.verifyCommand, manifest.preMergeCommand, logger)
					hook.onSlotCreated(manifest.hookContext(slot, repo))
				}
			}
			manifest.save()
			plannedSlots.forEach { manifest.writeSlotMeta(it) }
			logger.lifecycle(
				"View session ready: {} (repos={}, slots={})",
				sessionDir.absolutePath,
				repoEntries.map { "${it.name}@${it.baseBranch}" }.csv(),
				plannedSlots.map { it.name }.csv()
			)
			manifest
		}
	}

	/// Verifies one slot or all unmerged slots via pure Git integrity checks plus any opt-in lifecycle hook.
	fun verifySession(
		sessionDir: File,
		slotName: String?,
		verifyCmdOverride: String?,
		logger: Logger,
		customHook: GitViewLifecycleHook? = null
	): WorktreeSessionManifest {
		var manifest = WorktreeSessionManifest.read(sessionDir)
		val selected = selectSlots(manifest, slotName, includeMerged = false)
		selected.forEach { slot ->
			manifest = verifySlot(manifest, slot, verifyCmdOverride, logger, customHook)
		}
		return manifest
	}

	private fun verifySlot(
		manifest: WorktreeSessionManifest,
		slot: SessionSlotEntry,
		verifyCmdOverride: String?,
		logger: Logger,
		customHook: GitViewLifecycleHook?
	): WorktreeSessionManifest {
		val verified = linkedMapOf<String, String>()
		manifest.repos.forEach { repo ->
			val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
			val wtGit = requireVerifiedCleanWorktree(slot, repo, wtDir)
			val effectiveVerifyCmd = verifyCmdOverride.trimmedOrNull() ?: manifest.verifyCommand
			val hook = resolveHook(customHook, wtDir, manifest.subpath, manifest.setupCommand, effectiveVerifyCmd, manifest.preMergeCommand, logger)
			hook.onVerify(manifest.hookContext(slot, repo))
			wtGit.requireClean("Verification hook left uncommitted changes in ${wtDir.absolutePath}")
			verified[repo.name] = wtGit.requireHeadSha()
		}
		val updatedSlot = slot.copy(verifiedCommits = verified)
		val updatedManifest = manifest.withSlotUpdate(slot.name) { updatedSlot }
		updatedManifest.writeSlotMeta(updatedSlot, verifiedAt = OffsetDateTime.now().toString())
		updatedManifest.save()
		logger.lifecycle("Verified {}/{} ({})", manifest.session, slot.name, verified.entries.joinToString(", ") { "${it.key}@${it.value.take(10)}" })
		return updatedManifest
	}

	/// True when every participating repo worktree in `slot` is clean and sits at its recorded `verifiedCommit`.
	internal fun isSlotVerifiedAtHead(manifest: WorktreeSessionManifest, slot: SessionSlotEntry): Boolean {
		if (slot.merged) return true
		return manifest.repos.all { repo ->
			val recorded = slot.verifiedCommits[repo.name] ?: return@all false
			val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
			if (!wtDir.isDirectory) return@all false
			val wtGit = GitRepo(wtDir)
			wtGit.isGitRepo() && wtGit.inProgressOperation() == null && wtGit.conflictedFiles().isEmpty() && wtGit.branch() == slot.branch && wtGit.isClean() && wtGit.headSha() == recorded
		}
	}

	/// Rebases or merges upstream `baseBranch` updates into one slot or all unmerged slots.
	fun syncSession(sessionDir: File, slotName: String?, useMerge: Boolean, fetch: Boolean, logger: Logger) {
		val manifest = WorktreeSessionManifest.read(sessionDir)
		val selected = selectSlots(manifest, slotName, includeMerged = false)
		manifest.repos.forEach { repo ->
			if (!GitRepo(repo.path).isGitRepo()) fail("Target repository missing: ${repo.path.absolutePath}")
		}
		// Pre-validate every selected slot across all repos before fetching or mutating any worktree.
		val targets = selected.flatMap { slot ->
			manifest.repos.map { repo ->
				val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
				requireVerifiedCleanWorktree(slot, repo, wtDir)
				GitWorktreeOps.SyncTarget(slot to repo, repo.path, wtDir, repo.baseBranch)
			}
		}
		val op = if (useMerge) "merge" else "rebase"
		GitWorktreeOps.syncWorktrees(
			targets = targets,
			useMerge = useMerge,
			fetch = fetch,
			onConflict = { target, _, conflicts, e ->
				val (slot, repo) = target.item
				val wtDir = target.worktree
				fail(
					"viewSync ($op) conflict in ${manifest.session}/${slot.name}/${repo.name} (${conflicts.ifEmpty { listOf("see git status") }.csv()}).\n" +
						"Resolve in ${wtDir.absolutePath}, then run: git -C ${wtDir.absolutePath} add -A && git -C ${wtDir.absolutePath} $op --continue\n" +
						"Or abort with: git -C ${wtDir.absolutePath} $op --abort\n${e.message.orEmpty()}"
				)
			},
			onSynced = { target, source, operation ->
				val (slot, repo) = target.item
				logger.lifecycle("Synced {}/{}/{} from {} ({})", manifest.session, slot.name, repo.name, source, operation)
			}
		)
	}

	/// Sequentially merges one slot or an entire session back into base branches, rolling back any failed multi-repo slot atomically
	/// while leaving remaining unmerged slots intact.
	fun mergeSession(
		sessionDir: File,
		slotName: String?,
		keep: Boolean,
		dryRun: Boolean,
		verifyBeforeMerge: Boolean,
		push: Boolean,
		verifyCmdOverride: String?,
		preMergeCmdOverride: String?,
		logger: Logger,
		customHook: GitViewLifecycleHook? = null
	) {
		var manifest = WorktreeSessionManifest.read(sessionDir)
		manifest.repos.forEach { repo -> GitWorktreeOps.requireReadyBaseRepo(repo.name, repo.path, repo.baseBranch) }

		val selected = selectSlots(manifest, slotName, includeMerged = false)
		if (selected.isEmpty()) {
			logger.lifecycle("Nothing to merge for session '{}'", manifest.session)
			if (!keep && !dryRun && manifest.slots.all { it.merged }) sessionDir.deleteTree()
			return
		}

		// Pre-flight clean + branch check across every merging slot before mutating any repo.
		selected.forEach { slot ->
			manifest.repos.forEach { repo -> requireVerifiedCleanWorktree(slot, repo, slot.worktreeFor(repo, manifest.multiRepo)) }
		}

		if (verifyBeforeMerge) {
			selected.forEach { slot ->
				val currentSlot = manifest.slot(slot.name)
				if (verifyCmdOverride.trimmedOrNull() == null && customHook == null && isSlotVerifiedAtHead(manifest, currentSlot)) {
					logger.lifecycle("Skipping verification for {}/{} (already verified at HEAD)", manifest.session, currentSlot.name)
				} else {
					manifest = verifySlot(manifest, currentSlot, verifyCmdOverride, logger, customHook)
				}
			}
		}

		if (dryRun) {
			selected.forEach { slot ->
				manifest.repos.forEach { repo ->
					val commits = GitRepo(repo.path).commitCount("${repo.baseBranch}..${slot.branch}")
					logger.lifecycle("would merge {}/{}/{} ({} <- {}, {} commit(s))", manifest.session, slot.name, repo.name, repo.baseBranch, slot.branch, commits)
				}
			}
			return
		}

		val mergedSlots = mutableListOf<String>()
		val reposTouched = linkedSetOf<SessionRepoEntry>()

		selected.forEachIndexed { idx, slot ->
			val modifiedRepos = manifest.repos.filter { repo -> GitRepo(repo.path).commitCount("${repo.baseBranch}..${slot.branch}") > 0 }
			if (modifiedRepos.isEmpty()) {
				logger.lifecycle("skip {}/{} (no commits ahead of base)", manifest.session, slot.name)
				manifest = markSlotMergedAndPrune(manifest, slot, keep, logger, customHook)
				return@forEachIndexed
			}

			val mergeTargets = modifiedRepos.map { repo ->
				GitWorktreeOps.MergeTarget(repo, repo.path, repo.baseBranch, slot.branch, "merge view ${manifest.session}/${slot.name} into ${repo.baseBranch}")
			}
			GitWorktreeOps.executeTransactionalMerge(
				targets = mergeTargets,
				preCommit = { mt ->
					val repo = mt.item
					val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
					val effectivePreMerge = preMergeCmdOverride.trimmedOrNull() ?: manifest.preMergeCommand
					val hook = resolveHook(customHook, wtDir, manifest.subpath, manifest.setupCommand, manifest.verifyCommand, effectivePreMerge, logger)
					hook.onPreMergeCommit(manifest.hookContext(slot, repo))
				},
				onConflict = { mt, _, conflicts, _, rollback, _ ->
					val repo = mt.item
					val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
					rollback()
					val remaining = selected.drop(idx)
					val conflictList = conflicts.ifEmpty { listOf("<merge-conflict>") }.csv()
					val remainingSummary = remaining.joinToString("\n") { "  - ${it.name}: ${it.path.absolutePath} (${it.branch})" }
					fail(
						buildString {
							append("Merge conflict on slot '${slot.name}' (${slot.branch}) in repo '${repo.name}' into '${repo.baseBranch}'.\n")
							append("Conflicting file(s): $conflictList\n")
							if (mergedSlots.isNotEmpty()) append("Already merged slot(s): ${mergedSlots.csv()}\n")
							append("Remaining unmerged worktree(s) left intact:\n$remainingSummary\n")
							append("Recovery:\n")
							append("  1. git -C ${wtDir.absolutePath} merge ${repo.baseBranch}\n")
							append("  2. Resolve conflicts ($conflictList), then git -C ${wtDir.absolutePath} add -A && git -C ${wtDir.absolutePath} commit --no-edit\n")
							append("  3. Re-run: ./gradlew viewMerge --session=${manifest.session}")
						}
					)
				}
			)

			reposTouched += modifiedRepos
			mergedSlots += slot.name
			manifest = markSlotMergedAndPrune(manifest, slot, keep, logger, customHook)
			logger.lifecycle("Merged {}/{} into base branch(es)", manifest.session, slot.name)
		}

		if (push) {
			reposTouched.forEach { repo -> GitRepo(repo.path).run("push", "origin", repo.baseBranch) }
		}
		if (!keep && manifest.slots.all { it.merged }) {
			manifest.repos.forEach { GitRepo(it.path).pruneWorktrees() }
			sessionDir.deleteTree()
		}
		logger.lifecycle("Merged {} slot(s): {}", mergedSlots.size, mergedSlots.ifEmpty { listOf("none") }.csv())
	}

	/// Destroys a worktree session, checking dirty/unmerged state unless `force` is true.
	fun destroySession(sessionDir: File, force: Boolean = false, keepBranches: Boolean = false, logger: Logger? = null, customHook: GitViewLifecycleHook? = null) {
		val manifest = WorktreeSessionManifest.read(sessionDir)
		val active = manifest.slots.filterNot { it.merged }
		if (!force) {
			active.forEach { slot ->
				manifest.repos.forEach { repo ->
					val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
					GitWorktreeOps.checkRemovalHazard(wtDir, repo.path, repo.baseBranch, slot.branch)?.let { h ->
						fail("Refusing to destroy session '${manifest.session}' slot '${slot.name}' (${repo.name}): dirty=${h.dirty} unmerged=${h.unmerged} inProgress=${h.inProgress}; commit or pass --force")
					}
				}
			}
		}
		val worktrees = mutableListOf<Pair<File, File>>()
		manifest.slots.forEach { slot ->
			manifest.repos.forEach { repo ->
				val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
				if (customHook != null) runCatching { customHook.onDestroyed(manifest.hookContext(slot, repo)) }
				worktrees += repo.path to wtDir
			}
		}
		val branches = if (!keepBranches) {
			manifest.repos.flatMap { repo -> manifest.slots.map { slot -> repo.path to slot.branch } }
		} else emptyList()
		GitWorktreeOps.cleanupWorktrees(
			worktrees = worktrees,
			branches = branches,
			pruneRepos = manifest.repos.map { it.path },
			targetDir = sessionDir,
			forceDeleteBranches = force
		)
		logger?.lifecycle("Destroyed view session: {}", sessionDir.absolutePath)
	}

	/// Computes the verification state label (`MERGED`, `VERIFIED`, `STALE`, or `UNVERIFIED`) for one slot/repo pair.
	fun verificationState(slot: SessionSlotEntry, repoName: String, headSha: String?, dirty: Boolean): String {
		if (slot.merged) return "MERGED"
		val recorded = slot.verifiedCommits[repoName] ?: return "UNVERIFIED"
		return if (!dirty && headSha != null && recorded == headSha) "VERIFIED" else "STALE"
	}

	private data class TargetTopology(
		val targetDir: File,
		val multiRepo: Boolean,
		val subpath: String,
		val repos: List<Pair<String, File>>
	)

	private fun requireViewsLocationNotUntrackedInRepo(canonicalSessionDir: File, repoRoot: File) {
		val canonicalRepo = repoRoot.canonicalFile
		if (!canonicalSessionDir.toPath().startsWith(canonicalRepo.toPath())) return
		val rel = canonicalSessionDir.invariantRelativePath(canonicalRepo)
		if (rel.isEmpty() || !GitRepo(canonicalRepo).isPathIgnored(rel)) {
			val topDir = rel.substringBefore('/').ifEmpty { canonicalSessionDir.name }
			fail(
				"Views location '${canonicalSessionDir.absolutePath}' lies inside repository '${canonicalRepo.absolutePath}' and is not ignored by Git.\n" +
					"Choose a --views-root outside the repository (or set GIT_VIEW_ROOT), or ignore '$topDir/' in .gitignore / .git/info/exclude."
			)
		}
	}

	private fun resolveTargetTopology(targetDir: File, explicitRepos: List<String>): TargetTopology {
		val topLevel = GitRepo(targetDir).showTopLevel()
		if (topLevel != null) {
			if (explicitRepos.isNotEmpty()) fail("Cannot combine --repos with a target inside a Git repository (${topLevel.absolutePath}).")
			val canonicalTarget = targetDir.canonicalFile
			val subpath = if (canonicalTarget == topLevel) "" else canonicalTarget.invariantRelativePath(topLevel)
			val repoKey = validateRepoKey(topLevel.name)
			return TargetTopology(topLevel, multiRepo = false, subpath = subpath, repos = listOf(repoKey to topLevel))
		}
		val canonicalBase = targetDir.canonicalFile
		val repoDirs = if (explicitRepos.isNotEmpty()) {
			explicitRepos.map { raw ->
				val dir = resolvePath(canonicalBase, raw).ifDir()?.canonicalFile ?: fail("Repository path does not exist under ${canonicalBase.absolutePath}: $raw")
				if (!GitRepo(dir).isGitRepo()) fail("Specified path is not a Git repository: ${dir.absolutePath}")
				dir
			}.distinctBy { it.canonicalPath }
		} else {
			canonicalBase.childDirs.filter { GitRepo(it).isGitRepo() }.map { it.canonicalFile }
		}
		if (repoDirs.isEmpty()) {
			fail("Target directory ${canonicalBase.absolutePath} is not inside a Git repository and contains no immediate child Git repositories.")
		}
		val leafCounts = repoDirs.groupingBy { it.name }.eachCount()
		val keyed = repoDirs.map { dir ->
			val rawKey = if ((leafCounts[dir.name] ?: 0) > 1) {
				dir.invariantRelativePath(canonicalBase).replace("/", "__")
			} else {
				dir.name
			}
			validateRepoKey(rawKey) to dir
		}
		val duplicates = keyed.groupingBy { it.first }.eachCount().filterValues { it > 1 }.keys
		if (duplicates.isNotEmpty()) fail("Duplicate repository key(s): ${duplicates.csv()}")
		return TargetTopology(canonicalBase, multiRepo = true, subpath = "", repos = keyed.sortedBy { it.first })
	}

	private fun validateRepoKey(key: String): String {
		if (key.isBlank() || ',' in key || ".." in key || '/' in key || '\\' in key) {
			fail("Invalid repository key '$key': repository keys must not be blank or contain ',', '/', '\\\\', or '..'.")
		}
		return key
	}

	private fun resolveValidatedLocalBranch(git: GitRepo, explicitBase: String?, repoDir: File): String {
		if (git.headSha() == null) {
			fail("Repository ${repoDir.absolutePath} has no commits yet; create an initial commit before cloning views.")
		}
		val explicit = explicitBase.trimmedOrNull()
		if (explicit != null) {
			if (!git.branchExists(explicit)) {
				fail("Base '$explicit' is not a local branch (refs/heads/$explicit) in ${repoDir.absolutePath}; pass an existing local branch name.")
			}
			return explicit
		}
		return git.branch()
			?: fail("Repository ${repoDir.absolutePath} is in detached HEAD state; check out a local branch or pass --base=<local-branch>.")
	}

	private fun resolveSessionPath(viewsRoot: File, callerBase: File, raw: String): File {
		val underViews = resolvePath(viewsRoot, raw)
		if (WorktreeSessionManifest.isSessionDir(underViews)) return underViews
		val underCaller = resolvePath(callerBase, raw)
		return if (WorktreeSessionManifest.isSessionDir(underCaller)) underCaller else underViews
	}

	private fun findEnclosingSession(dir: File): Pair<File, String?>? {
		val sessionDir = dir.findAncestorDir(WorktreeSessionManifest::isSessionDir) ?: return null
		val manifest = WorktreeSessionManifest.readOrNull(sessionDir)
		val inferred = manifest?.slots?.firstOrNull { slot -> dir.toPath().startsWith(slot.path.canonicalFile.toPath()) }?.name
		return sessionDir.canonicalFile to inferred
	}

	private fun matchSessionByTargetDir(viewsRoot: File, probeDir: File, failOnMissing: Boolean): File? {
		val probeTop = probeDir.ifDir()?.let { GitRepo(it).showTopLevel() } ?: probeDir.canonicalFile
		val matching = sessionDirs(viewsRoot).filter { dir ->
			val manifest = WorktreeSessionManifest.readOrNull(dir) ?: return@filter false
			manifest.targetDir.canonicalFile == probeTop || manifest.repos.any { it.path.canonicalFile == probeTop }
		}
		return when (matching.size) {
			1 -> matching.single().canonicalFile
			0 -> if (failOnMissing) fail("No worktree session found for ${probeTop.absolutePath}\n${availableLine("Sessions", availableSessions(viewsRoot))}") else null
			else -> fail("Multiple worktree sessions exist for ${probeTop.absolutePath}: ${matching.namesCsv()}. Pass --session=<name> or -PviewSession=<name>.")
		}
	}

	private fun selectSlots(manifest: WorktreeSessionManifest, slotName: String?, includeMerged: Boolean): List<SessionSlotEntry> =
		if (slotName.trimmedOrNull() != null) {
			val entry = manifest.slot(slotName!!.trim())
			if (!includeMerged && entry.merged) emptyList() else listOf(entry)
		} else {
			manifest.slots.filter { includeMerged || !it.merged }
		}

	private fun requireVerifiedCleanWorktree(slot: SessionSlotEntry, repo: SessionRepoEntry, wtDir: File): GitRepo =
		GitWorktreeOps.requireCleanWorktree("Slot '${slot.name}' (${repo.name})", wtDir, slot.branch, checkConflicts = true, dirtyLabel = "has a dirty working tree")

	private fun markSlotMergedAndPrune(
		manifest: WorktreeSessionManifest,
		slot: SessionSlotEntry,
		keep: Boolean,
		logger: Logger,
		customHook: GitViewLifecycleHook?
	): WorktreeSessionManifest {
		val updated = manifest.withSlotUpdate(slot.name) { it.copy(merged = true) }
		updated.save()
		manifest.repos.forEach { repo ->
			val wtDir = slot.worktreeFor(repo, manifest.multiRepo)
			val hook = resolveHook(customHook, wtDir, manifest.subpath, manifest.setupCommand, manifest.verifyCommand, manifest.preMergeCommand, logger)
			hook.onSlotMerged(manifest.hookContext(slot, repo))
		}
		if (!keep) {
			GitWorktreeOps.cleanupWorktrees(
				worktrees = manifest.repos.map { repo -> repo.path to slot.worktreeFor(repo, manifest.multiRepo) },
				branches = manifest.repos.map { repo -> repo.path to slot.branch },
				targetDir = slot.path,
				forceDeleteBranches = false
			)
			updated.metaFile(slot.name).delete()
			updated.scratchDir(slot.name).deleteTree()
		}
		return updated
	}

	private fun resolveHook(
		customHook: GitViewLifecycleHook?,
		worktreeRoot: File,
		subpath: String,
		setupOverride: String?,
		verifyOverride: String?,
		preMergeOverride: String?,
		logger: Logger
	): GitViewLifecycleHook = customHook ?: GitViewHookConfig.resolve(worktreeRoot, subpath, setupOverride, verifyOverride, preMergeOverride).toHook(logger)
}
