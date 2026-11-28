package org.jbax

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.view.*
import java.io.*

/// Reports the manifest, live Git branch/dirty/ahead/behind state, and structural topology drift
/// (`addedInClone`, `untrackedInClone`, `retiredInClone`, `removedInReactor`, `addedInReactor`)
/// of a generated view in human-readable or `--json` format.
abstract class ViewStatusTask : TargetViewTask() {
	@get:Input @get:Optional abstract val json: Property<Boolean>

	@Option(option = "json", description = "Print machine-readable JSON.")
	fun setJsonOption(value: Boolean) { json.set(value) }

	/// Inspects the target view manifest, participant Git states, and reactor topology drift, then prints the summary.
	@TaskAction
	fun status() {
		val root = resolvedViewsRoot()
		val value = view.orNull?.takeIf { it.isNotBlank() }
			?: ViewSupport.currentView(taskProjectDir)?.path
			?: ViewSupport.availableViews(root, setOf(ReactorViewKind.SHARED, ReactorViewKind.WORKTREE, ReactorViewKind.RELEASE_TAG)).firstOrNull()
			?: throw GradleException(ViewSupport.usage("viewStatus", "--view=<name|path> [--json]"))
		val viewDir = resolvePath(root, value)
		if (!viewDir.isDirectory) throw GradleException("View does not exist: ${viewDir.absolutePath}")
		val props = readPropertiesFile(File(viewDir, ReactorConfig.FILE_VIEW_PROPS))
		val manifest = ViewManifest.readOrNull(viewDir)
		val topology = manifest?.takeIf { it.kind == ReactorViewKind.WORKTREE || it.kind == ReactorViewKind.SHARED }
			?.let { ViewSupport.inspectTopology(viewDir, it, taskConfig.ignoredDirs()) }
		val status = manifest?.participants.orEmpty().map { p ->
			val dir = p.effectiveDir()
			val git = GitRepo(dir)
			val hasGit = dir.isDirectory && git.isGitRepo()
			val removedInReactor = !p.isCloneAdded() && !p.repo.isDirectory
			val trackBase = hasGit && !p.isCloneAdded() && !removedInReactor
			JsonDocument.create()
				.set(ViewParticipant.FIELD_NAME, p.name)
				.set(ViewParticipant.FIELD_KIND, p.kind)
				.set(ViewParticipant.FIELD_BRANCH, if (hasGit) git.abbrevRef() else "<missing>")
				.set("dirty", hasGit && !git.isClean())
				.set("ahead", if (trackBase) git.commitCount("${p.base}..${ReactorConfig.HEAD}") else 0)
				.set("behind", if (trackBase) git.commitCount("${ReactorConfig.HEAD}..${p.base}") else 0)
				.setIfNotNull(ViewParticipant.FIELD_ORIGIN, p.origin)
				.apply { if (removedInReactor) set("removedInReactor", true) }
				.setIfNotNull(ViewParticipant.FIELD_ROLE, p.role)
				.setIfNotNull(ViewParticipant.FIELD_TAG, p.tag)
		}
		val result = JsonDocument.create()
			.set(ViewManifest.FIELD_VIEW, manifest?.view?.ifEmpty { null } ?: props[ReactorConfig.KEY_VIEW] ?: viewDir.name)
			.set("directory", viewDir.absolutePath)
			.set(ViewManifest.FIELD_KIND, manifest?.rawKind?.ifEmpty { null } ?: props[ReactorConfig.KEY_VIEW_KIND] ?: ReactorViewKind.SHARED.id)
			.set(ViewManifest.FIELD_MODE, manifest?.mode)
			.set(ViewManifest.FIELD_TAG, manifest?.tag)
			.set(ViewManifest.FIELD_TARGETS, manifest?.targets)
			.set(ViewManifest.FIELD_MODULES, manifest?.modules)
			.set(ViewManifest.FIELD_PLAN_HASH, manifest?.planHash)
			.set(ViewManifest.FIELD_BRANCH, manifest?.branch?.ifEmpty { null })
			.set(ViewManifest.FIELD_PARTICIPANTS, status)
			.set("addedInClone", topology?.cloneAddedParticipants.orEmpty().map { it.name })
			.set("untrackedInClone", topology?.untrackedCloneModules.orEmpty().map { it.name })
			.set("retiredInClone", topology?.retiredModules.orEmpty())
			.set("removedInReactor", topology?.removedInReactor.orEmpty().map { it.name })
			.set("addedInReactor", topology?.addedInReactor.orEmpty().map { it.name })
		if (json.getOrElse(false)) {
			print(result.render())
		} else {
			println("View:        ${result.get(ViewManifest.FIELD_VIEW)}")
			println("Directory:   ${result.get("directory")}")
			println("Kind:        ${result.get(ViewManifest.FIELD_KIND)}")
			println("Mode:        ${result.get(ViewManifest.FIELD_MODE)}")
			result.get(ViewManifest.FIELD_TAG)?.let { println("Tag:         $it") }
			println("Plan hash:   ${result.get(ViewManifest.FIELD_PLAN_HASH) ?: "unknown"}")
			status.forEach { entry ->
				val roleSuffix = entry.get(ViewParticipant.FIELD_ROLE)?.let { role -> ", $role" }.orEmpty()
				val originSuffix = entry.get(ViewParticipant.FIELD_ORIGIN)?.let { origin -> ", $origin" }.orEmpty()
				val removedTag = if (entry.get("removedInReactor") == true) " [REMOVED-IN-REACTOR]" else ""
				val tagPrefix = entry.get(ViewParticipant.FIELD_TAG)?.let { tag -> "tag=$tag " }.orEmpty()
				println("Participant: ${entry.get(ViewParticipant.FIELD_NAME)} [${entry.get(ViewParticipant.FIELD_KIND)}$roleSuffix$originSuffix]$removedTag ${tagPrefix}${entry.get(ViewParticipant.FIELD_BRANCH)} dirty=${entry.get("dirty")} ahead=${entry.get("ahead")} behind=${entry.get("behind")}")
			}
			if (topology != null) {
				if (topology.retiredModules.isNotEmpty()) println("Retired:     ${topology.retiredModules.joinToString(", ")}")
				if (topology.untrackedCloneModules.isNotEmpty()) println("Untracked:   ${topology.untrackedCloneModules.joinToString(", ") { it.name }}")
				if (topology.removedInReactor.isNotEmpty()) println("Removed:     ${topology.removedInReactor.joinToString(", ") { it.name }} (deleted in reactor)")
				if (topology.addedInReactor.isNotEmpty()) println("New deps:    ${topology.addedInReactor.joinToString(", ") { it.name }} (available in reactor)")
			}
		}
	}
}
