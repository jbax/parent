package org.jbax

import org.gradle.api.artifacts.*
import org.gradle.testing.jacoco.plugins.*
import org.jbax.plan.*
import org.jbax.view.*
import java.time.*
import java.time.format.*

plugins {
	id("jacoco-report-aggregation")
}

dependencies {
	subprojects.forEach { sub -> jacocoAggregation(project(sub.path)) }
}

extensions.configure<ReportingExtension> {
	reports {
		register("jacocoRootReport", JacocoCoverageReport::class.java) { testSuiteName.set("test") }
	}
}

registerRenderDocsTask()
registerPrepareReleaseTask(isRoot = true)

tasks.register<InitializeModuleTask>("initializeModule") {
	group = "build"
	description = "Scaffolds a new reactor module."
	rootDir = project.rootDir
	modulesDir = project.reactorModulesRoot()
	basePackage = project.reactorValue(ReactorConfig.KEY_BASE_PACKAGE, ReactorConfig.DEFAULT_BASE_PACKAGE)
	testFramework = project.testFramework()
}

tasks.register<CouplingReportTask>("analyzeCoupling") {
	group = "verification"
	description = "Generates the Kotlin/JPMS coupling report."
	rootDir = project.rootDir
	modulesDir = project.reactorModulesRoot()
	ignoredDirs = project.reactorIgnoredDirs()
	basePackage = project.reactorValue(ReactorConfig.KEY_BASE_PACKAGE, ReactorConfig.DEFAULT_BASE_PACKAGE)
}

tasks.register<CouplingUiTask>("couplingUi") {
	group = "verification"
	description = "Serves the coupling viewer on loopback."
	dependsOn("analyzeCoupling")
	rootDir = project.rootDir
	port = project.getReactorConfig().rawValue(ReactorConfig.KEY_COUPLING_UI_PORT)?.trim().orEmpty()
}

val publicExportVersions = objects.mapProperty(String::class.java, String::class.java)
gradle.projectsEvaluated {
	publicExportVersions.set(subprojects.associate { it.name to it.version.toString() })
	publicExportVersions.finalizeValue()
}

tasks.register<PublicExportTask>("publicExport") {
	group = "build"
	description = "Exports an OSS module without tests, Git metadata, or generated output."
	val config = project.getReactorConfig()
	val checkDocsEnabled = config.strictBoolean(ReactorConfig.KEY_EXPORT_CHECK_DOCS) ?: false
	rootDir.set(project.rootDir)
	reactorModules.from(project.getReactorModules())
	reactorRootDir.set(project.reactorModulesRoot())
	checkDocs.set(checkDocsEnabled)
	ignoredDirs.set(project.reactorIgnoredDirs())
	templatesRelativeDir.set(config.value(ReactorConfig.KEY_DOCS_TEMPLATES_DIR, ReactorConfig.DEFAULT_DOCS_TEMPLATES_DIR))
	outputRelativeDir.set(config.value(ReactorConfig.KEY_DOCS_OUTPUT_DIR, ReactorConfig.DEFAULT_DOCS_OUTPUT_DIR))
	moduleVersions.set(publicExportVersions)
	propertiesMap.set(project.collectDocProperties())
	linkMode.set(config.value(ReactorConfig.KEY_DOCS_LINK_MODE, ReactorConfig.DEFAULT_DOCS_LINK_MODE))
	scmBaseUrl.set(config.value(ReactorConfig.KEY_SCM_URL, ""))
	scmBranch.set(config.value(ReactorConfig.KEY_DOCS_SCM_BRANCH, ReactorConfig.DEFAULT_DOCS_SCM_BRANCH))
}

tasks.register("checkReactorHealth") {
	group = "verification"
	description = "Checks if submodules are correctly structured for the reactor."
	val modules = project.getReactorModules().sortedBy { it.name }
	doLast {
		println("\n--- Reactor Health Check ---")
		modules.forEach { dir ->
			val msg = when (inspectModuleSettings(dir)) {
				ModuleSettingsHealth.NESTED -> "[OK] [${dir.name}]: Nested build (composite build)"
				ModuleSettingsHealth.OK -> "[OK] [${dir.name}]: Reactor module settings OK."
				ModuleSettingsHealth.MISSING_SETTINGS -> "[ERROR] [${dir.name}]: Missing ${ReactorConfig.FILE_SETTINGS}"
				ModuleSettingsHealth.MISSING_ROOT_NAME -> "[WARN] [${dir.name}]: ${ReactorConfig.FILE_SETTINGS} does not declare rootProject.name."
			}
			println(msg)
		}
	}
}

