package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*

/// Runs configured pre-release tasks, verifies a clean Git repository, computes the next
/// semantic version (`--patch`, `--minor`, `--major`, or `--release-version`), and creates
/// an annotated Git release tag (optionally pushing it with `--push`).
/// Refuses to guess missing tag format, initial version, pre-release task lists, or target JDK settings.
abstract class PrepareReleaseTask : DefaultTask() {
	@get:Internal abstract val projectRootDir: DirectoryProperty
	@get:Input abstract val moduleName: Property<String>
	@get:Input @get:Optional abstract val targetJdkValue: Property<Int>
	@get:Input @get:Optional abstract val tagFormat: Property<String>
	@get:Input @get:Optional abstract val initialVersion: Property<String>
	@get:Input abstract val configuredTasks: ListProperty<String>
	@get:Input abstract val viewKindId: Property<String>
	@get:Input @get:Optional abstract val bumpMajor: Property<Boolean>
	@get:Input @get:Optional abstract val bumpMinor: Property<Boolean>
	@get:Input @get:Optional abstract val bumpPatch: Property<Boolean>
	@get:Input @get:Optional abstract val explicitVersion: Property<String>
	@get:Input @get:Optional abstract val dryRun: Property<Boolean>
	@get:Input @get:Optional abstract val pushTag: Property<Boolean>

	@Option(option = "major", description = "Increment the major version segment (X+1.0.0).")
	fun setMajorOption(value: Boolean) { bumpMajor.set(value) }
	@Option(option = "minor", description = "Increment the minor version segment (X.Y+1.0).")
	fun setMinorOption(value: Boolean) { bumpMinor.set(value) }
	@Option(option = "patch", description = "Increment the patch version segment (X.Y.Z+1).")
	fun setPatchOption(value: Boolean) { bumpPatch.set(value) }
	@Option(option = "release-version", description = "Explicit semantic version to tag (overrides --major/--minor/--patch).")
	fun setReleaseVersionOption(value: String) { explicitVersion.set(value) }
	@Option(option = "release-dry-run", description = "Validate gates and print the planned version/tag without creating a Git tag.")
	fun setDryRunOption(value: Boolean) { dryRun.set(value) }
	@Option(option = "push", description = "Push the newly created release tag to origin.")
	fun setPushOption(value: Boolean) { pushTag.set(value) }

	/// Validates view kind, options, and Git state, then tags the computed release version (or logs the plan in dry-run mode).
	@TaskAction
	fun prepareRelease() {
		validateViewAndOptions()
		val format = tagFormat.requireText("Missing required setting '${ReactorConfig.KEY_RELEASE_TAG_FORMAT}'. Configure it in gradle/reactor.properties (e.g. ${ReactorConfig.KEY_RELEASE_TAG_FORMAT}=v{version} or {module}_jdk{jdk}.{version}) or pass -P${ReactorConfig.KEY_RELEASE_TAG_FORMAT}=...")
		val dir = projectRootDir.canonical
		val git = requireCleanReleaseRepo(dir)
		val (prefix, suffix) = VersionFormat.splitTagFormat(format, moduleName.get(), targetJdkValue.orNull)
		val latestVersion = git.listTagsMatching("$prefix*$suffix").mapNotNull { VersionFormat.parseSemVer(it.removePrefix(prefix).removeSuffix(suffix)) }.maxOrNull()
		val nextVersion = resolveNextVersion(latestVersion)
		val tagName = "$prefix$nextVersion$suffix"
		if (git.tagExists(tagName)) fail("Release tag '$tagName' already exists in ${dir.name}.")
		applyOrLogReleaseTag(git, latestVersion, nextVersion, tagName)
	}

	private fun validateViewAndOptions() {
		val kind = ReactorViewKind.parseOrNull(viewKindId.get())
		if (kind == ReactorViewKind.SHARED || kind == ReactorViewKind.RELEASE_TAG) fail("Refusing to prepare release from ${kind.id} view; run prepareRelease in a worktree clone, reactor, or standalone repository.")
		val selectedBumps = listOf(bumpMajor, bumpMinor, bumpPatch).count { it.isTrue }
		if (selectedBumps > 1) fail("Specify at most one of --major, --minor, or --patch.")
		if (explicitVersion.text != null && selectedBumps > 0) fail("Cannot combine --release-version with --major, --minor, or --patch.")
	}

	private fun requireCleanReleaseRepo(dir: File): GitRepo {
		val git = GitRepo(dir)
		if (!git.isGitRepo()) fail("prepareRelease requires a Git repository at ${dir.absolutePath}")
		git.inProgressOperation()?.let { fail("Refusing to prepare release in ${dir.name}: Git operation '$it' is in progress.") }
		if (!git.isClean()) fail("Refusing to prepare release in ${dir.name}: working tree is not clean.\n${git.runOrNull("status", "--short").orEmpty()}")
		return git
	}

	private fun resolveNextVersion(latestVersion: SemVer?): String {
		explicitVersion.text?.let { explicit ->
			if (VersionFormat.parseSemVer(explicit) == null) fail("Invalid --release-version '$explicit': expected numeric semantic version like 1.2.3")
			return explicit
		}
		return computeNextVersion(latestVersion, initialVersion.text, bumpMajor.isTrue, bumpMinor.isTrue, bumpPatch.isTrue)
	}

