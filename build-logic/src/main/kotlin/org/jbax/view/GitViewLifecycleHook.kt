package org.jbax.view

import org.gradle.api.logging.*
import org.jbax.*
import java.io.*

/// Generic lifecycle context passed to [GitViewLifecycleHook] callbacks and external hook commands.
data class GitViewHookContext(
	val session: String,
	val slot: String,
	val repoName: String,
	val worktreeRoot: File,
	val workDir: File,
	val targetRepo: File,
	val scratchDir: File,
	val baseBranch: String,
	val branch: String,
	val subpath: String = ""
) {
	/// Target repository working directory honoring any nested `subpath`.
	fun targetWorkDir(): File = if (subpath.isEmpty()) targetRepo else targetRepo / subpath

	/// Generic environment variables exposed to opt-in external hook commands.
	fun toEnvironment(): Map<String, String> = mapOf(
		"GIT_VIEW_SESSION" to session,
		"GIT_VIEW_SLOT" to slot,
		"GIT_VIEW_REPO" to repoName,
		"GIT_VIEW_BRANCH" to branch,
		"GIT_VIEW_BASE_BRANCH" to baseBranch,
		"GIT_VIEW_ROOT" to worktreeRoot.canonicalPath,
		"GIT_VIEW_WORKDIR" to workDir.canonicalPath,
		"GIT_VIEW_TARGET_REPO" to targetRepo.canonicalPath,
		"GIT_VIEW_SCRATCH_DIR" to scratchDir.canonicalPath
	)
}

/// Minimal pluggable lifecycle SPI for pure Git worktree sessions. Defaults to no-op.
interface GitViewLifecycleHook {
	fun onSlotCreated(context: GitViewHookContext) {}
	fun onVerify(context: GitViewHookContext) {}
	fun onPreMergeCommit(context: GitViewHookContext) {}
	fun onSlotMerged(context: GitViewHookContext) {}
	fun onDestroyed(context: GitViewHookContext) {}

	companion object {
		val NO_OP: GitViewLifecycleHook = object : GitViewLifecycleHook {}
	}
}

/// Optional opt-in external command hook configuration loaded from `.gitview.properties`,
/// `<gitCommonDir>/gitview.properties`, and explicit CLI overrides.
internal data class GitViewHookConfig(
	val setupCommand: String? = null,
	val verifyCommand: String? = null,
	val preMergeCommand: String? = null,
	val env: Map<String, String> = emptyMap()
) {
	fun isEmpty(): Boolean = setupCommand == null && verifyCommand == null && preMergeCommand == null

	fun toHook(logger: Logger): GitViewLifecycleHook =
		if (isEmpty()) GitViewLifecycleHook.NO_OP else CommandGitViewLifecycleHook(this, logger)

	companion object {
		const val FILE_REPO_HOOKS = ".gitview.properties"
		const val FILE_LOCAL_HOOKS = "gitview.properties"
		const val KEY_SETUP_COMMAND = "setup.command"
		const val KEY_VERIFY_COMMAND = "verify.command"
		const val KEY_PRE_MERGE_COMMAND = "pre-merge.command"
		const val KEY_ENV_PREFIX = "env."
		const val DISABLED_SENTINEL = "none"

		/// Loads opt-in hook commands in precedence order:
		/// `<repoDir>/.gitview.properties` -> `<repoDir>/<subpath>/.gitview.properties` -> `<gitCommonDir>/gitview.properties` -> explicit overrides.
		/// Passing `"none"` as a CLI override explicitly disables that hook for the current run.
		fun resolve(
			repoDir: File,
			subpath: String = "",
			setupOverride: String? = null,
			verifyOverride: String? = null,
			preMergeOverride: String? = null
		): GitViewHookConfig {
			val merged = linkedMapOf<String, String>()
			val repoFile = repoDir / FILE_REPO_HOOKS
			if (repoFile.isFile) merged.putAll(readPropertiesFile(repoFile))
			if (subpath.isNotEmpty()) {
				val subFile = repoDir / subpath / FILE_REPO_HOOKS
				if (subFile.isFile) merged.putAll(readPropertiesFile(subFile))
			}
			val commonDir = GitRepo.resolveGitDirs(repoDir)?.second
			val localFile = commonDir?.let { it / FILE_LOCAL_HOOKS }
			if (localFile != null && localFile.isFile) merged.putAll(readPropertiesFile(localFile))

			val env = linkedMapOf<String, String>()
			merged.forEach { (k, v) ->
				if (k.startsWith(KEY_ENV_PREFIX)) {
					val envName = k.removePrefix(KEY_ENV_PREFIX).trim()
					if (envName.isNotEmpty()) env[envName] = v
				}
			}
			return GitViewHookConfig(
				setupCommand = applyOverride(setupOverride, merged.trimmed(KEY_SETUP_COMMAND)),
				verifyCommand = applyOverride(verifyOverride, merged.trimmed(KEY_VERIFY_COMMAND)),
				preMergeCommand = applyOverride(preMergeOverride, merged.trimmed(KEY_PRE_MERGE_COMMAND)),
				env = env
			)
		}

		private fun applyOverride(override: String?, fileValue: String?): String? {
			val trimmed = override.trimmedOrNull() ?: return fileValue
			return if (trimmed.equals(DISABLED_SENTINEL, ignoreCase = true)) null else trimmed
		}

		internal fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("win")

		internal fun shellCommand(command: String): List<String> =
			if (isWindows()) listOf("cmd.exe", "/d", "/s", "/c", command) else listOf("sh", "-c", command)
	}
}

