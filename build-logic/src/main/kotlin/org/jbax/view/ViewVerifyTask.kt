package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.time.*

/// Verifies a pure Git worktree session slot (or all unmerged slots) using zero-assumption Git integrity checks
/// plus optional opt-in verification hooks, or verifies an existing `.view.json` reactor worktree clone.
abstract class ViewVerifyTask : TargetViewTask() {
	@get:Input @get:Optional abstract val verifyCmd: Property<String>

	@Option(option = "verify-cmd", description = "Optional opt-in shell command executed during verification.")
	fun setVerifyCmdOption(value: String) { verifyCmd.set(value) }

	@TaskAction
	fun verifyView() {
		val root = resolvedViewsRoot()
		when (val resolved = resolveViewOrSession(root, "viewVerify", "[--view=<name|path>] [--verify-cmd=<cmd>]", inferSlotFromCwd = true)) {
			is ResolvedViewTarget.Session -> {
				WorktreeSessionEngine.verifySession(
					sessionDir = resolved.context.sessionDir,
					slotName = batch.text ?: resolved.context.inferredSlot,
					verifyCmdOverride = verifyCmd.text,
					logger = logger
				)
			}
			is ResolvedViewTarget.ReactorView -> {
				val targetView = resolved.dir
				val manifest = ViewManifest.read(targetView)
				manifest.requireKind(ReactorViewKind.WORKTREE, targetView)
				validateWorktreeTree(targetView, manifest, requireClean = true)
				val explicitCmd = verifyCmd.text
				val command = if (explicitCmd != null) GitViewHookConfig.shellCommand(explicitCmd) else listOf(wrapperFile(targetView).absolutePath, "--console=plain", "test")
				logger.lifecycle("Verifying reactor worktree view '{}'", manifest.view)
				runCommandOrFail(targetView, command, label = "viewVerify[${manifest.view}]") { code, out ->
					"Verification failed for view '${manifest.view}' (exit $code):\n$out"
				}
				val entries = linkedMapOf("verifiedAt" to OffsetDateTime.now().toString())
				val shas = manifest.orderedParticipants().mapNotNull { p ->
					p.worktree?.ifDir()?.let { wt -> GitRepo(wt).headSha()?.let { sha -> p.name to sha } }
				}
				if (shas.size == 1) entries["verifiedCommit"] = shas.single().second
				shas.forEach { (name, sha) -> entries["verifiedCommit.$name"] = sha }
				writePropertiesFile(targetView / ".view-verify.properties", entries)
				logger.lifecycle("Verified reactor worktree view '{}'", manifest.view)
			}
		}
	}
}
