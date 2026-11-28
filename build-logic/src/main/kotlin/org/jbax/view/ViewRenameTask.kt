package org.jbax.view

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import java.io.*
import java.nio.file.*

/// Renames a worktree clone while preserving its timestamp and lane.
abstract class ViewRenameTask : TargetViewTask() {
	@get:Input @get:Optional abstract val newSlug: Property<String>

	@Option(option = "new-slug", description = "New clone slug.")
	fun setNewSlugOption(value: String) { newSlug.set(value) }

	@TaskAction
	fun renameView() {
		val root = resolvedViewsRoot()
		val old = resolveWorktreeView(root, "viewRename", "--new-slug=<slug> [--view=<name|path>]")
		val slug = newSlug.orNull?.takeIf { it.isNotBlank() }
			?: throw GradleException(ViewSupport.usage("viewRename", "--view=<name|path> --new-slug=<slug>"))
		ViewSupport.validateSlug(slug)
		val target = File(root, slug)
		if (!old.isDirectory) throw GradleException("Clone does not exist: $old")
		if (target.exists()) throw GradleException("Target already exists: $target")
		withMergeLock(root) {
			val manifest = ViewManifest.read(old)
			manifest.requireKind(ReactorViewKind.WORKTREE, old)
			val newBranch = "view/${manifest.timestamp}-$slug"
			manifest.participants.forEach { p ->
				val branchGit = if (p.isCloneAdded()) GitRepo(p.worktreeUnder(old)) else p.repoGit()
				if (branchGit.branchExists(newBranch)) throw GradleException("Branch $newBranch already exists in ${branchGit.dir}")
			}
			Files.createDirectories(File(target, ReactorConfig.DIR_MODULES).toPath())
			if (manifest.participants.any { it.kind == ViewParticipant.KIND_PRIVATE_TESTS }) {
				Files.createDirectories(File(target, ReactorConfig.DIR_TESTS).toPath())
			}
			val moved = mutableListOf<Triple<ViewParticipant, File, File>>()
			try {
				manifest.participants.forEach { p ->
					val oldWorktree = p.worktreeUnder(old)
					val newWorktree = p.worktreeUnder(target)
					if (p.isCloneAdded()) {
						Files.move(oldWorktree.toPath(), newWorktree.toPath())
						moved += Triple(p, oldWorktree, newWorktree)
						GitRepo(newWorktree).renameCurrentBranch(newBranch)
					} else {
						p.repoGit().run("worktree", "move", oldWorktree.path, newWorktree.path)
						moved += Triple(p, oldWorktree, newWorktree)
						GitRepo(newWorktree).renameCurrentBranch(newBranch)
					}
				}
				val buildDirName = taskConfig.value(ReactorConfig.KEY_BUILD_DIR, ReactorConfig.DEFAULT_BUILD_DIR)
				val parentLink = File(old, "${ReactorConfig.DIR_MODULES}/$buildDirName")
				if (Files.isSymbolicLink(parentLink.toPath())) {
					Files.createSymbolicLink(File(target, "${ReactorConfig.DIR_MODULES}/$buildDirName").toPath(), Files.readSymbolicLink(parentLink.toPath()))
				} else if (parentLink.isDirectory) {
					ViewSupport.copyTree(parentLink, File(target, "${ReactorConfig.DIR_MODULES}/$buildDirName"))
					File(target, "${ReactorConfig.DIR_MODULES}/$buildDirName/gradlew").takeIf { it.isFile }?.setExecutable(true)
				}
				Files.list(old.toPath()).use { stream ->
					stream.filter { it.fileName.toString() !in setOf(ReactorConfig.DIR_MODULES, ReactorConfig.DIR_TESTS) }.forEach { path ->
						val dest = target.toPath().resolve(old.toPath().relativize(path))
						if (Files.isDirectory(path)) ViewSupport.copyTree(path.toFile(), dest.toFile())
						else Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING)
					}
				}
				val props = File(target, ReactorConfig.FILE_VIEW_PROPS)
				if (props.isFile) {
					PropertiesFile.read(props)
						.set(ReactorConfig.KEY_MODULES_DIR, File(target, ReactorConfig.DIR_MODULES).invariantSeparatorsPath)
						.set(ReactorConfig.KEY_VIEW_BRANCH, newBranch)
						.set(ReactorConfig.KEY_VERSION_QUALIFIER, "${manifest.timestamp}-$slug")
						.set(ReactorConfig.KEY_NAME, "$slug-view")
						.save()
				}
				val updated = manifest.edit()
					.set(ViewManifest.FIELD_VIEW, slug)
					.set(ViewManifest.FIELD_BRANCH, newBranch)
					.set(ViewManifest.FIELD_MODULES_DIR, File(target, ReactorConfig.DIR_MODULES).path)
					.set(ViewManifest.FIELD_PARTICIPANTS, manifest.participants.map { p ->
						JsonDocument.of(p.raw)
							.set(ViewParticipant.FIELD_WORKTREE, p.worktreeUnder(target).path)
							.set(ViewParticipant.FIELD_BRANCH, newBranch)
					})
				ViewSupport.writeManifest(target, updated)
				manifest.participants.forEach { p ->
					val movedDir = p.worktreeUnder(target)
					if (p.isCloneAdded()) {
						if (!movedDir.isDirectory || GitRepo(movedDir).branch() != newBranch) {
							throw GradleException("Moved clone-added module ${p.name} is not on $newBranch at $movedDir")
						}
					} else if (!p.repoGit().run("worktree", "list").contains(movedDir.canonicalPath)) {
						throw GradleException("Worktree move not visible in ${p.repo}")
					}
				}
				ViewSupport.rewriteRefreshHook(root, old, target, slug, deleteOld = true)
				old.deleteRecursively()
			} catch (e: Exception) {
				moved.reversed().forEach { (p, oldWorktree, newWorktree) ->
					if (p.isCloneAdded()) {
						runCatching { Files.move(newWorktree.toPath(), oldWorktree.toPath()) }
						GitRepo(oldWorktree).renameCurrentBranchOrNull(manifest.branch)
					} else {
						p.repoGit().runOrNull("worktree", "move", newWorktree.path, oldWorktree.path)
						GitRepo(oldWorktree).renameCurrentBranchOrNull(manifest.branch)
						p.repoGit().pruneWorktrees()
					}
				}
				target.deleteRecursively()
				File(root, "${ReactorConfig.DIR_VIEW_REFRESH}/$slug.${ReactorConfig.FILE_SETTINGS}").delete()
				throw e
			}
			logger.lifecycle("renamed {} -> {}; branch {}", old.absolutePath, target.absolutePath, newBranch)
		}
	}
}
