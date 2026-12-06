package org.jbax

import org.gradle.api.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*
import java.nio.file.*

/// Creates a plain (non-branching) reactor view pointing at the real reactor modules.
abstract class CreateViewTask : ViewTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val viewName: Property<String>
	@get:Input @get:Optional abstract val jvmArgs: Property<String>
	@get:Input @get:Optional abstract val dependents: Property<Boolean>
	@get:Input @get:Optional abstract val profile: Property<String>
	@get:Input @get:Optional abstract val lockProfile: Property<Boolean>

	@Option(option = "module", description = "Target reactor module (required).")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "view-name", description = "View directory name; defaults to the module name.")
	fun setViewNameOption(value: String) { viewName.set(value) }
	@Option(option = "jvm-args", description = "Gradle daemon JVM args for the view.")
	fun setJvmArgsOption(value: String) { jvmArgs.set(value) }
	@Option(option = "dependents", description = "Include modules that depend on the target.")
	fun setDependentsOption(value: Boolean) { dependents.set(value) }
	@Option(option = "profile", description = "Optional default reactor profile for this view (written as reactor.profile in gradle.view.properties).")
	fun setProfileOption(value: String) { profile.set(value) }
	@Option(option = "lock-profile", description = "Lock the view's default profile against CLI overrides and direct test bypasses (reactor.profile.lock=true).")
	fun setLockProfileOption(value: Boolean) { lockProfile.set(value) }

	@TaskAction
	fun createView() {
		val moduleName = module.orNull?.trim().orEmpty()
		val activeView = taskConfig.value(ReactorConfig.KEY_VIEW, "").trim()
		val discoveredModules = reactorModules(taskRootDir, taskModulesRoot, taskConfig.ignoredDirs())
		val availableModules = if (activeView.isNotBlank()) taskSubprojectNames else discoveredModules.map { it.name }.sorted()
		if (moduleName.isEmpty()) {
			throw GradleException("Usage: ./gradlew createView --module=<name> [--view-name=<slug>] [--dependents] [--profile=<name>] [--lock-profile]\nAvailable modules: ${availableModules.joinToString(", ")}")
		}
		ViewSupport.validateSlug(moduleName)

		val parentDir = taskRootDir
		val reactorRoot = taskModulesRoot
		val targetModule = File(reactorRoot, moduleName)
		if (!File(targetModule, ReactorConfig.FILE_BUILD).isFile && !targetModule.isNestedBuild()) {
			throw GradleException("'$moduleName' is not a reactor module.\nAvailable modules: ${availableModules.joinToString(", ")}")
		}

		val name = viewName.orNull?.trim().takeUnless { it.isNullOrEmpty() } ?: moduleName
		ViewSupport.validateSlug(name)

		val viewsDir = resolvedViewsRoot()
		val viewDir = File(viewsDir, name)
		if (Files.isSymbolicLink(viewDir.toPath())) {
			throw GradleException("Refusing to replace symlinked view directory: ${viewDir.absolutePath}")
		}
		val existingProps = readPropertiesFile(File(viewDir, ReactorConfig.FILE_VIEW_PROPS))
		val existingKind = ReactorViewKind.parseOrNull(existingProps[ReactorConfig.KEY_VIEW_KIND])
		if (existingKind == ReactorViewKind.WORKTREE || existingKind == ReactorViewKind.RELEASE_TAG ||
			!existingProps[ReactorConfig.KEY_VERSION_QUALIFIER].isNullOrEmpty() ||
			!existingProps[ReactorConfig.KEY_VIEW_BRANCH].isNullOrEmpty()
		) {
			throw GradleException("Refusing to overwrite ${viewDir.absolutePath}: it is a ${existingKind?.id ?: "qualified"} view/clone, not a shared plain view.")
		}
		val preservedProps = readPreservedViewProperties(viewDir)
		val profileSelection = resolveViewProfileSettings(
			rootDir = taskRootDir,
			configValues = taskConfig.allValues(),
			explicitProfileRaw = profile.orNull,
			explicitLock = lockProfile.orNull,
			inheritedProps = preservedProps
		)

		val isDependents = dependents.getOrElse(false)
		val mode = if (isDependents) ReactorViewPlanner.MODE_DEPENDENTS else ReactorViewPlanner.MODE_DEPENDENCIES
		val plan = planReactorModules(discoveredModules, name, listOf(moduleName), mode)
		val parentJvmArgs = readPropertiesFile(File(parentDir, ReactorConfig.FILE_GRADLE_PROPS))["org.gradle.jvmargs"]?.trim().orEmpty()
		val heap = jvmArgs.orNull?.trim()?.takeIf { it.isNotEmpty() } ?: parentJvmArgs
		val hookDir = File(viewsDir, ReactorConfig.DIR_VIEW_REFRESH)
		val hookFile = File(hookDir, "$name.${ReactorConfig.FILE_SETTINGS}")

		val buildDirName = taskConfig.value(ReactorConfig.KEY_BUILD_DIR, ReactorConfig.DEFAULT_BUILD_DIR)
		File(viewDir, buildDirName).takeIf { it.isDirectory }?.let {
			it.deleteRecursively()
			File(viewDir, ".idea").deleteRecursively()
		}
		listOf("gradlew", "gradlew.bat", "gradle", ReactorConfig.DIR_BUILD_LOGIC, ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS)
			.forEach { File(viewDir, it).deleteRecursively() }
		if (!viewDir.mkdirs() && !viewDir.isDirectory) {
			throw GradleException("Cannot create view directory: ${viewDir.absolutePath}")
		}

		ViewSupport.copyBuildDefinition(parentDir, viewDir)
		if (!File(viewDir, "gradlew").isFile) throw GradleException("Failed to copy gradlew into ${viewDir.absolutePath}")
		writeViewProperties(viewDir, reactorRoot, moduleName, name, isDependents, preservedProps, profileSelection)
		writeGradleProperties(parentDir, viewDir, heap)
		writeSettings(parentDir, viewDir, name)
		writeRefreshHook(hookDir, hookFile, parentDir, viewDir, heap)
		writeManifest(viewDir, plan, reactorRoot, discoveredModules)
		File(viewDir, ".view-build.sha256").delete()

		logger.lifecycle("View ready for module: $moduleName")
		logger.lifecycle("Open this folder as a project in IntelliJ: ${viewDir.absolutePath}")
	}

	private fun writeGradleProperties(parentDir: File, viewDir: File, heap: String) {
		PropertiesFile.read(File(parentDir, ReactorConfig.FILE_GRADLE_PROPS))
			.removeIf { it.startsWith("reactor.") || it == "org.gradle.jvmargs" }
			.setIfNotBlank("org.gradle.jvmargs", heap)
			.save(File(viewDir, ReactorConfig.FILE_GRADLE_PROPS))
	}

	private fun readPreservedViewProperties(viewDir: File): Map<String, String> {
		val preservedKeys = setOf("reactor.view.nested", ReactorConfig.KEY_PROFILE, ReactorConfig.KEY_PROFILE_LOCK)
		fun isPreserved(key: String): Boolean = key.startsWith("reactor.test.private.") || key in preservedKeys
		val preserved = linkedMapOf<String, String>()
		readPropertiesFile(File(viewDir, ReactorConfig.FILE_GRADLE_PROPS)).filterKeys(::isPreserved).forEach { (k, v) -> preserved[k] = v }
		readPropertiesFile(File(viewDir, ReactorConfig.FILE_VIEW_PROPS)).filterKeys(::isPreserved).forEach { (k, v) -> preserved[k] = v }
		return preserved
	}

	/// View/clone identity is immutable state; the refresh hook never rewrites it.
	private fun writeViewProperties(
		viewDir: File,
		reactorRoot: File,
		moduleName: String,
		viewName: String,
		dependents: Boolean,
		preserved: Map<String, String>,
		profileSelection: ViewProfileSelection
	) {
		val props = linkedMapOf(
			ReactorConfig.KEY_NAME to "${taskConfig.value(ReactorConfig.KEY_NAME, "reactor").removeSuffix("-reactor")}-view-$viewName",
			ReactorConfig.KEY_VIEW to moduleName,
			ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.SHARED.id
		).apply {
			if (dependents) put(ReactorConfig.KEY_VIEW_DEPENDENTS, "true")
			put(ReactorConfig.KEY_MODULES_DIR, reactorRoot.absoluteFile.invariantSeparatorsPath)
			val extDirs = resolvedExtensionsDirs(taskRootDir, taskConfig)
			if (extDirs.isNotEmpty()) put(ReactorConfig.KEY_EXTENSIONS_DIR, extDirs.joinToString(",") { it.canonicalFile.invariantSeparatorsPath })
			putAll(preserved)
			if (profileSelection.profile != null) put(ReactorConfig.KEY_PROFILE, profileSelection.profile) else remove(ReactorConfig.KEY_PROFILE)
			if (profileSelection.locked) put(ReactorConfig.KEY_PROFILE_LOCK, "true") else remove(ReactorConfig.KEY_PROFILE_LOCK)
		}
		ViewSupport.writeProperties(viewDir, props)
	}

	private fun writeManifest(viewDir: File, plan: ReactorViewPlan, reactorRoot: File, discoveredModules: List<File>) {
		val moduleDirs = discoveredModules.associateBy { it.name }
		val privateParticipants = plan.modules.mapNotNull { moduleName ->
			val dir = moduleDirs[moduleName] ?: return@mapNotNull null
			privateTestDirectoryFor(taskRootDir, taskConfig, moduleName, dir, logger)?.takeIf { GitRepo(it).isGitRepo() }?.let { tests ->
				PlanParticipant(tests.name, ViewParticipant.KIND_PRIVATE_TESTS, tests.absolutePath, git = true, module = moduleName)
			}
		}
		val manifest = PlainViewManifest(
			view = plan.view, targets = plan.targets, mode = plan.mode,
			modulesDir = reactorRoot.absolutePath, modules = plan.modules,
			participants = plan.participants + privateParticipants,
			order = plan.order, cycles = plan.cycles, planHash = plan.planHash
		)
		File(viewDir, ReactorConfig.FILE_VIEW_MANIFEST).writeText(manifest.toJson())
	}

	/// Appends the refresh hook after the parent settings so it runs after the `plugins` block.
	private fun writeSettings(parentDir: File, viewDir: File, viewName: String) {
		val source = File(parentDir, ReactorConfig.FILE_SETTINGS).readText()
		val hook = """apply(from = "../${ReactorConfig.DIR_VIEW_REFRESH}/$viewName.${ReactorConfig.FILE_SETTINGS}")"""
		File(viewDir, ReactorConfig.FILE_SETTINGS).writeText("${source.trimEnd()}\n$hook\n")
	}

	private fun writeRefreshHook(hookDir: File, hookFile: File, parentDir: File, viewDir: File, heap: String) {
		val template = javaClass.getResourceAsStream("/org/jbax/view-refresh.settings.gradle.kts.template")
			?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
			?: throw GradleException("Missing view refresh template resource.")
		val content = template
			.replace("@@REAL_PARENT@@", escapeKotlinString(parentDir.absoluteFile.invariantSeparatorsPath))
			.replace("@@VIEW_DIR@@", escapeKotlinString(viewDir.absoluteFile.invariantSeparatorsPath))
			.replace("@@VIEW_JVMARGS@@", escapeKotlinString(heap))
		hookDir.mkdirs()
		hookFile.writeText(content)
	}

	private fun escapeKotlinString(value: String): String =
		value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
}
