package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import org.jbax.plan.*
import org.jbax.view.*
import java.io.*
import java.nio.file.*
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
			module.convention(providers.gradleProperty("viewModule"))
			all.convention(providers.gradleProperty("viewAll").map { it.equals("true", ignoreCase = true) })
			viewName.convention(providers.gradleProperty("viewName"))
			viewsRoot.convention(providers.gradleProperty("viewsRoot"))
			jvmArgs.convention(providers.gradleProperty("viewJvmArgs"))
		}
	}
	if (hasBuildLogic) registerBuildNestedBuildsTask()
	installWorktreeValidationGuard()

	val ossModules = objects.setProperty(String::class.java)
	gradle.projectsEvaluated {
		ossModules.set(subprojects.filter { it.extraBoolean("isOss") }.map { it.name })
		ossModules.finalizeValue()
	}

	registerReactorViewTask()
	registerViewManagementTasks()
	registerReleaseManifestTask(ossModules)
	registerReactorViewPlanTask()
}

private fun Project.registerCheckReactorHealthTask() {
	tasks.register("checkReactorHealth") {
		group = "verification"
		description = "Checks if submodules are correctly structured for the reactor."
		val modules = getReactorModules()
		doLast {
			println("\n--- Reactor Health Check ---")
			modules.forEach { dir ->
				println(when (inspectModuleSettings(dir)) {
					ModuleSettingsHealth.NESTED -> "[OK] [${dir.name}]: Nested build (composite build)"
					ModuleSettingsHealth.OK -> "[OK] [${dir.name}]: Reactor module settings OK."
					ModuleSettingsHealth.MISSING_SETTINGS -> "[ERROR] [${dir.name}]: Missing ${ReactorConfig.FILE_SETTINGS}"
					ModuleSettingsHealth.MISSING_ROOT_NAME -> "[WARN] [${dir.name}]: ${ReactorConfig.FILE_SETTINGS} does not declare rootProject.name."
				})
			}
		}
	}
}

