package org.jbax.view

import org.gradle.api.*
import org.jbax.*
import java.io.*
import java.time.*

/// Transactional multi-repo Git worktree provisioner that rolls back worktrees, branches, and target directories on failure.
internal class WorktreeProvisioningTx {
	private val createdWorktrees = mutableListOf<Pair<File, File>>()
	private val createdBranches = mutableListOf<Pair<File, String>>()

	fun addWorktree(repo: File, worktree: File, ref: String, newBranch: String? = null, detach: Boolean = false) {
		GitRepo(repo).addWorktree(worktree, ref, newBranch = newBranch, detach = detach)
		createdWorktrees += repo to worktree
		if (newBranch != null) createdBranches += repo to newBranch
	}

	fun rollback(targetDir: File? = null, extraRepos: Collection<File> = emptyList(), extraCleanup: () -> Unit = {}) {
		GitWorktreeOps.cleanupWorktrees(
			worktrees = createdWorktrees.reversed(),
			branches = createdBranches.reversed(),
			pruneRepos = (createdWorktrees.map { it.first } + createdBranches.map { it.first } + extraRepos).distinct(),
			targetDir = targetDir,
			forceDeleteBranches = false
		)
		extraCleanup()
	}

	inline fun <T> run(targetDir: File? = null, extraRepos: Collection<File> = emptyList(), noinline extraCleanup: () -> Unit = {}, block: (WorktreeProvisioningTx) -> T): T =
		try {
			block(this)
		} catch (e: Exception) {
			rollback(targetDir, extraRepos, extraCleanup)
			throw e
		}
}

/// Shared pure Git worktree operations, integrity guards, sync/merge transactions, and static `.git` probes
/// used by both `WorktreeSessionEngine` and `.view.json` reactor view tasks.
internal object GitWorktreeOps {
	data class SyncTarget<T>(val item: T, val repo: File, val worktree: File, val baseBranch: String)

	data class MergeTarget<T>(val item: T, val repo: File, val baseBranch: String, val branch: String, val message: String)

	data class RemovalHazard(val dirty: Boolean, val unmerged: Boolean, val inProgress: Boolean)

	/// Removes worktrees, prunes metadata across affected repos, deletes branches, and optionally deletes `targetDir`.
	fun cleanupWorktrees(
		worktrees: List<Pair<File, File>>,
		branches: List<Pair<File, String>>,
		pruneRepos: Collection<File> = (worktrees.map { it.first } + branches.map { it.first }).distinct(),
		targetDir: File? = null,
		forceDeleteBranches: Boolean = false
	) {
		worktrees.forEach { (repo, wt) ->
			val repoGit = GitRepo(repo)
			if (repoGit.isGitRepo()) repoGit.removeWorktree(wt)
			wt.deleteTree()
		}
		pruneRepos.distinct().forEach { repo ->
			val repoGit = GitRepo(repo)
			if (repoGit.isGitRepo()) repoGit.pruneWorktrees()
		}
		branches.forEach { (repo, branch) ->
			if (branch.isBlank()) return@forEach
			val repoGit = GitRepo(repo)
			if (!repoGit.isGitRepo() || !repoGit.branchExists(branch)) return@forEach
			if (forceDeleteBranches) repoGit.deleteBranch(branch) else runCatching { repoGit.deleteBranch(branch) }
		}
		targetDir?.deleteTree()
	}

	/// Verifies a single worktree directory exists, is a valid Git worktree, has no in-progress Git op or conflict paths,
	/// sits on `expectedBranch`, and (when `requireClean`) has a clean working tree. Returns `null` when valid.
	fun checkWorktreeIntegrity(
		label: String,
		worktreeDir: File?,
		expectedBranch: String?,
		requireClean: Boolean = true,
		checkConflicts: Boolean = false,
		expectedBranchPrefix: String = "expected",
		dirtyLabel: String = "Dirty worktree",
		dirtyHint: String = "",
		execRunner: ((File, List<String>) -> Pair<Int, String>)? = null
	): String? {
		if (worktreeDir == null || !worktreeDir.isDirectory) return "$label: missing worktree directory ($worktreeDir)"
		val git = GitRepo(worktreeDir, execRunner)
		if (!git.isGitRepo()) return "$label ($worktreeDir): not a Git worktree"
		git.inProgressOperation()?.let { return "$label ($worktreeDir): in-progress Git operation '$it' (resolve or abort before continuing)" }
		if (checkConflicts) {
			val conflicts = git.conflictedFiles()
			if (conflicts.isNotEmpty()) return "$label ($worktreeDir): unresolved conflict paths: ${conflicts.csv()}"
		}
		if (expectedBranch != null) {
			val actualBranch = git.branch()
			if (actualBranch != expectedBranch) {
				val state = actualBranch ?: "detached HEAD (${git.shortSha() ?: "?"})"
				return "$label ($worktreeDir): on '$state', $expectedBranchPrefix '$expectedBranch' (fix: git -C $worktreeDir checkout $expectedBranch)"
			}
		}
		if (requireClean && !git.isClean()) return "$label ($worktreeDir): $dirtyLabel$dirtyHint"
		return null
	}