if (project.path == ":" &&
	project.reactorViewKind() == ReactorViewKind.REACTOR &&
	File(project.rootDir, ReactorConfig.DIR_BUILD_LOGIC).isDirectory
) {
	tasks.register<CreateViewTask>("createView") {
		group = "build"
		description = "Creates a focused mini-reactor view for one reactor module."
		module.convention(providers.gradleProperty("viewModule"))
		viewName.convention(providers.gradleProperty("viewName"))
		viewsRoot.convention(providers.gradleProperty("viewsRoot"))
		jvmArgs.convention(providers.gradleProperty("viewJvmArgs"))
	}
}

if (project.path == ":" && File(project.rootDir, ReactorConfig.DIR_BUILD_LOGIC).isDirectory) {
	tasks.register("buildNestedBuilds") {
		group = "build"
		description = "Builds every nested multi-project build managed by the reactor."
		val nested = project.getNestedBuildModules().sortedBy { it.name }
		val execProviders = project.providers
		val rootWrapper = ViewSupport.wrapperFile(project.rootDir)
		doLast {
			nested.forEach { dir ->
				println("[BUILD] Building nested build :${dir.name} ...")
				val wrapper = ViewSupport.wrapperFile(dir).takeIf { it.isFile } ?: rootWrapper
				val output = execProviders.exec {
					workingDir = dir
					commandLine(wrapper.absolutePath, "build", "-x", "test")
				}.standardOutput.asText.get()
				println(output.trim())
			}
		}
	}
}

