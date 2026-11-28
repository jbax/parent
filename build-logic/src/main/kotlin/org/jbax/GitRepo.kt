package org.jbax

import org.gradle.api.*
import org.gradle.api.provider.*
import java.io.*

/// Single Git process owner for versioning, publish gates, manifests, and view worktrees.
class GitRepo(
	val dir: File,
	private val execRunner: ((File, List<String>) -> Pair<Int, String>)? = null
) {

	data class ReleaseInfo(
		val exactTag: String?,
		val nearestTag: String?,
		val commitsSinceNearestTag: Int,
		val totalCommits: Int,
		val tagProblem: String?
	)

	fun isGitRepo(): Boolean = File(dir, ReactorConfig.DIR_GIT).exists()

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
		if (exitCode != 0) throw GradleException("git ${args.joinToString(" ")} failed in $dir: $output")
		return output
	}

	fun runOrNull(vararg args: String): String? = try {
		val (exitCode, output) = execute(args)
		if (exitCode == 0) output else null
	} catch (_: Exception) {
		null
	}

	fun isClean(): Boolean = runOrNull("status", "--porcelain")?.isEmpty() == true

	fun headSha(): String? = revParseOrNull(ReactorConfig.HEAD)

	fun requireHeadSha(): String = run("rev-parse", ReactorConfig.HEAD)

	fun revParseOrNull(ref: String): String? = runOrNull("rev-parse", ref)?.ifEmpty { null }

	fun resolveCommit(ref: String): String = run("rev-parse", "--verify", "${ref}^{commit}")

	fun shortSha(): String? = runOrNull("rev-parse", "--short", ReactorConfig.HEAD)?.ifEmpty { null }

	fun branch(): String? = runOrNull("symbolic-ref", "--quiet", "--short", ReactorConfig.HEAD)?.ifEmpty { null }

	fun abbrevRef(): String = runOrNull("rev-parse", "--abbrev-ref", ReactorConfig.HEAD)?.ifEmpty { null } ?: "?"

	fun totalCommits(): String = runOrNull("rev-list", "--count", ReactorConfig.HEAD)?.ifEmpty { null } ?: "0"

	fun commitCountOrNull(range: String): Int? = runOrNull("rev-list", "--count", range)?.toIntOrNull()

	fun commitCount(range: String): Int = commitCountOrNull(range) ?: 0

	fun tagExists(tag: String): Boolean = runOrNull("rev-parse", "--verify", "refs/tags/$tag") != null

	fun branchExists(branch: String): Boolean = runOrNull("rev-parse", "--verify", "refs/heads/$branch") != null

	/// Switches to (or creates) `branch`, handling both unborn and committed `HEAD` repositories.
	fun switchOrCreateBranch(branch: String) {
		val current = branch()
		if (current == branch) return
		if (current == null && headSha() == null) {
			run("symbolic-ref", ReactorConfig.HEAD, "refs/heads/$branch")
		} else if (branchExists(branch)) {
			run("checkout", branch)
		} else {
			run("checkout", "-b", branch)
		}
	}

	/// Renames the current branch to `newBranch`, handling unborn `HEAD` safely.
	fun renameCurrentBranch(newBranch: String) {
		if (headSha() == null) run("symbolic-ref", ReactorConfig.HEAD, "refs/heads/$newBranch")
		else run("branch", "-m", newBranch)
	}

	/// Best-effort rollback rename of the current branch to `newBranch`, handling unborn `HEAD` safely.
	fun renameCurrentBranchOrNull(newBranch: String) {
		if (headSha() == null) runOrNull("symbolic-ref", ReactorConfig.HEAD, "refs/heads/$newBranch")
		else runOrNull("branch", "-m", newBranch)
	}

	fun exactTagsAtHead(pattern: String): List<String> =
		runOrNull("tag", "--points-at", ReactorConfig.HEAD, "--list", pattern)
			?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

	fun listTagsMatching(pattern: String): List<String> =
		runOrNull("tag", "--list", pattern)
			?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

	fun hasLocalChanges(relativePath: String): Boolean =
		runOrNull("status", "--porcelain", "--", relativePath)?.isNotEmpty() == true

	fun resolveBase(explicitBase: String? = null): String =
		explicitBase?.takeIf { it.isNotBlank() } ?: branch() ?: requireHeadSha()

	fun inProgressOperation(): String? {
		for (name in IN_PROGRESS_MARKERS) {
			val path = runOrNull("rev-parse", "--git-path", name)?.ifEmpty { null } ?: continue
			if (resolvePath(dir, path).exists()) return name
		}
		return null
	}

	fun removeWorktree(worktree: File) {
		runOrNull("worktree", "remove", "--force", worktree.path)
	}

	fun pruneWorktrees() {
		runOrNull("worktree", "prune")
	}

	fun deleteBranch(branch: String) {
		if (branchExists(branch)) run("branch", "-D", branch)
	}

	fun isAncestor(ancestor: String, descendant: String): Boolean =
		runOrNull("merge-base", "--is-ancestor", ancestor, descendant) != null

	fun mergeBase(refA: String, refB: String): String? =
		runOrNull("merge-base", refA, refB)?.ifEmpty { null }

	/// Zero-mutation 3-way merge check via `git merge-tree --write-tree`.
	/// Returns `null` when the merge succeeds cleanly, or the list of conflicting file paths.
	fun simulateMerge(baseRef: String, branchRef: String): List<String>? {
		val (exitCode, output) = execute(arrayOf("merge-tree", "--write-tree", "--name-only", "--no-messages", baseRef, branchRef))
		if (exitCode == 0) return null
		val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
		return if (lines.size > 1) lines.drop(1).distinct() else listOf("<merge-conflict>")
	}

	fun conflictedFiles(): List<String> =
		runOrNull("diff", "--name-only", "--diff-filter=U")
			?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

	private fun describeNearestTag(matchPattern: String? = null): Pair<String, Int>? {
		val args = buildList {
			add("describe"); add("--tags"); add("--long")
			if (matchPattern != null) { add("--match"); add(matchPattern) }
			add(ReactorConfig.HEAD)
		}
		val described = runOrNull(*args.toTypedArray())?.ifEmpty { null } ?: return null
		val parsed = DESCRIBE_REGEX.find(described) ?: return null
		return parsed.groupValues[1] to (parsed.groupValues[2].toIntOrNull() ?: 0)
	}

	fun releaseInfo(module: String, jdk: Int, tagFormat: String? = null): ReleaseInfo {
		val prefix = tagPrefix(module, jdk, tagFormat)
		val suffix = tagSuffix(module, jdk, tagFormat)
		val pattern = "${prefix}*${suffix}"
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
				else -> problem = "Multiple $pattern tags at ${ReactorConfig.HEAD}: ${tags.joinToString(", ")}"
			}
		}
		return ReleaseInfo(exact, nearest, distance, total, problem)
	}

	/// Commits since the latest reachable Git tag, or total commits when no tag exists yet.
	fun commitDistance(): String {
		describeNearestTag()?.let { (_, distance) -> return distance.toString() }
		return totalCommits()
	}

	companion object {
		const val FILE_MERGE_HEAD = "MERGE_HEAD"
		const val DIR_REBASE_MERGE = "rebase-merge"
		const val DIR_REBASE_APPLY = "rebase-apply"
		val IN_PROGRESS_MARKERS = listOf(DIR_REBASE_MERGE, DIR_REBASE_APPLY, FILE_MERGE_HEAD)
		private val DESCRIBE_REGEX = Regex("^(.*)-(\\d+)-g[0-9a-fA-F]+$")

		fun tagPrefix(module: String, jdk: Int, tagFormat: String? = null): String =
			if (!tagFormat.isNullOrBlank()) PrepareReleaseTask.resolveTagPrefix(tagFormat.trim(), module, jdk)
			else "${module}_jdk${jdk}."

		fun tagSuffix(module: String, jdk: Int, tagFormat: String? = null): String =
			if (!tagFormat.isNullOrBlank()) PrepareReleaseTask.resolveTagSuffix(tagFormat.trim(), module, jdk)
			else ""

		fun releaseTag(module: String, jdk: Int, version: String, tagFormat: String? = null): String =
			if (!tagFormat.isNullOrBlank()) PrepareReleaseTask.formatTag(tagFormat.trim(), module, jdk, version)
			else "${tagPrefix(module, jdk)}$version"

		fun versionFromTag(tag: String, module: String, jdk: Int, tagFormat: String? = null): String =
			tag.removePrefix(tagPrefix(module, jdk, tagFormat)).removeSuffix(tagSuffix(module, jdk, tagFormat))
	}
}

/// Configuration-cache-safe Git command runner backed by Gradle's [ProviderFactory.exec].
internal fun ProviderFactory.gitExecRunner(): (File, List<String>) -> Pair<Int, String> = { workDir, cmd ->
	val result = exec {
		workingDir = workDir
		commandLine(cmd)
		isIgnoreExitValue = true
	}
	val exitCode = result.result.get().exitValue
	val out = if (exitCode == 0) {
		result.standardOutput.asText.get().trim()
	} else {
		(result.standardOutput.asText.get() + "\n" + result.standardError.asText.get()).trim()
	}
	exitCode to out
}

fun Project.gitRepo(): GitRepo = GitRepo(projectDir, providers.gitExecRunner())

fun Project.configuredReleaseTagFormat(): String? =
	reactorValue(PrepareReleaseTask.KEY_TAG_FORMAT, "").trim().takeIf { it.isNotEmpty() }

fun Project.releaseInfo(): GitRepo.ReleaseInfo = gitRepo().releaseInfo(name, targetJdk(), configuredReleaseTagFormat())

fun Project.trackedGitModules(): List<File> = getReactorModules().filter { GitRepo(it).isGitRepo() }
