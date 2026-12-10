package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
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
		if (target.exists()) fail("View already exists: $target")

		val match = TAG_REGEX.find(tagValue)
		val moduleName = match?.groupValues?.get(1) ?: module.requireText("Not a module release tag: $tagValue (pass --module=<name> for non-<module>_jdk<N>.<version> tags)\n${availableTagsLine(root, reactorRoot)}")
		val manifestToml = TomlDocument.parse(readManifestFromTag(reactorRoot, moduleName, tagValue))
		val jdk = match?.groupValues?.get(2)?.toInt() ?: manifestToml.requireInt("release", "jdk", "Release manifest in tag $tagValue has no valid integer [release] jdk")
		val taggedVersion = if (match != null) manifestToml.get("release", "version") ?: match.groupValues[3] else manifestToml.require("release", "version", "Release manifest in tag $tagValue has no [release] version")
		val explicitTagFormat = manifestToml.get("release", "tagFormat") ?: if (match != null) "{module}_jdk{jdk}.{version}" else taskConfig.configuredReleaseTagFormat()
		val parent = manifestToml.require("release", "parent", "Release manifest has no parent")
		val parentWorktree = target / DIR_PARENT_SCAFFOLD
		val created = mutableListOf<Pair<File, File>>()

		withMergeLock(root) {
			try {
				target.ensureDir()
				GitRepo(taskRootDir).addWorktree(parentWorktree, parent, detach = true)
				created += taskRootDir to parentWorktree
				copyBuildDefinition(parentWorktree, target, BUILD_DEF_FILES)
				target.modulesDir.ensureDir()
				val participants = mutableListOf<JsonDocument>()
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
						localGit.addWorktree(worktree, resolvedRef, detach = true)
						created += repo to worktree
					} else {
						resolvedRef = cloneRemoteParticipant(target, requireScmUrl(dep), dep, worktree, requestedRef, sameTag)
						repo = worktree
					}
					checkedOut[dep] = worktree
					val kind = if (worktree.isNestedBuild()) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE
					if (kind == ViewParticipant.KIND_NESTED_BUILD) hasNestedBuild = true
					participants += participantJson(dep, kind, repo, worktree, role = role, tag = resolvedRef)
				}

				manifestToml.entries("dependencies").forEach { (dep, depTag) -> checkoutParticipant(dep, depTag, "dependency") }
				checkoutParticipant(moduleName, tagValue, "owner")
				manifestToml.entries("test-dependencies").forEach { (dep, depRef) -> checkoutParticipant(dep, depRef, "test-dependency") }

				val pending = ArrayDeque(checkedOut.keys.toList())
				while (pending.isNotEmpty()) {
					val dir = checkedOut[pending.removeFirst()] ?: continue
					dir.declaredProjectDependencies().forEach { dep ->
						if (dep !in checkedOut) { checkoutParticipant(dep, null, "test-dependency"); pending.addLast(dep) }
					}
				}

				if (hasNestedBuild) wireNestedBuildScaffold(target, taskConfig.buildDir, copyFromTarget = false)
				PropertiesFile.create()
					.set(ReactorConfig.KEY_NAME, "release-$slugValue")
					.set(ReactorConfig.KEY_VIEW, moduleName)
					.set(ReactorConfig.KEY_VIEW_KIND, ReactorViewKind.RELEASE_TAG.id)
					.set(ReactorConfig.KEY_TARGET_JDK, jdk.toString())
					.set(ReactorConfig.KEY_VERSION_TAG_BASED, "true")
					.setIfNotBlank(ReactorConfig.KEY_RELEASE_TAG_FORMAT, explicitTagFormat)
					.set(ReactorConfig.KEY_MODULES_DIR, target.modulesDir.unixPath)
					.save(target.viewPropsFile)
				writeManifest(target, JsonDocument.create()
					.set(FIELD_SCHEMA, 1)
					.set(FIELD_KIND, ReactorViewKind.RELEASE_TAG.id)
					.set(FIELD_VIEW, slugValue)
					.set(FIELD_TARGETS, listOf(moduleName))
					.set(FIELD_MODULES, checkedOut.keys.toList())
					.set(FIELD_MODE, "release")
					.set(FIELD_TAG, tagValue)
					.set(FIELD_PARENT, parent)
					.set(FIELD_CREATED_AT, OffsetDateTime.now().toString())
					.set(FIELD_PARENT_REPO, taskRootDir.path)
					.set(FIELD_PARENT_WORKTREE, parentWorktree.path)
					.set(FIELD_MODULES_DIR, target.modulesDir.path)
					.set(FIELD_PARTICIPANTS, participants))
				logger.lifecycle("Release-tag view ready: {}", target.absolutePath)
			} catch (e: Exception) {
				rollbackWorktrees(created, target)
				throw e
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
		} finally { tempDir?.deleteRecursively() }
	}

	private fun cloneRemoteParticipant(target: File, scm: String, dep: String, worktree: File, requestedRef: String?, sameTag: String): String {
		val targetGit = GitRepo(target)
		val refToTry = requestedRef ?: sameTag
		if (runCatching { targetGit.run("clone", "--quiet", "--branch", refToTry, "$scm/$dep.git", worktree.path) }.isSuccess) return refToTry
		worktree.deleteRecursively()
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