if (project.path == ":") {
	val rootViewDir = project.rootDir
	val rootViewKind = project.reactorViewKind()
	if (rootViewKind == ReactorViewKind.WORKTREE && File(rootViewDir, ReactorConfig.FILE_VIEW_MANIFEST).isFile) {
		val execRunner = project.providers.gitExecRunner()
		val recoveryTasks = setOf("viewStatus", "viewList", "viewDestroy", "viewAddModule", "viewRetireModule", "help", "tasks")
		gradle.taskGraph.whenReady {
			val requested = allTasks.map { it.name }.toSet()
			if (requested.isNotEmpty() && requested.none { it !in recoveryTasks }) return@whenReady
			val manifest = ViewManifest.read(rootViewDir)
			ViewSupport.validateWorktreeTree(rootViewDir, manifest, requireClean = false, execRunner = execRunner)
		}
	}

	val ossModules = objects.setProperty(String::class.java)
	gradle.projectsEvaluated {
		ossModules.set(subprojects.filter { it.extraBoolean("isOss") }.map { it.name })
		ossModules.finalizeValue()
	}

	tasks.register("reactorView") {
		group = "verification"
		description = "Prints the modules included in this build and checks their project dependencies are present."
		val subprojectDirs = project.subprojects.map { it.name to it.projectDir }
		doLast {
			val included = subprojectDirs.map { it.first }.sorted()
			println("\n--- Reactor View ---")
			println("Included modules (${included.size}): ${included.joinToString(", ")}")
			val missing = missingProjectDependencies(subprojectDirs.map { it.second }, included.toSet())
			if (missing.isEmpty()) {
				println("[OK] All project dependencies are part of this build.")
			} else {
				println("[ERROR] Missing project dependencies:")
				missing.forEach { println("   - $it") }
			}
			println("--------------------\n")
		}
	}

	tasks.register<ViewCloneTask>("viewClone") { group = "verification"; description = "Creates a worktree clone from a shared plain view." }
	tasks.register<ViewSyncTask>("viewSync") { group = "verification"; description = "Syncs a worktree clone with reactor base changes." }
	tasks.register<ViewMergeTask>("viewMerge") { group = "verification"; description = "Merges a worktree clone back into reactor base branches." }
	tasks.register<ViewRenameTask>("viewRename") { group = "verification"; description = "Renames a worktree clone." }
	tasks.register<ViewFromTagTask>("viewFromTag") { group = "verification"; description = "Creates a detached release-tag view." }
	tasks.register<ViewDestroyTask>("viewDestroy") { group = "verification"; description = "Destroys a worktree or release-tag view." }
	tasks.register<ViewAddModuleTask>("viewAddModule") { group = "verification"; description = "Creates or adopts a new module inside a worktree clone." }
	tasks.register<ViewRetireModuleTask>("viewRetireModule") { group = "verification"; description = "Retires or deletes a module inside a worktree clone." }
	tasks.register<ViewStatusTask>("viewStatus") { group = "verification"; description = "Shows the manifest/state of a generated view." }
	tasks.register<ViewListTask>("viewList") { group = "verification"; description = "Lists active views with path, timestamps, and static state, sorted most recently updated first." }

	tasks.register("releaseManifest") {
		group = "publishing"
		description = "Writes a release-dependencies.toml and plan into build/release."
		val config = getReactorConfig()
		val rootDir = project.rootDir
		val moduleDirs = getReactorModules().sortedBy { it.name }
		val targetJdkProp = project.findProperty("targetJdk")?.toString()
		val configuredTagFormat = configuredReleaseTagFormat()
		val latestJdkValue = project.extensions.findByType(VersionCatalogsExtension::class.java)
			?.find("libs")?.orElse(null)?.findVersion("java")?.orElse(null)?.requiredVersion?.toIntOrNull()
		doLast {
			val module = config.value("reactor.release.module", config.value("reactor.plan.view", "")).trim()
			if (module.isEmpty()) throw GradleException("releaseManifest needs -Preactor.release.module=<module>.")
			val version = config.value("reactor.release.version", "").trim()
			if (version.isEmpty()) throw GradleException("releaseManifest needs -Preactor.release.version=<version>.")
			val latest = latestJdkValue ?: throw GradleException("Build Error: Version 'java' is missing from catalog 'libs'")
			val rawJdk = targetJdkProp ?: config.value(ReactorConfig.KEY_TARGET_JDK, latest.toString())
			val jdk = rawJdk.toIntOrNull() ?: throw GradleException("Invalid targetJdk '$rawJdk'; expected an integer")
			if (jdk < 1) throw GradleException("targetJdk $jdk must be a positive integer")
			if (jdk > latest) throw GradleException("targetJdk $jdk is newer than the build JDK $latest")

			val moduleDirsByName = moduleDirs.associateBy { it.name }
			val plan = planReactorModules(moduleDirs, module, listOf(module), ReactorViewPlanner.MODE_DEPENDENCIES) {
				it.declaredMainProjectDependencies()
			}
			val closure = plan.modules.toSet()
			if (plan.cycles.isNotEmpty()) throw GradleException("Release train has cyclic production dependencies: ${plan.cycles}")
			if (plan.unversioned.isNotEmpty()) throw GradleException("Release train has unversioned modules: ${plan.unversioned}")
			if (config.value("reactor.release.require-oss", "true").toBoolean()) {
				val knownOss = ossModules.get()
				val notOss = plan.modules.filter { it !in knownOss }
				if (notOss.isNotEmpty()) throw GradleException("Release train contains non-OSS modules: ${notOss.joinToString(", ")}")
			}
			val fullPlan = planReactorModules(moduleDirs, module, listOf(module), ReactorViewPlanner.MODE_DEPENDENCIES)
			val testOnlyModules = fullPlan.modules.filterNot { it in closure }
			val missingRefs = missingProjectDependencies(fullPlan.modules.mapNotNull { moduleDirsByName[it] }, moduleDirsByName.keys)
			if (missingRefs.isNotEmpty()) {
				throw GradleException("Release modules reference unknown project dependencies: ${missingRefs.joinToString(", ")}")
			}
			val unversionedTests = testOnlyModules.filter { it in fullPlan.unversioned }
			if (unversionedTests.isNotEmpty()) {
				throw GradleException("Release test dependencies include unversioned modules: ${unversionedTests.joinToString(", ")}")
			}
			val parent = config.value("reactor.release.parent", "").ifBlank {
				GitRepo(rootDir).headSha() ?: throw GradleException("Cannot resolve parent commit; pass -Preactor.release.parent.")
			}
			val tag = GitRepo.releaseTag(module, jdk, version, configuredTagFormat)
			val reused = config.value("reactor.release.tags.file", "").takeIf { it.isNotBlank() }
				?.let { readPropertiesFile(resolvePath(rootDir, it)) }.orEmpty()
			reused.forEach { (dep, reusedTag) ->
				val prefix = GitRepo.tagPrefix(dep, jdk, configuredTagFormat)
				val suffix = GitRepo.tagSuffix(dep, jdk, configuredTagFormat)
				if (!reusedTag.startsWith(prefix) || !reusedTag.endsWith(suffix)) {
					throw GradleException("Reused tag $reusedTag for $dep does not match ${prefix}*${suffix}")
				}
				val depVersion = GitRepo.versionFromTag(reusedTag, dep, jdk, configuredTagFormat)
				if (depVersion.contains('-')) throw GradleException("Release manifest cannot reuse qualified tag $reusedTag for $dep")
			}
			val testDependencies = testOnlyModules.associateWith { dep ->
				reused[dep] ?: GitRepo(moduleDirsByName.getValue(dep)).let { repo ->
					val pattern = "${GitRepo.tagPrefix(dep, jdk, configuredTagFormat)}*${GitRepo.tagSuffix(dep, jdk, configuredTagFormat)}"
					repo.exactTagsAtHead(pattern).singleOrNull() ?: repo.requireHeadSha()
				}
			}
			val manifest = ReleaseManifest(
				module = module, version = version, jdk = jdk, tag = tag, parent = parent,
				dependencies = plan.modules.filter { it != module }.associateWith { dep -> reused[dep] ?: GitRepo.releaseTag(dep, jdk, version, configuredTagFormat) },
				testDependencies = testDependencies,
				tagFormat = configuredTagFormat
			)
			val outDir = File(rootDir, "build/release/$module").apply { mkdirs() }
			File(outDir, ReactorConfig.FILE_RELEASE_MANIFEST).writeText(manifest.toToml())
			File(outDir, "release-plan.json").writeText(plan.toJson())
			logger.lifecycle("Release manifest {} (deps={}, testDeps={}) -> {}", tag, manifest.dependencies.size, manifest.testDependencies.size, outDir.absolutePath)
		}
	}

	tasks.register("reactorViewPlan") {
		group = "verification"
		description = "Computes the deterministic reactor view plan as JSON."
		val config = getReactorConfig()
		val rootDir = project.rootDir
		val moduleDirs = getReactorModules().sortedBy { it.name }
		doLast {
			val rawTargets = config.value("reactor.plan.view", config.value(ReactorConfig.KEY_VIEW, "")).trim()
			if (rawTargets.isEmpty()) {
				throw GradleException(
					"reactorViewPlan needs -Preactor.plan.view=module[,module]. " +
						"reactor.plan.view is intentionally separate from reactor.view so planning never narrows the build."
				)
			}
			val targets = parseCsvList(rawTargets).distinct()
			val mode = config.value("reactor.plan.mode", ReactorViewPlanner.MODE_DEPENDENCIES).trim()
			missingProjectDependencies(moduleDirs, moduleDirs.map { it.name }.toSet())
				.forEach { logger.warn("reactorViewPlan: missing project dependency {}", it) }
			val plan = planReactorModules(moduleDirs, rawTargets, targets, mode)
			val output = resolvePath(rootDir, config.value("reactor.plan.output", "build/reactor-view-plan.json"))
			output.parentFile.mkdirs()
			output.writeText(plan.toJson())
			logger.lifecycle("Reactor plan written to {}", output.absolutePath)
			logger.lifecycle("Plan hash: {}; modules: {}", plan.planHash, plan.modules.joinToString(", "))
		}
	}
}