/// Executes opt-in external hook commands and enforces clean-worktree / clean-index invariants afterward.
internal class CommandGitViewLifecycleHook(
	private val config: GitViewHookConfig,
	private val logger: Logger
) : GitViewLifecycleHook {

	override fun onSlotCreated(context: GitViewHookContext) {
		val cmd = config.setupCommand ?: return
		runWorktreeHook("setup", cmd, context)
	}

	override fun onVerify(context: GitViewHookContext) {
		val cmd = config.verifyCommand ?: return
		runWorktreeHook("verify", cmd, context)
	}

	override fun onPreMergeCommit(context: GitViewHookContext) {
		val cmd = config.preMergeCommand ?: return
		context.scratchDir.ensureDir()
		val targetDir = context.targetWorkDir().ifDir() ?: context.targetRepo
		logger.lifecycle("Running pre-merge hook for {}/{}: {}", context.session, context.slot, cmd)
		runCommandOrFail(
			dir = targetDir,
			command = GitViewHookConfig.shellCommand(cmd),
			env = config.env + context.toEnvironment(),
			label = "viewPreMerge[${context.session}/${context.slot}]"
		) { code, out -> "Pre-merge hook failed for ${context.session}/${context.slot} (exit $code, cmd=$cmd):\n$out" }
		val repoGit = GitRepo(context.targetRepo)
		val conflicts = repoGit.conflictedFiles()
		val unstaged = repoGit.unstagedFiles()
		val untracked = repoGit.untrackedFiles()
		if (conflicts.isNotEmpty() || unstaged.isNotEmpty() || untracked.isNotEmpty()) {
			val details = buildList {
				if (conflicts.isNotEmpty()) add("conflicts=${conflicts.csv()}")
				if (unstaged.isNotEmpty()) add("unstaged=${unstaged.csv()}")
				if (untracked.isNotEmpty()) add("untracked=${untracked.csv()}")
			}.joinToString("; ")
			fail("Pre-merge hook for ${context.session}/${context.slot} left unstaged or untracked files in ${context.targetRepo.absolutePath} ($details). Stage all intended changes with git add/rm and keep scratch files in GIT_VIEW_SCRATCH_DIR.")
		}
	}

	private fun runWorktreeHook(phase: String, cmd: String, context: GitViewHookContext) {
		context.scratchDir.ensureDir()
		val workDir = context.workDir.ifDir() ?: context.worktreeRoot
		logger.lifecycle("Running {} hook for {}/{}: {}", phase, context.session, context.slot, cmd)
		runCommandOrFail(
			dir = workDir,
			command = GitViewHookConfig.shellCommand(cmd),
			env = config.env + context.toEnvironment(),
			label = "view-${phase}[${context.session}/${context.slot}]"
		) { code, out -> "Hook '$phase' failed for ${context.session}/${context.slot} (exit $code, cmd=$cmd):\n$out" }
		val wtGit = GitRepo(context.worktreeRoot)
		if (!wtGit.isClean()) {
			fail("Hook '$phase' for ${context.session}/${context.slot} dirtied worktree ${context.worktreeRoot.absolutePath}:\n${wtGit.dirtyFiles().joinToString("\n") { " - $it" }}\nWrite temporary artifacts to GIT_VIEW_SCRATCH_DIR instead.")
		}
	}
}
