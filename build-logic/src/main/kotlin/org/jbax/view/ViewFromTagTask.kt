package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*
import java.time.*

/// Materializes a detached release-tag view from release-dependencies.toml.
abstract class ViewFromTagTask : ViewTask() {
	@get:Input @get:Optional abstract val tag: Property<String>
	@get:Input @get:Optional abstract val slug: Property<String>
	@get:Input @get:Optional abstract val module: Property<String>

	@Option(option = "tag", description = "Module release tag, e.g. text_jdk27.1.0.4 or v1.0.4 (with --module).")
	fun setTagOption(value: String) { tag.set(value) }
	@Option(option = "slug", description = "View directory slug.")
	fun setSlugOption(value: String) { slug.set(value) }
	@Option(option = "module", description = "Module name when --tag does not encode <module>_jdk<N>.<version> (e.g. v1.0.0).")
	fun setModuleOption(value: String) { module.set(value) }

	@TaskAction
	fun createFromTag() {
		val root = resolvedViewsRoot()
		val reactorRoot = taskModulesRoot
		val tagValue = tag.requireText("${viewUsage("viewFromTag", TAG_USAGE)}\n${availableTagsLine(root, reactorRoot)}")
		val slugValue = requireSlugOption(slug, "viewFromTag", TAG_USAGE)
		val target = root / slugValue
		target.requireAbsent("View")

		val match = TAG_REGEX.find(tagValue)
		val moduleName = match?.groupValues?.get(1) ?: module.requireText("Not a module release tag: $tagValue (pass --module=<name> for non-<module>_jdk<N>.<version> tags)\n${availableTagsLine(root, reactorRoot)}")
		val manifestToml = parseToml<ReleaseManifestFile>(readManifestFromTag(reactorRoot, moduleName, tagValue))
		val release = manifestToml.release
		val jdk = match?.groupValues?.get(2)?.toInt() ?: release.jdk ?: fail("Release manifest in tag $tagValue has no valid integer [release] jdk")
		val taggedVersion = if (match != null) release.version.trimmedOrNull() ?: match.groupValues[3] else release.version.trimmedOrNull() ?: fail("Release manifest in tag $tagValue has no [release] version")
		val explicitTagFormat = release.tagFormat.trimmedOrNull() ?: if (match != null) "{module}_jdk{jdk}.{version}" else taskConfig.configuredReleaseTagFormat()
		val parent = release.parent.trimmedOrNull() ?: fail("Release manifest has no parent")
		val parentWorktree = target / DIR_PARENT_SCAFFOLD

		withMergeLock(root) {
			WorktreeProvisioningTx().run(targetDir = target) { tx ->
				target.ensureDir()
				tx.addWorktree(taskRootDir, parentWorktree, parent, detach = true)
				copyBuildDefinition(parentWorktree, target, BUILD_DEF_FILES)
				target.modulesDir.ensureDir()
				val participants = mutableListOf<ViewParticipant>()
				val checkedOut = LinkedHashMap<String, File>()
				var hasNestedBuild = false

				fun checkoutParticipant(dep: String, requestedRef: String?, role: String) {
					if (dep in checkedOut) return
					val local = reactorRoot / dep
					val worktree = target.modulesDir / dep
					val sameTag = GitRepo.releaseTag(dep, jdk, taggedVersion, explicitTagFormat)
					val repo: File
					val resolvedRef: String
					if (GitRepo(local).isGitRepo()) {
						val localGit = GitRepo(local)
						repo = local
						resolvedRef = if (requestedRef != null) { localGit.resolveCommit(requestedRef); requestedRef } else if (localGit.tagExists(sameTag)) sameTag else localGit.requireHeadSha()
						tx.addWorktree(repo, worktree, resolvedRef, detach = true)
					} else {
						resolvedRef = cloneRemoteParticipant(target, requireScmUrl(dep), dep, worktree, requestedRef, sameTag)
						repo = worktree
					}
					checkedOut[dep] = worktree
					val kind = if (worktree.isNestedBuild()) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE
					if (kind == ViewParticipant.KIND_NESTED_BUILD) hasNestedBuild = true
					participants += ViewParticipant(
						name = dep,
						kind = kind,
						repo = repo,
						worktree = worktree,
						role = role,
						tag = resolvedRef
					)
				}

				manifestToml.dependencies.forEach { (dep, depTag) -> checkoutParticipant(dep, depTag, "dependency") }
				checkoutParticipant(moduleName, tagValue, "owner")
				manifestToml.testDependencies.orEmpty().forEach { (dep, depRef) -> checkoutParticipant(dep, depRef, "test-dependency") }

				val pending = ArrayDeque(checkedOut.keys.toList())
				while (pending.isNotEmpty()) {
					val dir = checkedOut[pending.removeFirst()] ?: continue
					dir.declaredProjectDependencies().forEach { dep ->
						if (dep !in checkedOut) { checkoutParticipant(dep, null, "test-dependency"); pending.addLast(dep) }
					}
				}

				if (hasNestedBuild) wireNestedBuildScaffold(target, taskConfig.buildDir, copyFromTarget = false)
				writePropertiesFile(
					target.viewPropsFile,
					linkedMapOf(
						ReactorConfig.KEY_NAME to "release-$slugValue",
						ReactorConfig.KEY_VIEW to moduleName,
						ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.RELEASE_TAG.id,
						ReactorConfig.KEY_TARGET_JDK to jdk.toString(),
						ReactorConfig.KEY_VERSION_TAG_BASED to "true",
						ReactorConfig.KEY_MODULES_DIR to target.modulesDir.unixPath
					).apply {
						if (!explicitTagFormat.isNullOrBlank()) put(ReactorConfig.KEY_RELEASE_TAG_FORMAT, explicitTagFormat)
					}
				)
				ViewManifest(
					view = slugValue,
					rawKind = ReactorViewKind.RELEASE_TAG.id,
					mode = "release",
					tag = tagValue,
					parent = parent,
					modulesDir = target.modulesDir,
					targets = listOf(moduleName),
					modules = checkedOut.keys.toList(),
					createdAt = OffsetDateTime.now().toString(),
					parentRepo = taskRootDir,
					parentWorktree = parentWorktree,
					participants = participants
				).save(target)
				logger.lifecycle("Release-tag view ready: {}", target.absolutePath)
			}
		}
	}