	/// Verifies a worktree satisfies all integrity invariants and returns its [GitRepo] handle, failing with a descriptive error otherwise.
	fun requireCleanWorktree(
		label: String,
		worktreeDir: File,
		expectedBranch: String,
		checkConflicts: Boolean = true,
		dirtyLabel: String = "dirty working tree"
	): GitRepo {
		checkWorktreeIntegrity(label, worktreeDir, expectedBranch, requireClean = true, checkConflicts = checkConflicts, dirtyLabel = dirtyLabel)?.let { fail(it) }
		return GitRepo(worktreeDir)
	}

	/// Verifies a backing repository exists, sits on `expectedBase`, is clean, and has no in-progress Git operation.
	fun requireReadyBaseRepo(label: String, repoDir: File, expectedBase: String): GitRepo {
		val git = GitRepo(repoDir)
		if (!git.isGitRepo()) fail("Target repository missing: ${repoDir.absolutePath}")
		val current = git.branch().orEmpty()
		if (current != expectedBase) fail("$label reactor repo is on '$current', expected '$expectedBase'")
		if (!git.isClean()) fail("$label reactor repo is dirty")
		git.requireNoInProgressOperation(label)
		return git
	}

	/// Checks whether removing a worktree would discard uncommitted edits, unmerged commits, or an in-progress Git operation.
	fun checkRemovalHazard(
		worktree: File,
		repo: File,
		baseBranch: String,
		branch: String,
		cloneAdded: Boolean = false
	): RemovalHazard? {
		if (!worktree.isDirectory) return null
		val wtGit = GitRepo(worktree)
		if (!wtGit.isGitRepo()) return null
		val dirty = !wtGit.isClean()
		val unmerged = when {
			cloneAdded -> !repo.isDirectory && wtGit.headSha() != null
			branch.isBlank() -> false
			!repo.isDirectory -> wtGit.commitCount("$baseBranch..$branch") > 0
			else -> {
				val repoGit = GitRepo(repo)
				if (repoGit.isGitRepo()) repoGit.commitCountOrNull("$baseBranch..$branch")?.let { it > 0 } ?: true
				else wtGit.commitCount("$baseBranch..$branch") > 0
			}
		}
		val inProgress = wtGit.inProgressOperation() != null
		return if (dirty || unmerged || inProgress) RemovalHazard(dirty, unmerged, inProgress) else null
	}

	/// Fetches unique `(repo, baseBranch)` pairs once (when `fetch == true`) and syncs each target worktree via rebase or merge.
	fun <T> syncWorktrees(
		targets: List<SyncTarget<T>>,
		useMerge: Boolean,
		fetch: Boolean,
		onConflict: (SyncTarget<T>, GitRepo, List<String>, GradleException) -> Nothing,
		onSynced: (SyncTarget<T>, String, String) -> Unit
	) {
		if (fetch && targets.isNotEmpty()) {
			targets.map { it.repo.canonicalFile to it.baseBranch }.distinct().forEach { (repo, base) ->
				GitRepo(repo).run("fetch", "origin", base)
			}
		}
		val operation = if (useMerge) "merge" else "rebase"
		targets.forEach { target ->
			val wtGit = GitRepo(target.worktree)
			val source = if (fetch) "origin/${target.baseBranch}" else target.baseBranch
			try {
				if (useMerge) wtGit.run("merge", "--no-edit", source) else wtGit.run("rebase", source)
			} catch (e: GradleException) {
				onConflict(target, wtGit, wtGit.conflictedFiles(), e)
			}
			onSynced(target, source, operation)
		}
	}

