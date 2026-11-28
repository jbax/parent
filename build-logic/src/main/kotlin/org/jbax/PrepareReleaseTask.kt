package org.jbax

import org.gradle.api.*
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
		val kind = ReactorViewKind.parseOrNull(viewKindId.get())
		if (kind == ReactorViewKind.SHARED || kind == ReactorViewKind.RELEASE_TAG) {
			throw GradleException(
				"Refusing to prepare release from ${kind.id} view; run prepareRelease in a worktree clone, reactor, or standalone repository."
			)
		}
		val major = bumpMajor.getOrElse(false)
		val minor = bumpMinor.getOrElse(false)
		val patch = bumpPatch.getOrElse(false)
		val explicit = explicitVersion.orNull?.trim()?.takeIf { it.isNotEmpty() }
		val selectedBumps = listOf(major, minor, patch).count { it }
		if (selectedBumps > 1) {
			throw GradleException("Specify at most one of --major, --minor, or --patch.")
		}
		if (explicit != null && selectedBumps > 0) {
			throw GradleException("Cannot combine --release-version with --major, --minor, or --patch.")
		}

		val format = tagFormat.orNull?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException(
				"Missing required setting '$KEY_TAG_FORMAT'. " +
					"Configure it in gradle/reactor.properties (e.g. $KEY_TAG_FORMAT=v{version} or {module}_jdk{jdk}.{version}) or pass -P$KEY_TAG_FORMAT=..."
			)

		val dir = projectRootDir.get().asFile.canonicalFile
		val git = GitRepo(dir)
		if (!git.isGitRepo()) {
			throw GradleException("prepareRelease requires a Git repository at ${dir.absolutePath}")
		}
		git.inProgressOperation()?.let { op ->
			throw GradleException("Refusing to prepare release in ${dir.name}: Git operation '$op' is in progress.")
		}
		if (!git.isClean()) {
			val dirty = git.runOrNull("status", "--short").orEmpty()
			throw GradleException("Refusing to prepare release in ${dir.name}: working tree is not clean.\n$dirty")
		}

		val jdk = targetJdkValue.orNull
		val prefix = resolveTagPrefix(format, moduleName.get(), jdk)
		val suffix = resolveTagSuffix(format, moduleName.get(), jdk)
		val existingTags = git.listTagsMatching("${prefix}*${suffix}")
		val latestVersion = existingTags
			.map { it.removePrefix(prefix).removeSuffix(suffix) }
			.mapNotNull { parseSemVer(it) }
			.maxOrNull()

		val rawInitial = initialVersion.orNull?.trim()
		val nextVersion = if (explicit != null) {
			if (parseSemVer(explicit) == null) {
				throw GradleException("Invalid --release-version '$explicit': expected numeric semantic version like 1.2.3")
			}
			explicit
		} else {
			computeNextVersion(latestVersion, rawInitial, major, minor, patch)
		}

		val tagName = formatTag(format, moduleName.get(), jdk, nextVersion)
		if (git.tagExists(tagName)) {
			throw GradleException("Release tag '$tagName' already exists in ${dir.name}.")
		}

		val tasksRun = configuredTasks.get()
		if (dryRun.getOrElse(false)) {
			logger.lifecycle("prepareRelease [DRY-RUN]: module={} latest={} next={} tag={} gates={}", moduleName.get(), latestVersion?.format() ?: "<none>", nextVersion, tagName, tasksRun.joinToString(", "))
			return
		}

		git.run("tag", "-a", tagName, "-m", "Release $tagName")
		val sha = git.shortSha() ?: ReactorConfig.HEAD
		logger.lifecycle("Created release tag '{}' at {} (version={}, gates={})", tagName, sha, nextVersion, tasksRun.joinToString(", "))

		if (pushTag.getOrElse(false)) {
			git.run("push", "origin", tagName)
			logger.lifecycle("Pushed release tag '{}' to origin", tagName)
		}
	}

	internal data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
		override fun compareTo(other: SemVer): Int {
			val byMajor = major.compareTo(other.major)
			if (byMajor != 0) return byMajor
			val byMinor = minor.compareTo(other.minor)
			if (byMinor != 0) return byMinor
			return patch.compareTo(other.patch)
		}

		fun format(): String = "$major.$minor.$patch"
	}

	companion object {
		const val KEY_TAG_FORMAT = "reactor.release.tag.format"
		const val KEY_PREPARE_TASKS = "reactor.release.prepare.tasks"
		const val KEY_PREPARE_ROOT_TASKS = "reactor.release.prepare.tasks.root"
		private val SEMVER_REGEX = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:\\.\\d+)?$")

		private fun resolveJdkToken(format: String, jdk: Int?): String {
			if (!format.contains("{jdk}")) return ""
			return jdk?.toString() ?: throw GradleException(
				"Tag format '$format' ($KEY_TAG_FORMAT) uses {jdk}, but no target JDK is configured. " +
					"Set ${ReactorConfig.KEY_TARGET_JDK} in gradle/reactor.properties, libs.versions.java in gradle/libs.versions.toml, or pass -PtargetJdk=<N>."
			)
		}

		/// Resolves the literal prefix before `{version}` in `format` after substituting `{module}` and `{jdk}`.
		fun resolveTagPrefix(format: String, module: String, jdk: Int?): String {
			val idx = format.indexOf("{version}")
			if (idx < 0) throw GradleException("Invalid $KEY_TAG_FORMAT '$format': must contain {version}")
			val jdkStr = resolveJdkToken(format, jdk)
			return format.substring(0, idx)
				.replace("{module}", module)
				.replace("{jdk}", jdkStr)
		}

		/// Resolves the literal suffix after `{version}` in `format` after substituting `{module}` and `{jdk}`.
		fun resolveTagSuffix(format: String, module: String, jdk: Int?): String {
			val idx = format.indexOf("{version}")
			if (idx < 0) throw GradleException("Invalid $KEY_TAG_FORMAT '$format': must contain {version}")
			val jdkStr = resolveJdkToken(format, jdk)
			return format.substring(idx + "{version}".length)
				.replace("{module}", module)
				.replace("{jdk}", jdkStr)
		}

		/// Renders a full release tag name from `format` using `module`, `jdk`, and `version`.
		fun formatTag(format: String, module: String, jdk: Int?, version: String): String {
			if (!format.contains("{version}")) throw GradleException("Invalid $KEY_TAG_FORMAT '$format': must contain {version}")
			val jdkStr = resolveJdkToken(format, jdk)
			return format
				.replace("{module}", module)
				.replace("{jdk}", jdkStr)
				.replace("{version}", version)
		}

		internal fun parseSemVer(raw: String): SemVer? {
			val match = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
			val major = match.groupValues[1].toIntOrNull() ?: return null
			val minor = match.groupValues[2].toIntOrNull() ?: return null
			val patch = match.groupValues[3].toIntOrNull() ?: return null
			return SemVer(major, minor, patch)
		}

		internal fun computeNextVersion(latest: SemVer?, initialRaw: String?, major: Boolean, minor: Boolean, patch: Boolean): String {
			val base = if (latest != null) {
				latest
			} else {
				val raw = initialRaw?.takeIf { it.isNotEmpty() }
					?: throw GradleException(
						"Missing required setting '${ReactorConfig.KEY_VERSION_INITIAL}': no matching release tags exist yet. " +
							"Set ${ReactorConfig.KEY_VERSION_INITIAL}=<X.Y.Z> in gradle/reactor.properties (e.g. 1.0.0) or pass --release-version=<X.Y.Z>."
					)
				parseSemVer(raw) ?: throw GradleException(
					"Invalid '${ReactorConfig.KEY_VERSION_INITIAL}' value '$raw' in gradle/reactor.properties: expected semantic version like 1.0.0."
				)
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