	private fun readManifestFromTag(reactorRoot: File, module: String, tagValue: String): String {
		val local = reactorRoot / module
		var tempDir: File? = null
		return try {
			val repo = if (GitRepo(local).isGitRepo()) local else {
				tempDir = Files.createTempDirectory("module-").toFile()
				(tempDir / module).also { GitRepo(tempDir).run("clone", "--quiet", "--branch", tagValue, "${requireScmUrl(module)}/$module.git", it.path) }
			}
			runCatching { GitRepo(repo).run("show", "$tagValue:${ReactorConfig.FILE_RELEASE_MANIFEST}") }.getOrElse { fail("Tag $tagValue has no ${ReactorConfig.FILE_RELEASE_MANIFEST}") }
		} finally { tempDir?.deleteTree() }
	}

	private fun cloneRemoteParticipant(target: File, scm: String, dep: String, worktree: File, requestedRef: String?, sameTag: String): String {
		val targetGit = GitRepo(target)
		val refToTry = requestedRef ?: sameTag
		if (runCatching { targetGit.run("clone", "--quiet", "--branch", refToTry, "$scm/$dep.git", worktree.path) }.isSuccess) return refToTry
		worktree.deleteTree()
		targetGit.run("clone", "--quiet", "$scm/$dep.git", worktree.path)
		val wtGit = GitRepo(worktree)
		return if (requestedRef != null) { wtGit.run("checkout", "--quiet", "--detach", requestedRef); requestedRef } else wtGit.requireHeadSha()
	}

	private fun requireScmUrl(dep: String): String = taskConfig.scmUrl.trimEnd('/').ifBlank { fail("Dependency repository $dep is absent locally and ${ReactorConfig.KEY_SCM_URL} is unset") }

	private fun availableTagsLine(root: File, reactorRoot: File): String {
		val (after, mods) = viewContext(root)
		return availableLine("Release tags", availableTags(reactorRoot, after, mods, tagFormat = taskConfig.configuredReleaseTagFormat()))
	}

	companion object {
		private const val TAG_USAGE = "--tag=<module_jdk<N>.<version>> --slug=<slug>"
		private val TAG_REGEX = Regex("^(.+)_jdk([0-9]+)\\.([0-9].*)$")
	}
}
