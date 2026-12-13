package org.jbax

import org.gradle.api.*
import org.gradle.api.provider.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.security.*
import java.util.concurrent.*

/// Single Git process owner for versioning, publish gates, manifests, and view worktrees.
class GitRepo(
	val dir: File,
	private val execRunner: ((File, List<String>) -> Pair<Int, String>)? = null,
	private val useVersionCache: Boolean = false
) {

	data class ReleaseInfo(
		val exactTag: String?,
		val nearestTag: String?,
		val commitsSinceNearestTag: Int,
		val totalCommits: Int,
		val tagProblem: String?
	)

	fun isGitRepo(): Boolean = dir.isDirectory && dir.gitDir.exists()

	fun requireGitRepo(message: String) {
		if (!isGitRepo()) fail(message)
	}

	private fun execute(args: Array<out String>): Pair<Int, String> {
		val command = listOf("git") + args
		execRunner?.let { return it(dir, command) }
		val process = ProcessBuilder(command).directory(dir).redirectErrorStream(true).apply {
			environment()["GIT_TERMINAL_PROMPT"] = "0"
			environment()["GIT_EDITOR"] = "true"
		}.start()
		val output = process.inputStream.bufferedReader().readText().trim()
		return process.waitFor() to output
	}

	fun run(vararg args: String): String {
		val (exitCode, output) = execute(args)
		if (exitCode != 0) fail("git ${args.joinToString(" ")} failed in $dir: $output")
		return output
	}

	fun runOrNull(vararg args: String): String? = try {
		val (exitCode, output) = execute(args)
		if (exitCode == 0) output else null
	} catch (_: Exception) {
		null
	}

	private fun runNonBlankOrNull(vararg args: String): String? = runOrNull(*args)?.ifEmpty { null }
	private fun runLines(vararg args: String): List<String> = runOrNull(*args)?.nonBlankLines().orEmpty()

	fun isClean(): Boolean = runOrNull("status", "--porcelain")?.isEmpty() == true

	fun dirtyFiles(): List<String> = runLines("status", "--porcelain")

	/// Fails with `headline`, bulleted dirty file paths, and optional `footer` when this working tree has uncommitted changes.
	fun requireClean(headline: String, footer: String = "") {
		if (isClean()) return
		val files = dirtyFiles().joinToString("\n") { " - $it" }
		val tail = if (footer.isEmpty()) "" else "\n$footer"
		fail("$headline:\n$files$tail")
	}

	/// Returns the canonical Git repository top-level directory for `dir` (works from any nested subdirectory), or null outside Git.
	fun showTopLevel(): File? = runNonBlankOrNull("rev-parse", "--show-toplevel")?.let { File(it).canonicalFile }

	/// Returns unstaged modified/deleted tracked file paths (`git diff --name-only`).
	fun unstagedFiles(): List<String> = runLines("diff", "--name-only")

	/// Returns untracked non-ignored file paths (`git ls-files -o --exclude-standard`).
	fun untrackedFiles(): List<String> = runLines("ls-files", "-o", "--exclude-standard")

	/// True when `relativeOrAbsolutePath` is ignored by `.gitignore` or `.git/info/exclude` in this repository.
	fun isPathIgnored(relativeOrAbsolutePath: String): Boolean = runOrNull("check-ignore", "-q", relativeOrAbsolutePath) != null

	fun headSha(): String? = revParseOrNull(ReactorConfig.HEAD)

	fun requireHeadSha(): String = run("rev-parse", ReactorConfig.HEAD)

	fun revParseOrNull(ref: String): String? = runNonBlankOrNull("rev-parse", ref)

	fun resolveCommit(ref: String): String = run("rev-parse", "--verify", "${ref}^{commit}")

	fun shortSha(): String? = cachedVersionValue("shortSha") { runNonBlankOrNull("rev-parse", "--short", ReactorConfig.HEAD) }
	fun branch(): String? = cachedVersionValue("branch") { runNonBlankOrNull("symbolic-ref", "--quiet", "--short", ReactorConfig.HEAD) }
	fun abbrevRef(): String = runNonBlankOrNull("rev-parse", "--abbrev-ref", ReactorConfig.HEAD) ?: "?"
	fun totalCommits(): String = cachedVersionValue("totalCommits") { runNonBlankOrNull("rev-list", "--count", ReactorConfig.HEAD) ?: "0" }
	fun commitCountOrNull(range: String): Int? = runOrNull("rev-list", "--count", range)?.toIntOrNull()
	fun commitCount(range: String): Int = commitCountOrNull(range) ?: 0
	private fun refExists(ref: String): Boolean = runOrNull("rev-parse", "--verify", ref) != null
	fun tagExists(tag: String): Boolean = refExists("refs/tags/$tag")
	fun branchExists(branch: String): Boolean = refExists("refs/heads/$branch")

	/// Switches to (or creates) `branch`, handling both unborn and committed `HEAD` repositories.
	fun switchOrCreateBranch(branch: String) {
		val current = branch()
		if (current == branch) return
		when {
			current == null && headSha() == null -> run("symbolic-ref", ReactorConfig.HEAD, "refs/heads/$branch")
			branchExists(branch) -> run("checkout", branch)
			else -> run("checkout", "-b", branch)
		}
	}

	/// Renames the current branch to `newBranch`, handling unborn `HEAD` safely.
	fun renameCurrentBranch(newBranch: String) { run(*renameBranchArgs(newBranch)) }

	/// Best-effort rollback rename of the current branch to `newBranch`, handling unborn `HEAD` safely.
	fun renameCurrentBranchOrNull(newBranch: String) { runOrNull(*renameBranchArgs(newBranch)) }

	private fun renameBranchArgs(newBranch: String): Array<String> =
		if (headSha() == null) arrayOf("symbolic-ref", ReactorConfig.HEAD, "refs/heads/$newBranch") else arrayOf("branch", "-m", newBranch)

	fun exactTagsAtHead(pattern: String): List<String> = runLines("tag", "--points-at", ReactorConfig.HEAD, "--list", pattern)
	fun listTagsMatching(pattern: String): List<String> = runLines("tag", "--list", pattern)
	fun hasLocalChanges(relativePath: String): Boolean = runOrNull("status", "--porcelain", "--", relativePath)?.isNotEmpty() == true
	fun resolveBase(explicitBase: String? = null): String = explicitBase.trimmedOrNull() ?: branch() ?: requireHeadSha()

	fun inProgressOperation(): String? = IN_PROGRESS_MARKERS.firstOrNull { name ->
		runNonBlankOrNull("rev-parse", "--git-path", name)?.let { resolvePath(dir, it).exists() } == true
	}

	fun requireNoInProgressOperation(subject: String) {
		inProgressOperation()?.let { fail("$subject has an in-progress Git operation: $it") }
	}

	fun addWorktree(worktree: File, ref: String, newBranch: String? = null, detach: Boolean = false) {
		val args = buildList {
			add("worktree"); add("add")
			if (detach) add("--detach")
			if (newBranch != null) { add("-b"); add(newBranch) }
			add(worktree.path); add(ref)
		}
		run(*args.toTypedArray())
	}

	fun moveWorktree(oldDir: File, newDir: File) { run("worktree", "move", oldDir.path, newDir.path) }
	fun moveWorktreeOrNull(oldDir: File, newDir: File): Boolean = runOrNull("worktree", "move", oldDir.path, newDir.path) != null
	fun removeWorktree(worktree: File) { runOrNull("worktree", "remove", "--force", worktree.path) }
	fun pruneWorktrees() { runOrNull("worktree", "prune") }
	fun abortMerge() { runOrNull("merge", "--abort") }
	fun abortRebase() { runOrNull("rebase", "--abort") }
	fun resetHard(ref: String) { run("reset", "--hard", ref) }

	/// Returns `(modifiedOrAddedPaths, deletedPaths)` across `diff --name-status --no-renames -z` and untracked files.
	fun changedAndUntrackedFiles(baseRef: String = ReactorConfig.HEAD): Pair<List<String>, List<String>> {
		val tokens = run("diff", "--name-status", "--no-renames", "-z", baseRef).split('\u0000').filter { it.isNotEmpty() }
		val updated = mutableListOf<String>()
		val deleted = mutableListOf<String>()
		var i = 0
		while (i + 1 < tokens.size) {
			if (tokens[i].startsWith("D")) deleted += tokens[i + 1] else updated += tokens[i + 1]
			i += 2
		}
		updated += run("ls-files", "-o", "--exclude-standard", "-z").split('\u0000').filter { it.isNotEmpty() }
		return updated to deleted
	}

	fun deleteBranch(branch: String) { if (branchExists(branch)) run("branch", "-D", branch) }
	fun deleteBranchSafely(branch: String) { if (branch.isNotBlank()) runCatching { deleteBranch(branch) } }
	fun isAncestor(ancestor: String, descendant: String): Boolean = runOrNull("merge-base", "--is-ancestor", ancestor, descendant) != null
	fun mergeBase(refA: String, refB: String): String? = runNonBlankOrNull("merge-base", refA, refB)

	/// Zero-mutation 3-way merge check via `git merge-tree --write-tree`.
	/// Returns `null` when the merge succeeds cleanly, or the list of conflicting file paths.
	fun simulateMerge(baseRef: String, branchRef: String): List<String>? {
		val (exitCode, output) = execute(arrayOf("merge-tree", "--write-tree", "--name-only", "--no-messages", baseRef, branchRef))
		if (exitCode == 0) return null
		val lines = output.nonBlankLines()
		return if (lines.size > 1) lines.drop(1).distinct() else listOf("<merge-conflict>")
	}

	fun conflictedFiles(): List<String> = runLines("diff", "--name-only", "--diff-filter=U")

	private fun describeNearestTag(matchPattern: String? = null): Pair<String, Int>? {
		val args = buildList {
			add("describe"); add("--tags"); add("--long")
			if (matchPattern != null) { add("--match"); add(matchPattern) }
			add(ReactorConfig.HEAD)
		}
		val described = runNonBlankOrNull(*args.toTypedArray()) ?: return null
		val parsed = DESCRIBE_REGEX.find(described) ?: return null
		return parsed.groupValues[1] to (parsed.groupValues[2].toIntOrNull() ?: 0)
	}

	fun releaseInfo(module: String, jdk: Int, tagFormat: String? = null): ReleaseInfo =
		cachedVersionValue("releaseInfo:$module:$jdk:${tagFormat.orEmpty()}") {
			val (prefix, suffix) = tagAffixes(module, jdk, tagFormat)
			val pattern = "$prefix*$suffix"
			val described = describeNearestTag(pattern)
			val nearest = described?.first
			val distance = described?.second ?: 0
			val total = if (described == null) totalCommits().toIntOrNull() ?: 0 else 0
			var exact: String? = null
			var problem: String? = null
			if (described != null && distance == 0) {
				val tags = exactTagsAtHead(pattern)
				when (tags.size) {
					0 -> problem = "No $pattern tag at ${ReactorConfig.HEAD}"
					1 -> exact = tags.single()
					else -> problem = "Multiple $pattern tags at ${ReactorConfig.HEAD}: ${tags.csv()}"
				}
			}
			ReleaseInfo(exact, nearest, distance, total, problem)
		}

	/// Commits since the latest reachable Git tag, or total commits when no tag exists yet.
	fun commitDistance(): String = cachedVersionValue("commitDistance") {
		describeNearestTag()?.let { (_, distance) -> distance.toString() } ?: totalCommits()
	}

	@Suppress("UNCHECKED_CAST")
	private fun <T> cachedVersionValue(queryKey: String, compute: () -> T): T {
		if (!useVersionCache) return compute()
		val fingerprint = gitStateFingerprint(dir) ?: return compute()
		val cacheKey = "${dir.canonicalPath}|$queryKey"
		VERSION_CACHE[cacheKey]?.takeIf { it.first == fingerprint }?.let { return it.second as T }
		val computed = compute()
		if (VERSION_CACHE.size >= MAX_VERSION_CACHE_ENTRIES) VERSION_CACHE.clear()
		VERSION_CACHE[cacheKey] = fingerprint to computed
		return computed
	}

	companion object {
		const val FILE_MERGE_HEAD = "MERGE_HEAD"
		const val FILE_CHERRY_PICK_HEAD = "CHERRY_PICK_HEAD"
		const val FILE_BISECT_LOG = "BISECT_LOG"
		const val DIR_REBASE_MERGE = "rebase-merge"
		const val DIR_REBASE_APPLY = "rebase-apply"
		val IN_PROGRESS_MARKERS = listOf(DIR_REBASE_MERGE, DIR_REBASE_APPLY, FILE_MERGE_HEAD, FILE_CHERRY_PICK_HEAD, FILE_BISECT_LOG)
		private val DESCRIBE_REGEX = Regex("^(.*)-(\\d+)-g[0-9a-fA-F]+$")
		private val HEX_SHA_REGEX = Regex("^[0-9a-fA-F]{40}([0-9a-fA-F]{24})?$")
		private const val MAX_VERSION_CACHE_ENTRIES = 4096
		private const val MAX_PACKED_REFS_HASH_BYTES = 65536L
		private val VERSION_CACHE = ConcurrentHashMap<String, Pair<String, Any?>>()

		/// Content hash of `HEAD`, its commit SHA, `packed-refs`, and loose tags; null falls back to running `git`.
		internal fun gitStateFingerprint(repoDir: File): String? {
			val (gitDir, commonDir) = resolveGitDirs(repoDir) ?: return null
			val headRaw = readTrimmedOrNull(gitDir / ReactorConfig.HEAD) ?: return null
			val packedFile = commonDir / "packed-refs"
			val packedBytes = packedFile.takeIf { it.isFile && it.length() <= MAX_PACKED_REFS_HASH_BYTES }?.let { runCatching { it.readBytes() }.getOrNull() }
			val sha = resolveHeadSha(headRaw, gitDir, commonDir, packedFile, packedBytes) ?: return null

			val digest = MessageDigest.getInstance("SHA-256")
			fun feed(text: String) { digest.update(text.utf8Bytes()); digest.update(0) }
			feed(headRaw)
			feed(sha)
			when {
				packedBytes != null -> { digest.update(packedBytes); digest.update(0) }
				packedFile.isFile -> {
					val attrs = runCatching { Files.readAttributes(packedFile.toPath(), BasicFileAttributes::class.java) }.getOrNull() ?: return null
					feed("packed:${attrs.lastModifiedTime().toInstant()}:${attrs.size()}:${attrs.fileKey()}")
				}
				else -> feed("packed:none")
			}
			val tagsDir = commonDir / "refs/tags"
			if (tagsDir.isDirectory) {
				tagsDir.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(tagsDir).unixPath }.forEach { tag ->
					feed(tag.relativeTo(tagsDir).unixPath)
					digest.update(runCatching { tag.readBytes() }.getOrNull() ?: return null)
					digest.update(0)
				}
			}
			return toHexString(digest.digest())
		}

		/// Resolves the `.git` directory for a repository or worktree.
		internal fun resolveGitDir(repoDir: File): File? = resolveGitDirs(repoDir)?.first

		/// Resolves `(gitDir, commonDir)` for a repository or worktree.
		internal fun resolveGitDirs(repoDir: File): Pair<File, File>? {
			val dotGit = repoDir.gitDir
			if (dotGit.isDirectory) return dotGit to dotGit
			val pointer = dotGit.ifFile()?.let(::readTrimmedOrNull) ?: return null
			if (!pointer.startsWith("gitdir:")) return null
			val rawGitDir = pointer.removePrefix("gitdir:").trimmedOrNull() ?: return null
			val gitDir = resolvePath(repoDir, rawGitDir).ifDir() ?: return null
			val common = readTrimmedOrNull(gitDir / "commondir")?.let { resolvePath(gitDir, it) } ?: gitDir
			return gitDir to common
		}

		private fun resolveHeadSha(headRaw: String, gitDir: File, commonDir: File, packedFile: File, packedBytes: ByteArray?): String? {
			if (!headRaw.startsWith("ref:")) return headRaw.takeIf(HEX_SHA_REGEX::matches)
			val ref = headRaw.removePrefix("ref:").trimmedOrNull() ?: return null
			listOf(gitDir, commonDir).firstNotNullOfOrNull { readTrimmedOrNull(it / ref) }?.let { return it.takeIf(HEX_SHA_REGEX::matches) }
			val packedText = packedBytes?.toString(Charsets.UTF_8) ?: packedFile.ifFile()?.let(::readTrimmedOrNull) ?: return null
			val suffix = " $ref"
			return packedText.lineSequence()
				.filter { it.isNotEmpty() && it[0] != '#' && it[0] != '^' && it.endsWith(suffix) }
				.map { it.substring(0, it.length - suffix.length).trim() }
				.firstOrNull(HEX_SHA_REGEX::matches)
		}

		/// Finds the nearest enclosing directory containing a `.git` entry, or null if outside any Git repository.
		internal fun findEnclosingRepo(file: File): File? {
			var dir: File? = if (file.isDirectory) file else file.parentFile
			while (dir != null) {
				if (GitRepo(dir).isGitRepo()) return dir
				dir = dir.parentFile
			}
			return null
		}

		/// Lightweight filesystem-only `HEAD` commit SHA lookup without spawning `git`.
		internal fun staticHeadSha(repoDir: File): String? {
			val (gitDir, commonDir) = resolveGitDirs(repoDir) ?: return null
			val headRaw = readTrimmedOrNull(gitDir / ReactorConfig.HEAD) ?: return null
			val packedFile = commonDir / "packed-refs"
			return resolveHeadSha(headRaw, gitDir, commonDir, packedFile, null)
		}

		/// Lightweight filesystem-only worktree inspection (branch, conflict/rebase state) without spawning `git`.
		internal fun staticWorktreeState(repoDir: File): Pair<String?, String?> {
			val gitDir = resolveGitDir(repoDir) ?: return null to null
			val operation = IN_PROGRESS_MARKERS.firstOrNull { (gitDir / it).exists() }
			val branch = readTrimmedOrNull(gitDir / ReactorConfig.HEAD)?.takeIf { it.startsWith("ref:") }?.removePrefix("ref:")?.trim()?.removePrefix("refs/heads/").trimmedOrNull()
			return branch to operation
		}

		internal fun clearVersionCache() { VERSION_CACHE.clear() }

		private fun tagAffixes(module: String, jdk: Int, tagFormat: String?): Pair<String, String> =
			tagFormat.trimmedOrNull()?.let { VersionFormat.splitTagFormat(it, module, jdk) } ?: ("${module}_jdk${jdk}." to "")

		fun tagPrefix(module: String, jdk: Int, tagFormat: String? = null): String = tagAffixes(module, jdk, tagFormat).first
		fun tagSuffix(module: String, jdk: Int, tagFormat: String? = null): String = tagAffixes(module, jdk, tagFormat).second
		fun releaseTag(module: String, jdk: Int, version: String, tagFormat: String? = null): String = tagAffixes(module, jdk, tagFormat).let { (p, s) -> "$p$version$s" }
		fun versionFromTag(tag: String, module: String, jdk: Int, tagFormat: String? = null): String = tagAffixes(module, jdk, tagFormat).let { (p, s) -> tag.removePrefix(p).removeSuffix(s) }
	}
}

/// Configuration-cache-safe Git command runner backed by Gradle's [ProviderFactory.exec].
internal fun ProviderFactory.gitExecRunner(): (File, List<String>) -> Pair<Int, String> = { workDir, cmd ->
	val result = exec { workingDir = workDir; commandLine(cmd); isIgnoreExitValue = true }
	val exitCode = result.result.get().exitValue
	val out = if (exitCode == 0) result.standardOutput.asText.get().trim() else (result.standardOutput.asText.get() + "\n" + result.standardError.asText.get()).trim()
	exitCode to out
}

fun Project.gitRepo(dir: File): GitRepo = GitRepo(dir, providers.gitExecRunner(), useVersionCache = true)

fun Project.gitRepo(): GitRepo = gitRepo(projectDir)

fun Project.configuredReleaseTagFormat(): String? = getReactorConfig().configuredReleaseTagFormat()

fun Project.releaseInfo(): GitRepo.ReleaseInfo = gitRepo().releaseInfo(name, targetJdk(), configuredReleaseTagFormat())

fun Project.trackedGitModules(): List<File> = getReactorModules().filter { GitRepo(it).isGitRepo() }
