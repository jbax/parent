package org.jbax

import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*
import java.nio.file.*

/// Copies an `isOss = true` module into a fresh directory stripped of `src/test`, `.git`,
/// build output, IDE metadata, and secret files.
/// Runs `render-docs --check` before copying when `reactor.export.check-docs=true`.
abstract class PublicExportTask : DefaultTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val output: Property<String>
	@get:Internal abstract val rootDir: DirectoryProperty
	@get:Internal abstract val reactorModules: ConfigurableFileCollection
	@get:Internal abstract val reactorRootDir: DirectoryProperty
	@get:Input @get:Optional abstract val checkDocs: Property<Boolean>
	@get:Input @get:Optional abstract val ignoredDirs: SetProperty<String>
	@get:Input @get:Optional abstract val templatesRelativeDir: Property<String>
	@get:Input @get:Optional abstract val outputRelativeDir: Property<String>
	@get:Input @get:Optional abstract val moduleVersions: MapProperty<String, String>
	@get:Input @get:Optional abstract val propertiesMap: MapProperty<String, String>
	@get:Input @get:Optional abstract val linkMode: Property<String>
	@get:Input @get:Optional abstract val scmBaseUrl: Property<String>
	@get:Input @get:Optional abstract val scmBranch: Property<String>

	@Option(option = "module", description = "Module directory name.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "output", description = "New output directory.")
	fun setOutputOption(value: String) { output.set(value) }

	/// Validates OSS eligibility and optional documentation freshness, then copies public files to `output`.
	@TaskAction
	fun export() {
		val name = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException("Usage: ./gradlew publicExport --module=<name> --output=<dir>")
		val root = rootDir.get().asFile
		val target = output.orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { resolvePath(root, it) }
			?: throw GradleException("publicExport needs --output=<dir>")
		val source = reactorModules.files.firstOrNull { it.name == name }
			?: throw GradleException("Module '$name' is not a reactor module")
		val stripped = source.strippedBuildSource()
		if (stripped == null || !Regex("isOss\"?]?\\s*=\\s*true\\b").containsMatchIn(stripped)) {
			throw GradleException("Module '$name' is not marked isOss=true")
		}
		if (target.exists()) throw GradleException("Output already exists: ${target.absolutePath}")

		if (checkDocs.getOrElse(false)) {
			val reactorRoot = reactorRootDir.orNull?.asFile?.canonicalFile
				?: throw GradleException("publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true) requires reactorRootDir to be configured.")
			val templatesRel = templatesRelativeDir.orNull?.trim()?.takeIf { it.isNotEmpty() }
				?: throw GradleException("publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true) requires 'reactor.docs.templates.dir' to be configured.")
			val outputRel = outputRelativeDir.orNull?.trim()?.takeIf { it.isNotEmpty() }
				?: throw GradleException("publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true) requires 'reactor.docs.output.dir' to be configured.")
			val ignored = ignoredDirs.orNull
				?: throw GradleException("publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true) requires ignoredDirs to be configured.")
			val version = moduleVersions.orNull?.get(name)
				?: throw GradleException("publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true) could not resolve evaluated version for module '$name'.")
			RenderDocsTask.renderAndVerify(
				projDir = source.canonicalFile,
				reactorRoot = reactorRoot,
				buildRoot = root.canonicalFile,
				ignored = ignored,
				templatesRel = templatesRel,
				outputRel = outputRel,
				version = version,
				props = propertiesMap.orNull ?: emptyMap(),
				linkModeVal = linkMode.orNull,
				scmBaseVal = scmBaseUrl.orNull,
				scmBranchVal = scmBranch.orNull,
				checkOnlyMode = true,
				logger = logger
			)
		}

		Files.createDirectories(target.toPath())
		val skippedDirs = ReactorConfig.GENERATED_DIRS + setOf(ReactorConfig.DIR_GIT, "out")
		source.walkTopDown()
			.onEnter { dir -> dir == source || (dir.name !in skippedDirs && !(dir.name == "test" && dir.parentFile == File(source, "src"))) }
			.forEach { file ->
				if (file == source ||
					file.name == ".env" ||
					file.name == ReactorConfig.NOISE_FILE_DS_STORE ||
					file.name.endsWith(".log") ||
					file.name.endsWith(".local.properties") ||
					file.name.endsWith(".secrets.properties")
				) return@forEach
				val destination = target.toPath().resolve(source.toPath().relativize(file.toPath()))
				if (file.isDirectory) Files.createDirectories(destination) else {
					Files.createDirectories(destination.parent)
					Files.copy(file.toPath(), destination, StandardCopyOption.REPLACE_EXISTING)
				}
			}
		logger.lifecycle("public export: {} -> {}", source.absolutePath, target.absolutePath)
	}
}