tasks.register("auditBuildSystem") {
	group = "verification"
	description = "Audit task to verify the health of reactor with all modules."
	val gradleVer = gradle.gradleVersion
	val catalogExt = project.extensions.getByType<VersionCatalogsExtension>()
	val modules = project.getReactorModules().sortedBy { it.name }

	doLast {
		println("\n--- Build System Audit Result ---")
		println("Active Gradle Version: $gradleVer")
		val libs = catalogExt.find("libs")
		if (libs.isPresent && libs.get().libraryAliases.isNotEmpty()) {
			println("[OK] 'libs' Catalog: Resolved (${libs.get().libraryAliases.size} libraries)")
		} else {
			println("[ERROR] 'libs' Catalog: Missing or Invalid in the current context")
		}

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

tasks.register("generateManifest") {
	group = "versioning"
	description = "Captures the precise Git state of all submodules."
	val rootName = project.rootProject.name
	val manifestDir = project.file(reactorValue(ReactorConfig.KEY_MANIFEST_DIR, ReactorConfig.DEFAULT_MANIFEST_DIR))
	val tracked = project.trackedGitModules().sortedBy { it.name }

	doLast {
		val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
		val manifestFile = File(manifestDir, "manifest-$timestamp.toml")
		val doc = TomlDocument.create()
			.comment("$rootName Manifest")
			.comment("Created: ${LocalDateTime.now()}")
		tracked.forEach { dir ->
			val repo = GitRepo(dir)
			doc.section(dir.name)
				.set("branch", repo.branch() ?: "detached")
				.set("commit", repo.requireHeadSha())
		}
		doc.writeTo(manifestFile)
		println("[OK] Manifest created: ${manifestFile.path}")
	}
}

applyReactorExtensions("root")
registerReactorProfiles(isRoot = true)
configureReactorBinaryDependencies()
