package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.gradle.process.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*
import java.time.*
import java.time.format.*

private val MANIFEST_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")

/// Registers root reactor inspection, health, manifest, planning, and nested-build tasks.
internal fun Project.registerReactorRootTasks() {
	registerCheckReactorHealthTask()
	registerAuditBuildSystemTask()
	registerGenerateManifestTask()

	if (path != ":") return

	val hasBuildLogic = rootDir.buildLogicDir.isDirectory
	if (hasBuildLogic && reactorViewKind() == ReactorViewKind.REACTOR) {
		tasks.register("createView", CreateViewTask::class.java) {
			group = "build"
			description = "Creates a focused or full-reactor view from reactor modules."
			bindViewBaseConventions(this)
			module.convention(providers.gradleProperty("viewModule"))
			all.convention(gradleBoolProperty("viewAll"))
			viewName.convention(providers.gradleProperty("viewName"))
			jvmArgs.convention(providers.gradleProperty("viewJvmArgs"))
			dependents.convention(gradleBoolProperty("viewDependents"))
			profile.convention(providers.gradleProperty("viewProfile"))
			lockProfile.convention(gradleBoolProperty("viewLockProfile"))
		}
	}
	if (hasBuildLogic) registerBuildNestedBuildsTask()
	installWorktreeValidationGuard()

	val ossModules = objects.setProperty(String::class.java)
	gradle.projectsEvaluated {
		ossModules.set(subprojects.filter { it.isModuleOss() }.map { it.name })
		ossModules.finalizeValue()
	}

	registerReactorViewTask()
	registerViewManagementTasks()
	registerReleaseManifestTask(ossModules)
	registerReactorViewPlanTask()
}

private fun Project.gradleBoolProperty(name: String): Provider<Boolean> =
	providers.gradleProperty(name).map { it.equals("true", ignoreCase = true) }

private fun Project.bindViewBaseConventions(task: ViewTask) {
	task.viewsRoot.convention(providers.gradleProperty("viewsRoot"))
	task.callerDir.convention(providers.gradleProperty("viewCallerDir"))
	if (task is TargetViewTask) {
		task.view.convention(providers.gradleProperty("view"))
		task.target.convention(providers.gradleProperty("viewTarget"))
		task.session.convention(providers.gradleProperty("viewSession"))
		task.batch.convention(providers.gradleProperty("viewBatch"))
	}
}

private data class ModuleSettingsAudit(
	val entries: List<Pair<File, ModuleSettingsHealth>>,
	val warnings: List<String>,
	val broken: List<String>
)

private fun inspectAllModuleSettings(modules: List<File>): ModuleSettingsAudit {
	val entries = modules.map { it to inspectModuleSettings(it) }
	val broken = mutableListOf<String>()
	val warnings = mutableListOf<String>()
	entries.forEach { (dir, health) ->
		when (health) {
			ModuleSettingsHealth.MISSING_SETTINGS -> broken += "${dir.name} (Missing ${ReactorConfig.FILE_SETTINGS})"
			ModuleSettingsHealth.MISSING_ROOT_NAME -> warnings += "${dir.name} (${ReactorConfig.FILE_SETTINGS} missing rootProject.name)"
			else -> {}
		}
	}
	return ModuleSettingsAudit(entries, warnings, broken)
}

/// Typed task checking submodule `settings.gradle.kts` health across the reactor.
abstract class CheckReactorHealthTask : DefaultTask() {
	@get:Internal abstract val reactorModules: ConfigurableFileCollection

	@TaskAction
	fun checkHealth() {
		println("\n--- Reactor Health Check ---")
		inspectAllModuleSettings(reactorModules.files.sortedBy { it.name }).entries.forEach { (dir, health) ->
			println(when (health) {
				ModuleSettingsHealth.NESTED -> "[OK] [${dir.name}]: Nested build (composite build)"
				ModuleSettingsHealth.OK -> "[OK] [${dir.name}]: Reactor module settings OK."
				ModuleSettingsHealth.MISSING_SETTINGS -> "[ERROR] [${dir.name}]: Missing ${ReactorConfig.FILE_SETTINGS}"
				ModuleSettingsHealth.MISSING_ROOT_NAME -> "[WARN] [${dir.name}]: ${ReactorConfig.FILE_SETTINGS} does not declare rootProject.name."
			})
		}
	}
}

