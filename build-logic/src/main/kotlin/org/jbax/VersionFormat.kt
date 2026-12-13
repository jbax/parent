package org.jbax

import org.gradle.api.*
import org.gradle.jvm.tasks.*
import java.io.*
import java.time.*
import java.time.format.*

private val BUILD_NUMBER_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.systemDefault())

/// Semantic version (`major.minor.patch`) with numeric ordering.
internal data class SemVer(val major: Int, val minor: Int, val patch: Int) : Comparable<SemVer> {
	override fun compareTo(other: SemVer): Int = compareValuesBy(this, other, SemVer::major, SemVer::minor, SemVer::patch)
	fun format(): String = "$major.$minor.$patch"
}

/// Renders configurable version/tag templates and compares/parses semantic versions.
object VersionFormat {
	private val tokenPattern = Regex("\\{([A-Za-z][A-Za-z0-9_]*)(?::([^}]+))?}")
	private val invalidSegmentChars = Regex("[^A-Za-z0-9._-]+")
	private val semVerRegex = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)(?:\\.\\d+)?$")

	fun render(template: String, values: Map<String, () -> String>, now: LocalDateTime = LocalDateTime.now()): String {
		if (template.isBlank()) fail("Version format template must not be blank.")
		val cache = HashMap<String, String>()
		val rendered = tokenPattern.replace(template) { match ->
			val name = match.groupValues[1]
			val arg = match.groupValues[2]
			if (name == "date") {
				val pattern = arg.ifEmpty { "yyyy.MM.dd" }
				try { now.format(DateTimeFormatter.ofPattern(pattern)) }
				catch (e: IllegalArgumentException) { throw GradleException("Invalid date pattern '$pattern' in version format '$template': ${e.message}", e) }
			} else {
				if (arg.isNotEmpty()) fail("Version format token '{$name}' does not accept a pattern argument in '$template'.")
				val supplier = values[name] ?: fail("Unknown version format token '{$name}' in '$template'. Supported tokens: ${values.keys.plus("date").sorted().joinToString(", ") { "{$it}" }}.")
				cache.getOrPut(name) { supplier() }
			}
		}
		if ('{' in rendered || '}' in rendered) fail("Unmatched or malformed brace in version format '$template' (rendered '$rendered').")
		return rendered
	}

	fun sanitizeSegment(raw: String): String = raw.trim().replace(invalidSegmentChars, "-").trim('-', '.').ifEmpty { "unknown" }

	/// Splits `format` around `{version}` after substituting `{module}` and `{jdk}`.
	fun splitTagFormat(format: String, module: String, jdk: Int?): Pair<String, String> {
		val idx = format.indexOf("{version}")
		if (idx < 0) fail("Invalid ${ReactorConfig.KEY_RELEASE_TAG_FORMAT} '$format': must contain {version}")
		val jdkStr = if ("{jdk}" !in format) "" else jdk?.toString() ?: fail("Tag format '$format' (${ReactorConfig.KEY_RELEASE_TAG_FORMAT}) uses {jdk}, but no target JDK is configured. Set ${ReactorConfig.KEY_TARGET_JDK} in gradle/reactor.properties, libs.versions.java in gradle/libs.versions.toml, or pass -PtargetJdk=<N>.")
		return format.substring(0, idx).replace("{module}", module).replace("{jdk}", jdkStr) to
			format.substring(idx + "{version}".length).replace("{module}", module).replace("{jdk}", jdkStr)
	}

	fun resolveTagPrefix(format: String, module: String, jdk: Int?): String = splitTagFormat(format, module, jdk).first
	fun resolveTagSuffix(format: String, module: String, jdk: Int?): String = splitTagFormat(format, module, jdk).second

	fun formatTag(format: String, module: String, jdk: Int?, version: String): String {
		val (prefix, suffix) = splitTagFormat(format, module, jdk)
		return "$prefix$version$suffix"
	}

	internal fun parseSemVer(raw: String): SemVer? {
		val match = semVerRegex.matchEntire(raw.trim()) ?: return null
		return SemVer(match.groupValues[1].toIntOrNull() ?: return null, match.groupValues[2].toIntOrNull() ?: return null, match.groupValues[3].toIntOrNull() ?: return null)
	}
}

/// Numeric-aware version comparator where release `1.0.5` sorts after qualified `1.0.5-2611271430`.
internal fun compareReactorVersions(a: String, b: String): Int {
	val (baseA, qualA) = a.split('-', limit = 2).let { it[0] to it.getOrNull(1) }
	val (baseB, qualB) = b.split('-', limit = 2).let { it[0] to it.getOrNull(1) }
	val partsA = baseA.split('.')
	val partsB = baseB.split('.')
	for (i in 0 until maxOf(partsA.size, partsB.size)) {
		val pA = partsA.getOrNull(i) ?: "0"
		val pB = partsB.getOrNull(i) ?: "0"
		val nA = pA.toLongOrNull()
		val nB = pB.toLongOrNull()
		val cmp = if (nA != null && nB != null) nA.compareTo(nB) else pA.compareTo(pB)
		if (cmp != 0) return cmp
	}
	return when {
		qualA == null && qualB == null -> 0
		qualA == null -> 1
		qualB == null -> -1
		else -> qualA.compareTo(qualB)
	}
}