	private fun applyOrLogReleaseTag(git: GitRepo, latestVersion: SemVer?, nextVersion: String, tagName: String) {
		val tasksRun = configuredTasks.get()
		if (dryRun.isTrue) {
			logger.lifecycle("prepareRelease [DRY-RUN]: module={} latest={} next={} tag={} gates={}", moduleName.get(), latestVersion?.format() ?: "<none>", nextVersion, tagName, tasksRun.csv())
			return
		}
		git.run("tag", "-a", tagName, "-m", "Release $tagName")
		logger.lifecycle("Created release tag '{}' at {} (version={}, gates={})", tagName, git.shortSha() ?: ReactorConfig.HEAD, nextVersion, tasksRun.csv())
		if (pushTag.isTrue) {
			git.run("push", "origin", tagName)
			logger.lifecycle("Pushed release tag '{}' to origin", tagName)
		}
	}

	companion object {
		internal fun computeNextVersion(latest: SemVer?, initialRaw: String?, major: Boolean, minor: Boolean, patch: Boolean): String {
			val base = latest ?: run {
				val raw = initialRaw.trimmedOrNull() ?: fail("Missing required setting '${ReactorConfig.KEY_VERSION_INITIAL}': no matching release tags exist yet. Set ${ReactorConfig.KEY_VERSION_INITIAL}=<X.Y.Z> in gradle/reactor.properties (e.g. 1.0.0) or pass --release-version=<X.Y.Z>.")
				VersionFormat.parseSemVer(raw) ?: fail("Invalid '${ReactorConfig.KEY_VERSION_INITIAL}' value '$raw' in gradle/reactor.properties: expected semantic version like 1.0.0.")
			}
			return when {
				major -> SemVer(base.major + 1, 0, 0).format()
				minor -> SemVer(base.major, base.minor + 1, 0).format()
				latest == null && !patch -> base.format()
				else -> SemVer(base.major, base.minor, base.patch + 1).format()
			}
		}
	}
}

/// Registers the `prepareRelease` task wired strictly to configured pre-release tasks (no silent defaults or forced tasks).
fun Project.registerPrepareReleaseTask(isRoot: Boolean) {
	if (tasks.findByName("prepareRelease") != null) return
	registerRenderDocsTask()
	val config = getReactorConfig()
	val gatesKey = if (isRoot) ReactorConfig.KEY_RELEASE_PREPARE_ROOT_TASKS else ReactorConfig.KEY_RELEASE_PREPARE_TASKS
	val gatesDeclared = config.hasKey(gatesKey)
	val gateTasks = if (gatesDeclared) config.csvList(gatesKey) else emptyList()
	val resolvedTargetJdk: Int? = if (isRoot) {
		val raw = prop("targetJdk")
			?: config[ReactorConfig.KEY_TARGET_JDK]
			?: extensions.findByType(VersionCatalogsExtension::class.java)?.find(ReactorConfig.CATALOG_LIBS)?.orElse(null)?.findVersion("java")?.orElse(null)?.requiredVersion.trimmedOrNull()
		raw?.let { value ->
			val parsed = value.toIntOrNull() ?: fail("Invalid target JDK '$value' from -PtargetJdk / ${ReactorConfig.KEY_TARGET_JDK} / libs.versions.java; expected a positive integer.")
			if (parsed < 1) fail("Target JDK $parsed must be a positive integer.")
			parsed
		}
	} else targetJdk()
	val viewKindVal = reactorViewKind().id

	val prepareTask = tasks.register("prepareRelease", PrepareReleaseTask::class.java) {
		group = "release"
		description = "Validates configured release gates, increments semantic version, and creates the release Git tag."
		projectRootDir.set(project.projectDir)
		moduleName.set(project.name)
		resolvedTargetJdk?.let { targetJdkValue.set(it) }
		config.configuredReleaseTagFormat()?.let { tagFormat.set(it) }
		config[ReactorConfig.KEY_VERSION_INITIAL]?.let { initialVersion.set(it) }
		configuredTasks.set(gateTasks)
		viewKindId.set(viewKindVal)
		doFirst {
			config.binaryDeps?.let { fail("Refusing to run prepareRelease while ${ReactorConfig.KEY_DEPS_BINARY}='$it' is active. Clear ${ReactorConfig.KEY_DEPS_BINARY} first.") }
		}
	}

	val projectPath = project.path
	val prepareTaskPath = if (projectPath == ":") ":prepareRelease" else "$projectPath:prepareRelease"
	afterEvaluate {
		gateTasks.filter { tasks.findByName(it) != null }.forEach { gateName -> prepareTask.configure { dependsOn(gateName) } }
	}
	gradle.taskGraph.whenReady {
		if (allTasks.any { it.path == prepareTaskPath }) {
			if (!gatesDeclared) failMissingSetting(gatesKey, "prepareRelease on '$projectPath'", "$gatesKey=render-docs,test,javadoc, or '$gatesKey=' to run no pre-release tasks")
			validateAndWireGateTasks("prepareRelease on '$projectPath'", gatesKey, gateTasks)
		}
	}
}