private fun Project.registerCheckReactorHealthTask() {
	tasks.register("checkReactorHealth", CheckReactorHealthTask::class.java) {
		group = "verification"
		description = "Checks if submodules are correctly structured for the reactor."
		reactorModules.from(provider { getReactorModules() })
	}
}

/// Typed task building every nested multi-project build managed by the reactor.
abstract class BuildNestedBuildsTask @javax.inject.Inject constructor(private val execOperations: ExecOperations) : DefaultTask() {
	@get:Internal abstract val nestedModules: ConfigurableFileCollection
	@get:Internal abstract val rootWrapperFile: RegularFileProperty

	@TaskAction
	fun buildAll() {
		val rootWrapper = rootWrapperFile.file
		nestedModules.files.sortedBy { it.name }.forEach { dir ->
			println("[BUILD] Building nested build :${dir.name} ...")
			val wrapper = wrapperFile(dir).ifFile() ?: rootWrapper
			val stdout = ByteArrayOutputStream()
			execOperations.exec {
				workingDir = dir
				commandLine(wrapper.absolutePath, "build", "-x", "test")
				standardOutput = stdout
			}
			println(stdout.toString(Charsets.UTF_8).trim())
		}
	}
}

private fun Project.registerBuildNestedBuildsTask() {
	tasks.register("buildNestedBuilds", BuildNestedBuildsTask::class.java) {
		group = "build"
		description = "Builds every nested multi-project build managed by the reactor."
		nestedModules.from(provider { getNestedBuildModules() })
		rootWrapperFile.set(wrapperFile(rootDir))
	}
}

private fun Project.installWorktreeValidationGuard() {
	val rootViewDir = rootDir
	if (reactorViewKind() != ReactorViewKind.WORKTREE || !rootViewDir.viewManifestFile.isFile) return
	val execRunner = providers.gitExecRunner()
	val recoveryTasks = setOf("viewStatus", "viewList", "viewDestroy", "viewAddModule", "viewRetireModule", "help", "tasks")
	gradle.taskGraph.whenReady {
		val requested = allTasks.map { it.name }.toSet()
		if (requested.isNotEmpty() && requested.none { it !in recoveryTasks }) return@whenReady
		validateWorktreeTree(rootViewDir, ViewManifest.read(rootViewDir), requireClean = false, execRunner = execRunner)
	}
}

/// Typed task printing included reactor modules and checking for missing project dependencies.
abstract class ReactorViewSummaryTask : DefaultTask() {
	@get:Input abstract val subprojectDirs: MapProperty<String, String>

	@TaskAction
	fun summarize() {
		val dirsByName = subprojectDirs.get()
		val included = dirsByName.keys.sorted()
		println("\n--- Reactor View ---")
		println("Included modules (${included.size}): ${included.csv()}")
		val missing = missingProjectDependencies(dirsByName.values.map(::File), included.toSet())
		if (missing.isEmpty()) println("[OK] All project dependencies are part of this build.")
		else { println("[ERROR] Missing project dependencies:"); missing.forEach { println("   - $it") } }
		println("--------------------\n")
	}
}

private fun Project.registerReactorViewTask() {
	val subDirs = subprojects.associate { it.name to it.projectDir.absolutePath }
	tasks.register("reactorView", ReactorViewSummaryTask::class.java) {
		group = "verification"
		description = "Prints the modules included in this build and checks their project dependencies are present."
		subprojectDirs.set(subDirs)
	}
}

