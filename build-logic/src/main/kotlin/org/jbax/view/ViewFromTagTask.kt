package org.jbax.view

import org.gradle.api.*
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
		val tagValue = tag.orNull?.takeIf { it.isNotBlank() }
			?: throw GradleException(tagUsageError(root, reactorRoot))
		val slugValue = slug.orNull?.takeIf { it.isNotBlank() }
			?: throw GradleException(ViewSupport.usage("viewFromTag", TAG_USAGE))
		ViewSupport.validateSlug(slugValue)
		val target = File(root, slugValue)
		if (target.exists()) throw GradleException("View already exists: $target")

		val match = TAG_REGEX.find(tagValue)
		val moduleName: String
		val jdk: Int
		val taggedVersion: String
		val manifestToml: TomlDocument
		val explicitTagFormat: String?
		if (match != null) {
			moduleName = match.groupValues[1]
			jdk = match.groupValues[2].toInt()
			manifestToml = TomlDocument.parse(readManifestFromTag(reactorRoot, moduleName, tagValue))
			taggedVersion = manifestToml.get("release", "version")?.takeIf { it.isNotBlank() }
				?: match.groupValues[3]
			explicitTagFormat = manifestToml.get("release", "tagFormat")?.takeIf { it.isNotBlank() }
				?: "{module}_jdk{jdk}.{version}"
		} else {
			moduleName = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
				?: throw GradleException("Not a module release tag: $tagValue (pass --module=<name> for non-<module>_jdk<N>.<version> tags)\n${availableTagsLine(root, reactorRoot)}")
			manifestToml = TomlDocument.parse(readManifestFromTag(reactorRoot, moduleName, tagValue))
			val manifestJdk = manifestToml.getInt("release", "jdk")
				?: throw GradleException("Release manifest in tag $tagValue has no valid integer [release] jdk")
			val manifestVersion = manifestToml.get("release", "version")?.takeIf { it.isNotBlank() }
				?: throw GradleException("Release manifest in tag $tagValue has no [release] version")
			jdk = manifestJdk
			taggedVersion = manifestVersion
			explicitTagFormat = manifestToml.get("release", "tagFormat")?.takeIf { it.isNotBlank() }
				?: taskConfig.rawValue(PrepareReleaseTask.KEY_TAG_FORMAT)?.trim()?.takeIf { it.isNotEmpty() }
		}
		val parent = manifestToml.get("release", "parent")
			?: throw GradleException("Release manifest has no parent")
		val dependencies = manifestToml.entries("dependencies")
		val testDependencies = manifestToml.entries("test-dependencies")
		val parentWorktree = File(target, ViewSupport.DIR_PARENT_SCAFFOLD)
		val created = mutableListOf<Pair<File, File>>()
		withMergeLock(root) {
			try {
				Files.createDirectories(target.toPath())
				GitRepo(taskRootDir).run("worktree", "add", "--detach", parentWorktree.path, parent)
				created += taskRootDir to parentWorktree
				ViewSupport.copyBuildDefinition(parentWorktree, target, listOf(ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS, ReactorConfig.FILE_GRADLE_PROPS))
				Files.createDirectories(File(target, ReactorConfig.DIR_MODULES).toPath())
				val participants = mutableListOf<Map<String, Any?>>()
				val checkedOut = LinkedHashMap<String, File>()

				fun checkoutParticipant(dep: String, requestedRef: String?, role: String) {
					if (dep in checkedOut) return
					val local = File(reactorRoot, dep)
					val worktree = File(target, "${ReactorConfig.DIR_MODULES}/$dep")
					val sameTag = GitRepo.releaseTag(dep, jdk, taggedVersion, explicitTagFormat)
					val repo: File
					val resolvedRef: String
					if (local.isDirectory && GitRepo(local).isGitRepo()) {
						val localGit = GitRepo(local)
						repo = local
						resolvedRef = if (requestedRef != null) {
							localGit.resolveCommit(requestedRef)
							requestedRef
						} else if (localGit.tagExists(sameTag)) sameTag else localGit.requireHeadSha()
						localGit.run("worktree", "add", "--detach", worktree.path, resolvedRef)
						created += repo to worktree
					} else {
						val scm = requireScmUrl(dep)
						resolvedRef = cloneRemoteParticipant(target, scm, dep, worktree, requestedRef, sameTag)
						repo = worktree
					}
					checkedOut[dep] = worktree
					participants += linkedMapOf(
						ViewParticipant.FIELD_NAME to dep,
						ViewParticipant.FIELD_KIND to if (worktree.isNestedBuild()) ViewParticipant.KIND_NESTED_BUILD else ViewParticipant.KIND_MODULE,
						ViewParticipant.FIELD_ROLE to role, ViewParticipant.FIELD_REPO to repo.path,
						ViewParticipant.FIELD_WORKTREE to worktree.path, ViewParticipant.FIELD_TAG to resolvedRef
					)
				}

				dependencies.forEach { (dep, depTag) -> checkoutParticipant(dep, depTag, "dependency") }
				checkoutParticipant(moduleName, tagValue, "owner")
				testDependencies.forEach { (dep, depRef) -> checkoutParticipant(dep, depRef, "test-dependency") }

				val pending = ArrayDeque(checkedOut.keys.toList())
				while (pending.isNotEmpty()) {
					val dir = checkedOut[pending.removeFirst()] ?: continue
					dir.declaredProjectDependencies().forEach { dep ->
						if (dep !in checkedOut) {
							checkoutParticipant(dep, null, "test-dependency")
							pending.addLast(dep)
						}
					}
				}

				if (participants.any { it[ViewParticipant.FIELD_KIND] == ViewParticipant.KIND_NESTED_BUILD }) {
					val buildDirName = taskConfig.value(ReactorConfig.KEY_BUILD_DIR, ReactorConfig.DEFAULT_BUILD_DIR)
					ViewSupport.linkOrCopyParentScaffold(target, buildDirName)
					ViewSupport.pointViewAtScaffoldBuildLogic(target, buildDirName)
				}
				PropertiesFile.create()
					.set(ReactorConfig.KEY_NAME, "release-${slug.get()}")
					.set(ReactorConfig.KEY_VIEW, moduleName)
					.set(ReactorConfig.KEY_VIEW_KIND, ReactorViewKind.RELEASE_TAG.id)
					.set(ReactorConfig.KEY_TARGET_JDK, jdk.toString())
					.set(ReactorConfig.KEY_VERSION_TAG_BASED, "true")
					.setIfNotBlank(PrepareReleaseTask.KEY_TAG_FORMAT, explicitTagFormat)
					.set(ReactorConfig.KEY_MODULES_DIR, File(target, ReactorConfig.DIR_MODULES).invariantSeparatorsPath)
					.save(File(target, ReactorConfig.FILE_VIEW_PROPS))
				ViewSupport.writeManifest(
					target,
					JsonDocument.create()
						.set(ViewManifest.FIELD_SCHEMA, 1)
						.set(ViewManifest.FIELD_KIND, ReactorViewKind.RELEASE_TAG.id)
						.set(ViewManifest.FIELD_VIEW, slug.get())
						.set(ViewManifest.FIELD_TARGETS, listOf(moduleName))
						.set(ViewManifest.FIELD_MODULES, checkedOut.keys.toList())
						.set(ViewManifest.FIELD_MODE, "release")
						.set(ViewManifest.FIELD_TAG, tagValue)
						.set(ViewManifest.FIELD_PARENT, parent)
						.set(ViewManifest.FIELD_CREATED_AT, OffsetDateTime.now().toString())
						.set(ViewManifest.FIELD_PARENT_REPO, taskRootDir.path)
						.set(ViewManifest.FIELD_PARENT_WORKTREE, parentWorktree.path)
						.set(ViewManifest.FIELD_MODULES_DIR, File(target, ReactorConfig.DIR_MODULES).path)
						.set(ViewManifest.FIELD_PARTICIPANTS, participants)
				)
				logger.lifecycle("Release-tag view ready: {}", target.absolutePath)
			} catch (e: Exception) {
				ViewSupport.rollbackWorktrees(created, target)
				throw e
			}
		}
	}

	private fun readManifestFromTag(reactorRoot: File, module: String, tagValue: String): String {
		val local = File(reactorRoot, module)
		var tempDir: File? = null
		return try {
			val repo = if (local.isDirectory && GitRepo(local).isGitRepo()) {
				local
			} else {
				val scm = requireScmUrl(module)
				tempDir = Files.createTempDirectory("module-").toFile()
				File(tempDir, module).also {
					GitRepo(tempDir).run("clone", "--quiet", "--branch", tagValue, "$scm/$module.git", it.path)
				}
			}
			runCatching { GitRepo(repo).run("show", "$tagValue:${ReactorConfig.FILE_RELEASE_MANIFEST}") }
				.getOrElse { throw GradleException("Tag $tagValue has no ${ReactorConfig.FILE_RELEASE_MANIFEST}") }
		} finally {
			tempDir?.deleteRecursively()
		}
	}

	private fun cloneRemoteParticipant(target: File, scm: String, dep: String, worktree: File, requestedRef: String?, sameTag: String): String {
		val targetGit = GitRepo(target)
		val refToTry = requestedRef ?: sameTag
		if (runCatching { targetGit.run("clone", "--quiet", "--branch", refToTry, "$scm/$dep.git", worktree.path) }.isSuccess) {
			return refToTry
		}
		worktree.deleteRecursively()
		targetGit.run("clone", "--quiet", "$scm/$dep.git", worktree.path)
		val wtGit = GitRepo(worktree)
		return if (requestedRef != null) {
			wtGit.run("checkout", "--quiet", "--detach", requestedRef)
			requestedRef
		} else {
			wtGit.requireHeadSha()
		}
	}

	private fun requireScmUrl(dep: String): String =
		taskConfig.value(ReactorConfig.KEY_SCM_URL, "").trimEnd('/').ifBlank {
			throw GradleException("Dependency repository $dep is absent locally and ${ReactorConfig.KEY_SCM_URL} is unset")
		}

	private fun tagUsageError(root: File, reactorRoot: File): String =
		"${ViewSupport.usage("viewFromTag", TAG_USAGE)}\n${availableTagsLine(root, reactorRoot)}"

	private fun availableTagsLine(root: File, reactorRoot: File): String {
		val (after, mods) = ViewSupport.context(root)
		val tagFormat = taskConfig.rawValue(PrepareReleaseTask.KEY_TAG_FORMAT)?.trim()?.takeIf { it.isNotEmpty() }
		return ViewSupport.availableLine("Release tags", ViewSupport.availableTags(reactorRoot, after, mods, tagFormat = tagFormat))
	}

	companion object {
		private const val TAG_USAGE = "--tag=<module_jdk<N>.<version>> --slug=<slug>"
		private val TAG_REGEX = Regex("^(.+)_jdk([0-9]+)\\.([0-9].*)$")
	}
}
