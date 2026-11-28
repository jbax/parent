package org.jbax

import org.gradle.jvm.tasks.*
import java.time.*
import java.time.format.*

afterEvaluate {
	val isOss = project.extraBoolean("isOss")
	val revision = project.extraString("revision") ?: versionStr("release", "revision")
	val initial = reactorValue(ReactorConfig.KEY_VERSION_INITIAL, "$revision.0")
	val qualifier = reactorValue(ReactorConfig.KEY_VERSION_QUALIFIER, "")
	val tagBased = reactorValue(ReactorConfig.KEY_VERSION_TAG_BASED, "false").toBoolean()
	val configuredTagFormat = project.configuredReleaseTagFormat()
	val git = project.gitRepo()
	val releaseInfo by lazy { project.releaseInfo() }

	val baseTemplate = project.extraString("versionFormat") ?: if (isOss) {
		if (tagBased) {
			if (releaseInfo.exactTag != null) reactorValue("reactor.version.format.tag", "{tag}")
			else reactorValue("reactor.version.format.untagged", "{tag}.{distance}")
		} else {
			reactorValue("reactor.version.format.revision", "{revision}.{distance}")
		}
	} else {
		val raw = versionStr("release", "internal-release")
		if (raw == "AUTO") reactorValue("reactor.version.format.internal", "{date:yyyy.MM.dd}") else raw
	}

	val tokens = linkedMapOf<String, () -> String>(
		"revision" to { revision },
		"initial" to { initial },
		"jdk" to { targetJdk().toString() },
		"module" to { project.name },
		"qualifier" to { qualifier },
		"tag" to {
			val info = releaseInfo
			(info.exactTag ?: info.nearestTag)?.let { GitRepo.versionFromTag(it, project.name, targetJdk(), configuredTagFormat) } ?: initial
		},
		"distance" to {
			if (tagBased) {
				val info = releaseInfo
				when {
					info.exactTag != null -> 0
					info.nearestTag != null -> info.commitsSinceNearestTag
					else -> info.totalCommits
				}.toString()
			} else {
				git.commitDistance()
			}
		},
		"commits" to { git.totalCommits() },
		"sha" to { git.shortSha() ?: "unknown" },
		"branch" to { VersionFormat.sanitizeSegment(git.branch() ?: "detached") }
	)

	val baseVersion = VersionFormat.render(baseTemplate, tokens)
	val effectiveQualifier = if (project.reactorViewKind() == ReactorViewKind.WORKTREE && releaseInfo.exactTag != null) "" else qualifier
	version = if (effectiveQualifier.isBlank()) {
		baseVersion
	} else {
		VersionFormat.render(
			reactorValue("reactor.version.format.qualified", "{base}-{qualifier}"),
			tokens + ("base" to { baseVersion }) + ("qualifier" to { effectiveQualifier })
		)
	}

	val channel = when {
		!isOss -> "internal"
		isBackportBuild() -> "backport-jdk${targetJdk()}"
		else -> "latest-jdk${targetJdk()}"
	}
	println("${project.name} (v$version) -> ${if (isOss) "Open-Source" else "Internal"} $channel")

	tasks.withType<Jar>().configureEach {
		val projectVersion = version.toString()
		manifest { attributes("Implementation-Version" to projectVersion) }
		doFirst {
			val built = Instant.now()
			val number = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneId.systemDefault()).format(built)
			manifest.attributes("Implementation-Version" to projectVersion, "Build-Time" to built.toString(), "Build-Number" to number)
		}
	}
}