private fun Project.registerViewManagementTasks() {
	fun <T : ViewTask> reg(name: String, type: Class<T>, desc: String, configure: T.() -> Unit = {}) {
		tasks.register(name, type) {
			group = "verification"
			description = desc
			bindViewBaseConventions(this)
			configure()
		}
	}
	reg("viewClone", ViewCloneTask::class.java, "Creates a reactor worktree clone or pure Git worktree session.") {
		sourceView.convention(providers.gradleProperty("viewSource"))
		slug.convention(providers.gradleProperty("viewSlug"))
		base.convention(providers.gradleProperty("viewBase"))
		branch.convention(providers.gradleProperty("viewBranch"))
		profile.convention(providers.gradleProperty("viewProfile"))
		lockProfile.convention(gradleBoolProperty("viewLockProfile"))
		target.convention(providers.gradleProperty("viewTarget"))
		session.convention(providers.gradleProperty("viewSession"))
		batches.convention(providers.gradleProperty("viewBatches"))
		count.convention(providers.gradleProperty("viewCount"))
		repos.convention(providers.gradleProperty("viewRepos"))
		setupCmd.convention(providers.gradleProperty("viewSetupCmd"))
		verifyCmd.convention(providers.gradleProperty("viewVerifyCmd"))
		preMergeCmd.convention(providers.gradleProperty("viewPreMergeCmd"))
	}
	reg("viewVerify", ViewVerifyTask::class.java, "Verifies Git integrity (and opt-in hooks) for a worktree clone or session.") {
		verifyCmd.convention(providers.gradleProperty("viewVerifyCmd"))
	}
	reg("viewSync", ViewSyncTask::class.java, "Syncs a worktree clone or session with base branch changes.") {
		merge.convention(gradleBoolProperty("viewMerge"))
		fetch.convention(gradleBoolProperty("viewFetch"))
		force.convention(gradleBoolProperty("viewForce"))
	}
	reg("viewMerge", ViewMergeTask::class.java, "Merges a worktree clone or session back into base branches.") {
		keep.convention(gradleBoolProperty("viewKeep"))
		push.convention(gradleBoolProperty("viewPush"))
		verify.convention(gradleBoolProperty("viewVerify"))
		autoSync.convention(gradleBoolProperty("viewAutoSync"))
		verifyCmd.convention(providers.gradleProperty("viewVerifyCmd"))
		preMergeCmd.convention(providers.gradleProperty("viewPreMergeCmd"))
	}
	reg("viewRename", ViewRenameTask::class.java, "Renames a worktree clone.") {
		newSlug.convention(providers.gradleProperty("viewNewSlug"))
	}
	reg("viewFromTag", ViewFromTagTask::class.java, "Creates a detached release-tag view.") {
		tag.convention(providers.gradleProperty("viewTag"))
		slug.convention(providers.gradleProperty("viewSlug"))
		module.convention(providers.gradleProperty("viewModule"))
	}
	reg("viewDestroy", ViewDestroyTask::class.java, "Destroys a worktree, session, or release-tag view.") {
		force.convention(gradleBoolProperty("viewForce"))
		keepBranches.convention(gradleBoolProperty("viewKeepBranches"))
	}
	reg("viewAddModule", ViewAddModuleTask::class.java, "Creates or adopts a new module inside a worktree clone.") {
		module.convention(providers.gradleProperty("viewModule"))
		base.convention(providers.gradleProperty("viewBase"))
	}
	reg("viewRetireModule", ViewRetireModuleTask::class.java, "Retires or deletes a module inside a worktree clone.") {
		module.convention(providers.gradleProperty("viewModule"))
		force.convention(gradleBoolProperty("viewForce"))
	}
	reg("viewStatus", ViewStatusTask::class.java, "Shows the manifest/state of a generated view or Git worktree session.") {
		json.convention(gradleBoolProperty("viewJson"))
	}
	reg("viewList", ViewListTask::class.java, "Lists active views and Git worktree sessions, sorted most recently updated first.") {
		json.convention(gradleBoolProperty("viewJson"))
	}
}

/// Typed task generating `release-dependencies.toml` and `release-plan.json` into `build/release/<module>`.
abstract class ReleaseManifestTask : DefaultTask() {
	@get:Input @get:Optional abstract val module: Property<String>
	@get:Input @get:Optional abstract val releaseVersion: Property<String>
	@get:Input @get:Optional abstract val parentCommit: Property<String>
	@get:Input @get:Optional abstract val tagsFile: Property<String>
	@get:Input @get:Optional abstract val tagFormat: Property<String>
	@get:Input abstract val requireOss: Property<Boolean>
	@get:Input @get:Optional abstract val targetJdk: Property<Int>
	@get:Input @get:Optional abstract val targetJdkError: Property<String>
	@get:Input abstract val ossModules: SetProperty<String>
	@get:Internal abstract val rootDir: DirectoryProperty
	@get:Internal abstract val reactorModules: ConfigurableFileCollection