/// Resolves the version of `moduleName` at `moduleDir` using reactor config, `release` catalog, and Git metadata.
internal fun Project.resolveModuleVersionFor(
	moduleName: String,
	moduleDir: File,
	isOss: Boolean,
	revisionOverride: String? = null,
	versionFormatOverride: String? = null,
	log: Boolean = false
): String {
	val config = getReactorConfig()
	val revision = revisionOverride ?: versionStr(ReactorConfig.CATALOG_RELEASE, "revision")
	val initial = config.value(ReactorConfig.KEY_VERSION_INITIAL, "$revision.0")
	val qualifier = config.versionQualifier
	val tagBased = config.boolean(ReactorConfig.KEY_VERSION_TAG_BASED)
	val configuredTagFormat = configuredReleaseTagFormat()
	val git = gitRepo(moduleDir)
	val releaseInfo by lazy { git.releaseInfo(moduleName, targetJdk(), configuredTagFormat) }

	val baseTemplate = versionFormatOverride ?: if (isOss) {
		if (tagBased) {
			if (releaseInfo.exactTag != null) config.value(ReactorConfig.KEY_VERSION_FORMAT_TAG, "{tag}")
			else config.value(ReactorConfig.KEY_VERSION_FORMAT_UNTAGGED, "{tag}.{distance}")
		} else config.value(ReactorConfig.KEY_VERSION_FORMAT_REVISION, "{revision}.{distance}")
	} else {
		val raw = versionStr(ReactorConfig.CATALOG_RELEASE, "internal-release")
		if (raw == "AUTO") config.value(ReactorConfig.KEY_VERSION_FORMAT_INTERNAL, "{date:yyyy.MM.dd}") else raw
	}

	val tokens = linkedMapOf<String, () -> String>(
		"revision" to { revision },
		"initial" to { initial },
		"jdk" to { targetJdk().toString() },
		"module" to { moduleName },
		"qualifier" to { qualifier },
		"tag" to { (releaseInfo.exactTag ?: releaseInfo.nearestTag)?.let { GitRepo.versionFromTag(it, moduleName, targetJdk(), configuredTagFormat) } ?: initial },
		"distance" to {
			if (tagBased) {
				val info = releaseInfo
				when {
					info.exactTag != null -> 0
					info.nearestTag != null -> info.commitsSinceNearestTag
					else -> info.totalCommits
				}.toString()
			} else git.commitDistance()
		},
		"commits" to { git.totalCommits() },
		"sha" to { git.shortSha() ?: "unknown" },
		"branch" to { VersionFormat.sanitizeSegment(git.branch() ?: "detached") }
	)

	val baseVersion = VersionFormat.render(baseTemplate, tokens)
	val effectiveQualifier = if (reactorViewKind() == ReactorViewKind.WORKTREE && releaseInfo.exactTag != null) "" else qualifier
	val resolved = if (effectiveQualifier.isBlank()) baseVersion
	else VersionFormat.render(config.value(ReactorConfig.KEY_VERSION_FORMAT_QUALIFIED, "{base}-{qualifier}"), tokens + ("base" to { baseVersion }) + ("qualifier" to { effectiveQualifier }))
	if (log) {
		val channel = when {
			!isOss -> "internal"
			isBackportBuild() -> "backport-jdk${targetJdk()}"
			else -> "latest-jdk${targetJdk()}"
		}
		println("$moduleName (v$resolved) -> ${if (isOss) "Open-Source" else "Internal"} $channel")
	}
	return resolved
}

/// Computes and prints the resolved module version from Git tags/commits and configured format templates.
internal fun Project.resolveModuleVersion(): String =
	resolveModuleVersionFor(name, projectDir, extraBoolean("isOss"), extraString("revision"), extraString("versionFormat"), log = true)

/// Computes module versions from Git metadata and stamps `Jar` manifest version/build attributes.
class VersioningConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		afterEvaluate { version = resolveModuleVersion() }
		tasks.withType(Jar::class.java).configureEach {
			val versionProvider = provider { version.toString() }
			doFirst {
				val built = Instant.now()
				manifest.attributes(mapOf(
					"Implementation-Version" to versionProvider.get(),
					"Build-Time" to built.toString(),
					"Build-Number" to BUILD_NUMBER_FORMAT.format(built)
				))
			}
		}
	}
}