private fun Project.registerBuildNestedBuildsTask() {
	tasks.register("buildNestedBuilds") {
		group = "build"
		description = "Builds every nested multi-project build managed by the reactor."
		val nested = getNestedBuildModules()
		val execProviders = providers
		val rootWrapper = wrapperFile(rootDir)
		doLast {
			nested.forEach { dir ->
				println("[BUILD] Building nested build :${dir.name} ...")
				val wrapper = wrapperFile(dir).ifFile() ?: rootWrapper
				val output = execProviders.exec { workingDir = dir; commandLine(wrapper.absolutePath, "build", "-x", "test") }.standardOutput.asText.get()
				println(output.trim())
			}
		}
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

private fun Project.registerReactorViewTask() {
	tasks.register("reactorView") {
		group = "verification"
		description = "Prints the modules included in this build and checks their project dependencies are present."
		val subprojectDirs = subprojects.map { it.name to it.projectDir }
		doLast {
			val included = subprojectDirs.map { it.first }.sorted()
			println("\n--- Reactor View ---")
			println("Included modules (${included.size}): ${included.csv()}")
			val missing = missingProjectDependencies(subprojectDirs.map { it.second }, included.toSet())
			if (missing.isEmpty()) println("[OK] All project dependencies are part of this build.")
			else { println("[ERROR] Missing project dependencies:"); missing.forEach { println("   - $it") } }
			println("--------------------\n")
		}
	}
}

private fun Project.registerViewManagementTasks() {
	fun <T : ViewTask> reg(name: String, type: Class<T>, desc: String, configure: T.() -> Unit = {}) {
		tasks.register(name, type) {
			group = "verification"
			description = desc
			viewsRoot.convention(providers.gradleProperty("viewsRoot"))
			callerDir.convention(providers.gradleProperty("viewCallerDir"))
			if (this is TargetViewTask) {
				target.convention(providers.gradleProperty("viewTarget"))
				session.convention(providers.gradleProperty("viewSession"))
				batch.convention(providers.gradleProperty("viewBatch"))
			}
			configure()
		}
	}
	reg("viewClone", ViewCloneTask::class.java, "Creates a reactor worktree clone or pure Git worktree session.") {
		slug.convention(providers.gradleProperty("viewSlug"))
		base.convention(providers.gradleProperty("viewBase"))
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
	reg("viewSync", ViewSyncTask::class.java, "Syncs a worktree clone or session with base branch changes.")
	reg("viewMerge", ViewMergeTask::class.java, "Merges a worktree clone or session back into base branches.") {
		verifyCmd.convention(providers.gradleProperty("viewVerifyCmd"))
		preMergeCmd.convention(providers.gradleProperty("viewPreMergeCmd"))
	}
	reg("viewRename", ViewRenameTask::class.java, "Renames a worktree clone.")
	reg("viewFromTag", ViewFromTagTask::class.java, "Creates a detached release-tag view.")
	reg("viewDestroy", ViewDestroyTask::class.java, "Destroys a worktree, session, or release-tag view.")
	reg("viewAddModule", ViewAddModuleTask::class.java, "Creates or adopts a new module inside a worktree clone.")
	reg("viewRetireModule", ViewRetireModuleTask::class.java, "Retires or deletes a module inside a worktree clone.")
	reg("viewStatus", ViewStatusTask::class.java, "Shows the manifest/state of a generated view or Git worktree session.")
	reg("viewList", ViewListTask::class.java, "Lists active views and Git worktree sessions, sorted most recently updated first.")
}

private fun Project.registerReleaseManifestTask(ossModules: SetProperty<String>) {
	tasks.register("releaseManifest") {
		group = "publishing"
		description = "Writes a release-dependencies.toml and plan into build/release."
		val config = getReactorConfig()
		val rootDir = project.rootDir
		val moduleDirs = getReactorModules()
		val configuredTagFormat = configuredReleaseTagFormat()
		val resolvedTargetJdk = runCatching { targetJdk() }
		doLast {
			val module = config["reactor.release.module"] ?: config["reactor.plan.view"] ?: fail("releaseManifest needs -Preactor.release.module=<module>.")
			val version = config["reactor.release.version"] ?: fail("releaseManifest needs -Preactor.release.version=<version>.")
			val jdk = resolvedTargetJdk.getOrThrow()

			val moduleDirsByName = moduleDirs.associateBy { it.name }
			val plan = planReactorModules(moduleDirs, module, listOf(module), ReactorViewPlanner.MODE_DEPENDENCIES) { it.declaredMainProjectDependencies() }
			val closure = plan.modules.toSet()
			if (plan.cycles.isNotEmpty()) fail("Release train has cyclic production dependencies: ${plan.cycles}")
			if (plan.unversioned.isNotEmpty()) fail("Release train has unversioned modules: ${plan.unversioned}")
			if (config.boolean(ReactorConfig.KEY_RELEASE_REQUIRE_OSS, true)) {
				val knownOss = ossModules.get()
				val notOss = plan.modules.filter { it !in knownOss }
				if (notOss.isNotEmpty()) fail("Release train contains non-OSS modules: ${notOss.csv()}")
			}
			val fullPlan = planReactorModules(moduleDirs, module, listOf(module), ReactorViewPlanner.MODE_DEPENDENCIES)
			val testOnlyModules = fullPlan.modules.filterNot { it in closure }
			val missingRefs = missingProjectDependencies(fullPlan.modules.mapNotNull { moduleDirsByName[it] }, moduleDirsByName.keys)
			if (missingRefs.isNotEmpty()) fail("Release modules reference unknown project dependencies: ${missingRefs.csv()}")
			val unversionedTests = testOnlyModules.filter { it in fullPlan.unversioned }
			if (unversionedTests.isNotEmpty()) fail("Release test dependencies include unversioned modules: ${unversionedTests.csv()}")
			val parent = config["reactor.release.parent"] ?: GitRepo(rootDir).headSha() ?: fail("Cannot resolve parent commit; pass -Preactor.release.parent.")
			val tag = GitRepo.releaseTag(module, jdk, version, configuredTagFormat)
			val reused = config["reactor.release.tags.file"]?.let { readPropertiesFile(resolvePath(rootDir, it)) }.orEmpty()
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
				module = module, version = version, jdk = jdk, tag = tag, parent = parent,
				dependencies = plan.modules.filter { it != module }.associateWith { dep -> reused[dep] ?: GitRepo.releaseTag(dep, jdk, version, configuredTagFormat) },
				testDependencies = testDependencies, tagFormat = configuredTagFormat
			)
			val outDir = rootDir / "build/release/$module"
			outDir.releaseManifestFile.writeUtf8(manifest.toToml())
			(outDir / "release-plan.json").writeUtf8(plan.toJson())
			logger.lifecycle("Release manifest {} (deps={}, testDeps={}) -> {}", tag, manifest.dependencies.size, manifest.testDependencies.size, outDir.absolutePath)
		}
	}
}

private fun Project.registerReactorViewPlanTask() {
	tasks.register("reactorViewPlan") {
		group = "verification"
		description = "Computes the deterministic reactor view plan as JSON."
		val config = getReactorConfig()
		val rootDir = project.rootDir
		val moduleDirs = getReactorModules()
		doLast {
			val rawTargets = config["reactor.plan.view"] ?: config.view ?: fail("reactorViewPlan needs -Preactor.plan.view=module[,module]. reactor.plan.view is intentionally separate from reactor.view so planning never narrows the build.")
			val targets = parseCsvList(rawTargets).distinct()
			val mode = config.trimmed("reactor.plan.mode", ReactorViewPlanner.MODE_DEPENDENCIES)
			missingProjectDependencies(moduleDirs, moduleDirs.names().toSet()).forEach { logger.warn("reactorViewPlan: missing project dependency {}", it) }
			val plan = planReactorModules(moduleDirs, rawTargets, targets, mode)
			val output = resolvePath(rootDir, config.value("reactor.plan.output", "build/reactor-view-plan.json"))
			output.writeUtf8(plan.toJson())
			logger.lifecycle("Reactor plan written to {}", output.absolutePath)
			logger.lifecycle("Plan hash: {}; modules: {}", plan.planHash, plan.modules.csv())
		}
	}
}

private fun Project.registerAuditBuildSystemTask() {
	tasks.register("auditBuildSystem") {
		group = "verification"
		description = "Audit task to verify the health of reactor with all modules."
		val gradleVer = gradle.gradleVersion
		val catalogExt = project.extensions.getByType(VersionCatalogsExtension::class.java)
		val modules = getReactorModules()
		doLast {
			println("\n--- Build System Audit Result ---")
			println("Active Gradle Version: $gradleVer")
			val libs = catalogExt.find(ReactorConfig.CATALOG_LIBS)
			if (libs.isPresent && libs.get().libraryAliases.isNotEmpty()) println("[OK] 'libs' Catalog: Resolved (${libs.get().libraryAliases.size} libraries)")
			else println("[ERROR] 'libs' Catalog: Missing or Invalid in the current context")
			val broken = mutableListOf<String>()
			val warnings = mutableListOf<String>()
			modules.forEach { dir ->
				when (inspectModuleSettings(dir)) {
					ModuleSettingsHealth.MISSING_SETTINGS -> broken.add("${dir.name} (Missing ${ReactorConfig.FILE_SETTINGS})")
					ModuleSettingsHealth.MISSING_ROOT_NAME -> warnings.add("${dir.name} (${ReactorConfig.FILE_SETTINGS} missing rootProject.name)")
					else -> {}
				}
			}
			if (warnings.isNotEmpty()) { println("\n[WARN] Module Settings Warnings:"); warnings.forEach { println("   - $it") } }
			if (broken.isNotEmpty()) { println("\n[ERROR] Broken Infrastructure (Action Required):"); broken.forEach { println("   - $it") } }
			if (warnings.isEmpty() && broken.isEmpty()) println("\n[OK] All modules have healthy infrastructure links!")
			println("-----------------------------------\n")
		}
	}
}

private fun Project.registerGenerateManifestTask() {
	tasks.register("generateManifest") {
		group = "versioning"
		description = "Captures the precise Git state of all submodules."
		val rootName = rootProject.name
		val manifestDir = file(getReactorConfig().manifestDir)
		val tracked = trackedGitModules().sortedBy { it.name }
		doLast {
			val manifestFile = manifestDir / "manifest-${LocalDateTime.now().format(MANIFEST_TIMESTAMP_FORMAT)}.toml"
			val doc = TomlDocument.create().comment("$rootName Manifest").comment("Created: ${LocalDateTime.now()}")
			tracked.forEach { dir ->
				val repo = GitRepo(dir)
				doc.section(dir.name).set("branch", repo.branch() ?: "detached").set("commit", repo.requireHeadSha())
			}
			doc.writeTo(manifestFile)
			println("[OK] Manifest created: ${manifestFile.path}")
		}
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
		val stripped = source.strippedBuildSource()
		if (stripped == null || !IS_OSS_REGEX.containsMatchIn(stripped)) fail("Module '$name' is not marked isOss=true")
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
		private val IS_OSS_REGEX = Regex("isOss\"?]?\\s*=\\s*true\\b")
		private val SKIPPED_FILES = setOf(".env", ReactorConfig.NOISE_FILE_DS_STORE)
		private val SKIPPED_SUFFIXES = listOf(".log", ".local.properties", ".secrets.properties")
	}
}