	@Option(option = "module", description = "Target release module name.")
	fun setModuleOption(value: String) { module.set(value) }
	@Option(option = "version", description = "Release version string.")
	fun setVersionOption(value: String) { releaseVersion.set(value) }
	@Option(option = "parent", description = "Parent reactor commit SHA.")
	fun setParentOption(value: String) { parentCommit.set(value) }
	@Option(option = "tags-file", description = "Optional properties file mapping dependency modules to reused release tags.")
	fun setTagsFileOption(value: String) { tagsFile.set(value) }

	@TaskAction
	fun generate() {
		val mod = module.text ?: fail("releaseManifest needs -Preactor.release.module=<module>.")
		val version = releaseVersion.text ?: fail("releaseManifest needs -Preactor.release.version=<version>.")
		val jdk = targetJdk.orNull ?: fail(targetJdkError.orNull ?: "releaseManifest could not resolve target JDK.")
		val root = rootDir.file
		val moduleDirs = reactorModules.files.toList()
		val configuredTagFormat = tagFormat.text

		val moduleDirsByName = moduleDirs.associateBy { it.name }
		val plan = planReactorModules(moduleDirs, mod, listOf(mod), ReactorViewPlanner.MODE_DEPENDENCIES) { it.declaredMainProjectDependencies() }
		val closure = plan.modules.toSet()
		if (plan.cycles.isNotEmpty()) fail("Release train has cyclic production dependencies: ${plan.cycles}")
		if (plan.unversioned.isNotEmpty()) fail("Release train has unversioned modules: ${plan.unversioned}")
		if (requireOss.get()) {
			val knownOss = ossModules.get()
			val notOss = plan.modules.filter { it !in knownOss }
			if (notOss.isNotEmpty()) fail("Release train contains non-OSS modules: ${notOss.csv()}")
		}
		val fullPlan = planReactorModules(moduleDirs, mod, listOf(mod), ReactorViewPlanner.MODE_DEPENDENCIES)
		val testOnlyModules = fullPlan.modules.filterNot { it in closure }
		val missingRefs = missingProjectDependencies(fullPlan.modules.mapNotNull { moduleDirsByName[it] }, moduleDirsByName.keys)
		if (missingRefs.isNotEmpty()) fail("Release modules reference unknown project dependencies: ${missingRefs.csv()}")
		val unversionedTests = testOnlyModules.filter { it in fullPlan.unversioned }
		if (unversionedTests.isNotEmpty()) fail("Release test dependencies include unversioned modules: ${unversionedTests.csv()}")
		val parent = parentCommit.text ?: GitRepo(root).headSha() ?: fail("Cannot resolve parent commit; pass -Preactor.release.parent.")
		val tag = GitRepo.releaseTag(mod, jdk, version, configuredTagFormat)
		val reused = tagsFile.text?.let { readPropertiesFile(resolvePath(root, it)) }.orEmpty()
		reused.forEach { (dep, reusedTag) ->
			val prefix = GitRepo.tagPrefix(dep, jdk, configuredTagFormat)
			val suffix = GitRepo.tagSuffix(dep, jdk, configuredTagFormat)
			if (!reusedTag.startsWith(prefix) || !reusedTag.endsWith(suffix)) fail("Reused tag $reusedTag for $dep does not match $prefix*$suffix")
			if (GitRepo.versionFromTag(reusedTag, dep, jdk, configuredTagFormat).contains('-')) fail("Release manifest cannot reuse qualified tag $reusedTag for $dep")
		}
		val testDependencies = testOnlyModules.associateWith { dep ->
			reused[dep] ?: GitRepo(moduleDirsByName.getValue(dep)).let { repo ->
				repo.exactTagsAtHead("${GitRepo.tagPrefix(dep, jdk, configuredTagFormat)}*${GitRepo.tagSuffix(dep, jdk, configuredTagFormat)}").singleOrNull() ?: repo.requireHeadSha()
			}
		}
		val manifest = ReleaseManifest(
			module = mod, version = version, jdk = jdk, tag = tag, parent = parent,
			dependencies = plan.modules.filter { it != mod }.associateWith { dep -> reused[dep] ?: GitRepo.releaseTag(dep, jdk, version, configuredTagFormat) },
			testDependencies = testDependencies, tagFormat = configuredTagFormat
		)
		val outDir = root / "build/release/$mod"
		outDir.releaseManifestFile.writeUtf8(manifest.toToml())
		(outDir / "release-plan.json").writeUtf8(plan.toJson())
		logger.lifecycle("Release manifest {} (deps={}, testDeps={}) -> {}", tag, manifest.dependencies.size, manifest.testDependencies.size, outDir.absolutePath)
	}
}