	/// Executes sequential `--no-ff` merges across `targets`, snapshotting `preMergeHeads` and providing atomic rollback
	/// if any merge or optional `preCommit` callback fails. Returns `(committed, preMergeHeads)`.
	fun <T> executeTransactionalMerge(
		targets: List<MergeTarget<T>>,
		beforeMerge: (MergeTarget<T>) -> Unit = {},
		preCommit: ((MergeTarget<T>) -> Unit)? = null,
		onConflict: (MergeTarget<T>, GitRepo, List<String>, List<MergeTarget<T>>, () -> List<MergeTarget<T>>, GradleException) -> Nothing
	): Pair<List<MergeTarget<T>>, Map<MergeTarget<T>, String>> {
		val preMergeHeads = targets.associateWith { GitRepo(it.repo).requireHeadSha() }
		val committed = mutableListOf<MergeTarget<T>>()

		fun rollback(currentGit: GitRepo): List<MergeTarget<T>> {
			currentGit.abortMerge()
			return rollbackCommitted(committed, preMergeHeads)
		}

		targets.forEach { target ->
			beforeMerge(target)
			val repoGit = GitRepo(target.repo)
			if (preCommit == null) {
				try {
					repoGit.run("merge", "--no-ff", "-m", target.message, target.branch)
					committed += target
				} catch (e: GradleException) {
					onConflict(target, repoGit, repoGit.conflictedFiles(), committed.toList(), { rollback(repoGit) }, e)
				}
			} else {
				try {
					repoGit.run("merge", "--no-ff", "--no-commit", target.branch)
				} catch (e: GradleException) {
					onConflict(target, repoGit, repoGit.conflictedFiles(), committed.toList(), { rollback(repoGit) }, e)
				}
				try {
					preCommit(target)
					repoGit.run("commit", "-m", target.message)
					committed += target
				} catch (e: Exception) {
					rollback(repoGit)
					throw e
				}
			}
		}
		return committed to preMergeHeads
	}

	/// Resets already-committed merge targets in reverse order back to their recorded `preMergeHeads`.
	fun <T> rollbackCommitted(committed: List<MergeTarget<T>>, preMergeHeads: Map<MergeTarget<T>, String>): List<MergeTarget<T>> =
		committed.reversed().onEach { done -> GitRepo(done.repo).resetHard(preMergeHeads.getValue(done)) }

	/// Appends static `.git` state markers (`merge-conflict`, `rebase-in-progress`, `detached-head`, `branch-drift`, etc.) without spawning Git.
	fun collectStaticGitStates(worktreeDir: File, gitDir: File, expectedBranch: String?, includeOtherOps: Boolean, out: MutableSet<String>) {
		val (branch, op) = GitRepo.staticWorktreeState(worktreeDir)
		if (op == GitRepo.FILE_MERGE_HEAD) out += "merge-conflict"
		if (op == GitRepo.DIR_REBASE_MERGE || op == GitRepo.DIR_REBASE_APPLY) out += "rebase-in-progress"
		if (includeOtherOps && (op == GitRepo.FILE_CHERRY_PICK_HEAD || op == GitRepo.FILE_BISECT_LOG)) out += op.lowercase()
		if (expectedBranch != null && readTrimmedOrNull(gitDir / ReactorConfig.HEAD) != null) {
			if (branch == null) out += "detached-head"
			else if (branch != expectedBranch) out += "branch-drift"
		}
	}

	/// Resolves creation instant from an ISO timestamp, filesystem creation time, or directory/manifest mtime fallback.
	fun resolveCreatedAt(dir: File, manifestFile: File, createdAtIso: String?): Instant {
		parseIsoTimestampOrNull(createdAtIso)?.let { return it }
		val creation = dir.basicAttrsOrNull()?.creationTime()?.toInstant()
		return if (creation != null && creation.toEpochMilli() > 0L) creation else Instant.ofEpochMilli(minOf(dir.lastModified(), manifestFile.lastModified()))
	}

	/// Latest modification timestamp among key `.git` metadata files (`HEAD`, `index`, `logs/HEAD`, `MERGE_HEAD`).
	fun gitMetadataLastModified(gitDir: File): Long =
		listOf(ReactorConfig.HEAD, "index", "logs/${ReactorConfig.HEAD}", GitRepo.FILE_MERGE_HEAD)
			.map { gitDir / it }
			.filter { it.exists() }
			.maxOfOrNull { it.lastModified() } ?: 0L

	fun maxInstant(a: Instant, b: Instant): Instant = if (a.isAfter(b)) a else b
}
