package org.jbax.view

import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.*
import org.jbax.plan.*
import java.io.*
import java.nio.file.*

/// Creates a plain (non-branching) reactor view pointing at the real reactor modules.
abstract class CreateViewTask : ViewTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val all: Property<Boolean>
	@get:Input @get:Optional abstract val viewName: Property<String>
	@get:Input @get:Optional abstract val jvmArgs: Property<String>
	@get:Input @get:Optional abstract val dependents: Property<Boolean>
	@get:Input @get:Optional abstract val profile: Property<String>
	@get:Input @get:Optional abstract val lockProfile: Property<Boolean>

	@get:Internal private val taskSubprojectNames: List<String> = project.subprojects.map { it.name }.sorted()

	@Option(option = "module", description = "Target reactor module(s), comma-separated.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "all", description = "Include every discovered reactor module.")
	fun setAllOption(value: Boolean) { all.set(value) }
	@Option(option = "view-name", description = "View directory name; defaults to the module name or 'all'.")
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
		val discoveredModules = reactorModules(taskRootDir, taskModulesRoot, taskConfig.ignoredDirs())
		val availableModules = if (taskConfig.view != null) taskSubprojectNames else discoveredModules.names().sorted()
		val usageArgs = "--module=<name[,name]>|--all [--view-name=<slug>] [--dependents] [--profile=<name>] [--lock-profile]"
		val isAll = all.isTrue
		if (isAll && module.text != null) fail("Cannot combine --all with --module.")
		if (isAll && dependents.isTrue) fail("Cannot combine --all with --dependents.")

		val targetModules = if (isAll) {
			discoveredModules.names().sorted().ifEmpty { fail("No reactor modules discovered under ${taskModulesRoot.absolutePath}.") }
		} else {
			val parsed = parseCsvList(module.text.orEmpty()).map { it.removePrefix(":") }.distinct()
			if (parsed.isEmpty()) fail("${viewUsage("createView", usageArgs)}\nAvailable modules: ${availableModules.csv()}")
			parsed.forEach { mod ->
				validateSlug(mod)
				val targetModule = taskModulesRoot / mod
				if (!targetModule.buildFile.isFile && !targetModule.isNestedBuild()) fail("'$mod' is not a reactor module.\nAvailable modules: ${availableModules.csv()}")
			}
			parsed
		}

		val defaultName = if (isAll) "all" else targetModules.joinToString("-")
		val name = viewName.textOr(defaultName).also(::validateSlug)
		val viewsDir = resolvedViewsRoot()
		val viewDir = viewsDir / name
		if (Files.isSymbolicLink(viewDir.toPath())) fail("Refusing to replace symlinked view directory: ${viewDir.absolutePath}")
		val existingProps = readPropertiesFile(viewDir.viewPropsFile)
		val existingKind = ReactorViewKind.parseOrNull(existingProps[ReactorConfig.KEY_VIEW_KIND])
		if (existingKind == ReactorViewKind.WORKTREE || existingKind == ReactorViewKind.RELEASE_TAG || !existingProps[ReactorConfig.KEY_VERSION_QUALIFIER].isNullOrEmpty() || !existingProps[ReactorConfig.KEY_VIEW_BRANCH].isNullOrEmpty()) {
			fail("Refusing to overwrite ${viewDir.absolutePath}: it is a ${existingKind?.id ?: "qualified"} view/clone, not a shared plain view.")
		}
		val preservedProps = readPreservedViewProperties(viewDir)
		val profileSelection = resolveProfileOptions(profile, lockProfile, preservedProps)

		val isDependents = dependents.isTrue
		val plan = planReactorModules(discoveredModules, name, targetModules, if (isDependents) ReactorViewPlanner.MODE_DEPENDENTS else ReactorViewPlanner.MODE_DEPENDENCIES, reactorName = taskConfig.baseReactorName)
		val heap = jvmArgs.textOr(readPropertiesFile(taskRootDir.gradlePropsFile).trimmed("org.gradle.jvmargs").orEmpty())

		(viewDir / taskConfig.buildDir).ifDir()?.let { it.deleteRecursively(); (viewDir / ".idea").deleteRecursively() }
		listOf("gradlew", "gradlew.bat", "gradle", ReactorConfig.DIR_BUILD_LOGIC, ReactorConfig.FILE_BUILD, ReactorConfig.FILE_SETTINGS).forEach { (viewDir / it).deleteRecursively() }
		if (!viewDir.mkdirs() && !viewDir.isDirectory) fail("Cannot create view directory: ${viewDir.absolutePath}")

		copyBuildDefinition(taskRootDir, viewDir)
		if (!(viewDir / "gradlew").isFile) fail("Failed to copy gradlew into ${viewDir.absolutePath}")
		writeViewProperties(viewDir, targetModules.csv(","), name, isDependents, preservedProps, profileSelection)
		PropertiesFile.read(taskRootDir.gradlePropsFile).removeIf { it.startsWith("reactor.") || it == "org.gradle.jvmargs" }.setIfNotBlank("org.gradle.jvmargs", heap).save(viewDir.gradlePropsFile)
		viewDir.settingsFile.writeUtf8("${taskRootDir.settingsFile.readUtf8().trimEnd()}\napply(from = \"../${ReactorConfig.DIR_VIEW_REFRESH}/$name.${ReactorConfig.FILE_SETTINGS}\")\n")
		writeRefreshHook(viewsDir.refreshHookFile(name), viewDir, heap)
		writeManifest(viewDir, plan, discoveredModules)
		(viewDir / ".view-build.sha256").delete()

		val targetSummary = when {
			isAll -> "all ${targetModules.size} modules"
			targetModules.size == 1 -> "module: ${targetModules.single()}"
			else -> "modules: ${targetModules.csv()}"
		}
		logger.lifecycle("View ready for $targetSummary")
		logger.lifecycle("Open this folder as a project in IntelliJ: ${viewDir.absolutePath}")
	}

	private fun readPreservedViewProperties(viewDir: File): Map<String, String> {
		val preservedKeys = setOf("reactor.view.nested", ReactorConfig.KEY_PROFILE, ReactorConfig.KEY_PROFILE_LOCK)
		fun isPreserved(key: String): Boolean = key.startsWith("reactor.test.private.") || key in preservedKeys
		return linkedMapOf<String, String>().apply {
			putAll(readPropertiesFile(viewDir.gradlePropsFile).filterKeys(::isPreserved))
			putAll(readPropertiesFile(viewDir.viewPropsFile).filterKeys(::isPreserved))
		}
	}

	/// View/clone identity is immutable state; the refresh hook never rewrites it.
	private fun writeViewProperties(viewDir: File, moduleName: String, viewName: String, dependents: Boolean, preserved: Map<String, String>, profileSelection: ViewProfileSelection) {
		val props = linkedMapOf(
			ReactorConfig.KEY_NAME to "${taskConfig.value(ReactorConfig.KEY_NAME, "reactor").removeSuffix("-reactor")}-view-$viewName",
			ReactorConfig.KEY_VIEW to moduleName,
			ReactorConfig.KEY_VIEW_KIND to ReactorViewKind.SHARED.id,
			ReactorConfig.KEY_MODULES_DIR to taskModulesRoot.absoluteFile.unixPath
		).apply {
			if (dependents) put(ReactorConfig.KEY_VIEW_DEPENDENTS, "true")
			val extDirs = extensionDirectories(taskRootDir, taskConfig.allValues())
			if (extDirs.isNotEmpty()) put(ReactorConfig.KEY_EXTENSIONS_DIR, extDirs.map { it.canonicalFile.unixPath }.csv(","))
			taskConfig[ReactorConfig.KEY_CATALOG_FILE]?.let { put(ReactorConfig.KEY_CATALOG_FILE, resolvePath(taskRootDir, it).canonicalFile.unixPath) }
			putAll(preserved)
			if (profileSelection.profile != null) put(ReactorConfig.KEY_PROFILE, profileSelection.profile) else remove(ReactorConfig.KEY_PROFILE)
			if (profileSelection.locked) put(ReactorConfig.KEY_PROFILE_LOCK, "true") else remove(ReactorConfig.KEY_PROFILE_LOCK)
		}
		writeProperties(viewDir, props)
	}

	private fun writeManifest(viewDir: File, plan: ReactorViewPlan, discoveredModules: List<File>) {
		val moduleDirs = discoveredModules.associateBy { it.name }.filterKeys { it in plan.modules }
		val privateParticipants = discoverPrivateTestRepos(taskRootDir, taskConfig, moduleDirs, logger).map { (moduleName, tests) ->
			PlanParticipant(tests.name, ViewParticipant.KIND_PRIVATE_TESTS, tests.absolutePath, git = true, module = moduleName)
		}
		writeFileAtomically(viewDir.viewManifestFile, PlainViewManifest(plan.view, plan.targets, plan.mode, taskModulesRoot.absolutePath, plan.modules, plan.participants + privateParticipants, plan.order, plan.cycles, plan.planHash).toJson())
	}

	private fun writeRefreshHook(hookFile: File, viewDir: File, heap: String) {
		val template = readClasspathResourceText(javaClass, "/org/jbax/view-refresh.settings.gradle.kts.template", "Missing view refresh template resource.")
		hookFile.writeUtf8(template.replace("@@REAL_PARENT@@", escapeKotlinString(taskRootDir.absoluteFile.unixPath)).replace("@@VIEW_DIR@@", escapeKotlinString(viewDir.absoluteFile.unixPath)).replace("@@VIEW_JVMARGS@@", escapeKotlinString(heap)))
	}

	private fun escapeKotlinString(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
}