private fun Project.registerReleaseManifestTask(ossModules: SetProperty<String>) {
	tasks.register("releaseManifest", ReleaseManifestTask::class.java) {
		group = "publishing"
		description = "Writes a release-dependencies.toml and plan into build/release."
		val config = getReactorConfig()
		val resolvedTargetJdk = runCatching { targetJdk() }
		module.convention(config["reactor.release.module"] ?: config["reactor.plan.view"])
		releaseVersion.convention(config["reactor.release.version"])
		parentCommit.convention(config["reactor.release.parent"])
		tagsFile.convention(config["reactor.release.tags.file"])
		tagFormat.convention(configuredReleaseTagFormat())
		requireOss.convention(config.boolean(ReactorConfig.KEY_RELEASE_REQUIRE_OSS, true))
		resolvedTargetJdk.onSuccess { targetJdk.convention(it) }.onFailure { targetJdkError.convention(it.message ?: it.toString()) }
		this.ossModules.set(ossModules)
		rootDir.set(project.rootDir)
		reactorModules.from(provider { getReactorModules() })
	}
}

/// Typed task computing the deterministic reactor view plan as JSON.
abstract class ReactorViewPlanTask : DefaultTask() {
	@get:Input @get:Optional abstract val view: Property<String>
	@get:Input abstract val mode: Property<String>
	@get:Input abstract val outputPath: Property<String>
	@get:Internal abstract val rootDir: DirectoryProperty
	@get:Internal abstract val reactorModules: ConfigurableFileCollection

	@Option(option = "view", description = "Comma-separated target module(s) for planning.")
	fun setViewOption(value: String) { view.set(value) }
	@Option(option = "mode", description = "Plan mode: dependencies or dependents.")
	fun setModeOption(value: String) { mode.set(value) }
	@Option(option = "output", description = "Output JSON path relative to the build root.")
	fun setOutputOption(value: String) { outputPath.set(value) }

	@TaskAction
	fun plan() {
		val rawTargets = view.text ?: fail("reactorViewPlan needs -Preactor.plan.view=module[,module]. reactor.plan.view is intentionally separate from reactor.view so planning never narrows the build.")
		val targets = parseCsvList(rawTargets).distinct()
		val moduleDirs = reactorModules.files.toList()
		missingProjectDependencies(moduleDirs, moduleDirs.names().toSet()).forEach { logger.warn("reactorViewPlan: missing project dependency {}", it) }
		val plan = planReactorModules(moduleDirs, rawTargets, targets, mode.get())
		val output = resolvePath(rootDir.file, outputPath.get())
		output.writeUtf8(plan.toJson())
		logger.lifecycle("Reactor plan written to {}", output.absolutePath)
		logger.lifecycle("Plan hash: {}; modules: {}", plan.planHash, plan.modules.csv())
	}
}

private fun Project.registerReactorViewPlanTask() {
	tasks.register("reactorViewPlan", ReactorViewPlanTask::class.java) {
		group = "verification"
		description = "Computes the deterministic reactor view plan as JSON."
		val config = getReactorConfig()
		view.convention(config["reactor.plan.view"] ?: config.view)
		mode.convention(config.trimmed("reactor.plan.mode", ReactorViewPlanner.MODE_DEPENDENCIES))
		outputPath.convention(config.value("reactor.plan.output", "build/reactor-view-plan.json"))
		rootDir.set(project.rootDir)
		reactorModules.from(provider { getReactorModules() })
	}
}

/// Typed audit task verifying Gradle version, `libs` version catalog resolution, and submodule settings health.
abstract class AuditBuildSystemTask : DefaultTask() {
	@get:Input abstract val gradleVersion: Property<String>
	@get:Input abstract val libsLibraryCount: Property<Int>
	@get:Internal abstract val reactorModules: ConfigurableFileCollection

