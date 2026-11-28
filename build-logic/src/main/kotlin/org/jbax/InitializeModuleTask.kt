package org.jbax

import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.view.*
import java.io.*

/// Scaffolds a new reactor module from the canonical templates.
abstract class InitializeModuleTask : DefaultTask() {
	@get:Input @get:Optional abstract val mode: Property<String>
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val target: Property<String>
	@get:Internal abstract val rootDir: DirectoryProperty
	@get:Internal abstract val modulesDir: DirectoryProperty
	@get:Input abstract val basePackage: Property<String>
	@get:Input @get:Optional abstract val testFramework: Property<String>

	@Option(option = "mode", description = "INTERNAL or OSS.")
	fun setModeOption(value: String) { mode.set(value) }
	@Option(option = "module", description = "Module directory name.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "target", description = "Target directory; defaults to the reactor modules dir/<module>.")
	fun setTargetOption(value: String) { target.set(value) }

	@TaskAction
	fun initialize() {
		val moduleName = module.orNull?.trim()?.takeIf { it.isNotEmpty() }
			?: throw GradleException("Usage: ./gradlew initializeModule --mode=INTERNAL|OSS --module=<name> [--target=<dir>]")
		ViewSupport.validateSlug(moduleName)
		val normalizedMode = mode.orNull?.trim()?.uppercase()
			?: throw GradleException("initializeModule needs --mode=INTERNAL or --mode=OSS")
		if (normalizedMode != "INTERNAL" && normalizedMode != "OSS") {
			throw GradleException("Invalid mode '$normalizedMode'; use INTERNAL or OSS")
		}
		val root = rootDir.get().asFile
		val defaultModulesDir = modulesDir.orNull?.asFile ?: root.parentFile
		val targetDir = target.orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { resolvePath(root, it) } ?: File(defaultModulesDir, moduleName)
		if (File(targetDir, ReactorConfig.FILE_BUILD).exists() || File(targetDir, "src").exists()) {
			throw GradleException("Refusing to overwrite existing module scaffolding: ${targetDir.absolutePath}")
		}
		val basePkg = basePackage.get()
		val packageName = packageName(moduleName, basePkg)
		val framework = TestFramework.parse(testFramework.orNull ?: TestFramework.TESTNG.id)
		val templatePrefix = if (normalizedMode == "OSS") "oss" else "internal"
		write(targetDir, ReactorConfig.FILE_BUILD, resource("$templatePrefix-${ReactorConfig.FILE_BUILD}", moduleName, packageName, basePkg))
		write(targetDir, ReactorConfig.FILE_SETTINGS, resource(ReactorConfig.FILE_SETTINGS, moduleName, packageName, basePkg))
		write(targetDir, ReactorConfig.FILE_MODULE_INFO, resource("module-info.java", moduleName, packageName, basePkg))
		val packagePath = packageName.replace('.', '/')
		write(targetDir, "src/main/java/$packagePath/.gitkeep", "")
		write(targetDir, "src/main/resources/.gitkeep", "")
		write(targetDir, "${ReactorConfig.DIR_TEST_JAVA}/$packagePath/.gitkeep", "")
		if (framework == TestFramework.TESTNG) write(targetDir, ReactorConfig.FILE_DEFAULT_TESTNG_SUITE, resource("testng.xml", moduleName, packageName, basePkg))
		write(targetDir, ".gitignore", resource("gitignore", moduleName, packageName, basePkg))
		logger.lifecycle("initialized {} module {} at {}", normalizedMode, moduleName, targetDir.absolutePath)
	}

	private fun packageName(moduleName: String, basePackage: String): String {
		val base = moduleName.removeSuffix("-api")
		val suffix = if (moduleName.endsWith("-api")) ".api" else ""
		return "$basePackage.${base.replace('-', '.')}$suffix"
	}

	private fun resource(name: String, moduleName: String, packageName: String, basePkg: String): String {
		val text = javaClass.getResourceAsStream("/org/jbax/scaffold/$name")?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
			?: throw GradleException("Missing scaffold template: $name")
		return text.replace("%%NAME%%", moduleName).replace("%%PKG%%", packageName).replace("%%BASE_PKG%%", basePkg)
	}

	private fun write(root: File, relative: String, text: String) {
		val file = File(root, relative)
		file.parentFile.mkdirs()
		file.writeText(text)
	}
}