	@TaskAction
	fun audit() {
		println("\n--- Build System Audit Result ---")
		println("Active Gradle Version: ${gradleVersion.get()}")
		val count = libsLibraryCount.get()
		if (count > 0) println("[OK] 'libs' Catalog: Resolved ($count libraries)")
		else println("[ERROR] 'libs' Catalog: Missing or Invalid in the current context")
		val audit = inspectAllModuleSettings(reactorModules.files.sortedBy { it.name })
		if (audit.warnings.isNotEmpty()) { println("\n[WARN] Module Settings Warnings:"); audit.warnings.forEach { println("   - $it") } }
		if (audit.broken.isNotEmpty()) { println("\n[ERROR] Broken Infrastructure (Action Required):"); audit.broken.forEach { println("   - $it") } }
		if (audit.warnings.isEmpty() && audit.broken.isEmpty()) println("\n[OK] All modules have healthy infrastructure links!")
		println("-----------------------------------\n")
	}
}

private fun Project.registerAuditBuildSystemTask() {
	tasks.register("auditBuildSystem", AuditBuildSystemTask::class.java) {
		group = "verification"
		description = "Audit task to verify the health of reactor with all modules."
		gradleVersion.set(gradle.gradleVersion)
		libsLibraryCount.set(
			project.extensions.findByType(VersionCatalogsExtension::class.java)
				?.find(ReactorConfig.CATALOG_LIBS)
				?.map { it.libraryAliases.size }
				?.orElse(0) ?: 0
		)
		reactorModules.from(provider { getReactorModules() })
	}
}

/// Git branch and commit snapshot recorded per module inside `manifest-*.toml`.
internal data class ModuleManifestEntry(val branch: String = "", val commit: String = "")

/// Typed task writing a timestamped TOML snapshot of every Git-tracked reactor submodule.
abstract class GenerateManifestTask : DefaultTask() {
	@get:Input abstract val rootProjectName: Property<String>
	@get:Internal abstract val manifestDir: DirectoryProperty
	@get:Internal abstract val trackedModules: ConfigurableFileCollection

	@TaskAction
	fun generate() {
		val manifestFile = manifestDir.file / "manifest-${LocalDateTime.now().format(MANIFEST_TIMESTAMP_FORMAT)}.toml"
		val entries = LinkedHashMap<String, ModuleManifestEntry>()
		trackedModules.files.sortedBy { it.name }.forEach { dir ->
			val repo = GitRepo(dir)
			entries[dir.name] = ModuleManifestEntry(repo.branch() ?: "detached", repo.requireHeadSha())
		}
		manifestFile.writeUtf8("# ${rootProjectName.get()} Manifest\n# Created: ${LocalDateTime.now()}\n\n${toToml(entries)}")
		println("[OK] Manifest created: ${manifestFile.path}")
	}
}

private fun Project.registerGenerateManifestTask() {
	tasks.register("generateManifest", GenerateManifestTask::class.java) {
		group = "versioning"
		description = "Captures the precise Git state of all submodules."
		rootProjectName.set(rootProject.name)
		manifestDir.set(file(getReactorConfig().manifestDir))
		trackedModules.from(provider { trackedGitModules().sortedBy { it.name } })
	}
}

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
		val moduleName = module.requireText("Usage: ./gradlew initializeModule --mode=INTERNAL|OSS --module=<name> [--target=<dir>]")
		validateSlug(moduleName)
		val normalizedMode = mode.requireText("initializeModule needs --mode=INTERNAL or --mode=OSS").uppercase()
		if (normalizedMode != "INTERNAL" && normalizedMode != "OSS") fail("Invalid mode '$normalizedMode'; use INTERNAL or OSS")
		val root = rootDir.file
		val targetDir = target.text?.let { resolvePath(root, it) } ?: ((modulesDir.orNull?.asFile ?: root.parentFile) / moduleName)
		if (targetDir.buildFile.exists() || (targetDir / "src").exists()) fail("Refusing to overwrite existing module scaffolding: ${targetDir.absolutePath}")
		val basePkg = basePackage.get()
		val packageName = "$basePkg.${moduleName.removeSuffix("-api").replace('-', '.')}${if (moduleName.endsWith("-api")) ".api" else ""}"
		val framework = TestFramework.parse(testFramework.orNull ?: TestFramework.TESTNG.id)
		val templatePrefix = if (normalizedMode == "OSS") "oss" else "internal"
		fun writeTemplate(relative: String, templateName: String) {
			val text = readClasspathResourceText(javaClass, "/org/jbax/scaffold/$templateName", "Missing scaffold template: $templateName")
			(targetDir / relative).writeUtf8(text.replace("%%NAME%%", moduleName).replace("%%PKG%%", packageName).replace("%%BASE_PKG%%", basePkg))
		}
		writeTemplate(ReactorConfig.FILE_BUILD, "$templatePrefix-${ReactorConfig.FILE_BUILD}")
		writeTemplate(ReactorConfig.FILE_SETTINGS, ReactorConfig.FILE_SETTINGS)
		writeTemplate(ReactorConfig.FILE_MODULE_INFO, "module-info.java")
		val packagePath = packageName.replace('.', '/')
		(targetDir / "src/main/java/$packagePath/.gitkeep").writeUtf8("")
		(targetDir / "src/main/resources/.gitkeep").writeUtf8("")
		(targetDir / "${ReactorConfig.DIR_TEST_JAVA}/$packagePath/.gitkeep").writeUtf8("")
		if (framework == TestFramework.TESTNG) writeTemplate(ReactorConfig.FILE_DEFAULT_TESTNG_SUITE, "testng.xml")
		writeTemplate(".gitignore", "gitignore")
		logger.lifecycle("initialized {} module {} at {}", normalizedMode, moduleName, targetDir.absolutePath)
	}
}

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
		val name = module.requireText("Usage: ./gradlew publicExport --module=<name> --output=<dir>")
		val root = rootDir.file
		val target = resolvePath(root, output.requireText("publicExport needs --output=<dir>"))
		val source = reactorModules.files.firstOrNull { it.name == name } ?: fail("Module '$name' is not a reactor module")
		if (!BuildScriptInspector.inspectBuild(source).declaresOss) fail("Module '$name' is not marked isOss=true")
		target.requireAbsent("Output", target.absolutePath)

		if (checkDocs.isTrue) {
			val prefix = "publicExport (${ReactorConfig.KEY_EXPORT_CHECK_DOCS}=true)"
			RenderDocsTask.renderAndVerify(RenderDocsRequest(
				projDir = source.canonicalFile,
				reactorRoot = reactorRootDir.orNull?.asFile?.canonicalFile ?: fail("$prefix requires reactorRootDir to be configured."),
				buildRoot = root.canonicalFile,
				ignored = ignoredDirs.orNull ?: fail("$prefix requires ignoredDirs to be configured."),
				templatesRel = templatesRelativeDir.requireText("$prefix requires '${ReactorConfig.KEY_DOCS_TEMPLATES_DIR}' to be configured."),
				outputRel = outputRelativeDir.requireText("$prefix requires '${ReactorConfig.KEY_DOCS_OUTPUT_DIR}' to be configured."),
				version = moduleVersions.orNull?.get(name) ?: fail("$prefix could not resolve evaluated version for module '$name'."),
				props = propertiesMap.orNull ?: emptyMap(),
				linkModeVal = linkMode.orNull,
				scmBaseVal = scmBaseUrl.orNull,
				scmBranchVal = scmBranch.orNull,
				checkOnlyMode = true,
				logger = logger
			))
		}

		target.ensureDir()
		val skippedDirs = ReactorConfig.GENERATED_DIRS + setOf(ReactorConfig.DIR_GIT, "out")
		val srcDir = source / "src"
		source.walkTopDown()
			.onEnter { dir -> dir == source || (dir.name !in skippedDirs && !(dir.name == "test" && dir.parentFile == srcDir)) }
			.forEach { file ->
				if (file == source || file.name in SKIPPED_FILES || SKIPPED_SUFFIXES.any { file.name.endsWith(it) }) return@forEach
				val destination = target / source.toPath().relativize(file.toPath()).toString()
				if (file.isDirectory) destination.ensureDir() else file.copyFileTo(destination)
			}
		logger.lifecycle("public export: {} -> {}", source.absolutePath, target.absolutePath)
	}

	companion object {
		private val SKIPPED_FILES = setOf(".env", ReactorConfig.NOISE_FILE_DS_STORE)
		private val SKIPPED_SUFFIXES = listOf(".log", ".local.properties", ".secrets.properties")
	}
}
