package org.jbax

import org.gradle.api.*
import org.gradle.api.reporting.*
import org.gradle.testing.jacoco.plugins.*

/// Root reactor conventions: docs, release prep, scaffolding, coupling reports, public export, root tasks, profiles, and lazy JaCoCo aggregation.
class ReactorConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		if (isJacocoPluginNeeded()) {
			pluginManager.apply("jacoco-report-aggregation")
			subprojects.forEach { sub ->
				sub.plugins.withId("java") {
					if (sub.getReactorConfig().boolean(ReactorConfig.KEY_JACOCO_ENABLED, true)) {
						dependencies.add("jacocoAggregation", dependencies.project(mapOf("path" to sub.path)))
					}
				}
			}
			extensions.configure(ReportingExtension::class.java) {
				reports {
					register("jacocoRootReport", JacocoCoverageReport::class.java) { testSuiteName.set("test") }
				}
			}
		}

		registerRenderDocsTask()
		registerPrepareReleaseTask(isRoot = true)

		val config = getReactorConfig()
		val modulesRoot = reactorModulesRoot()
		val ignored = reactorIgnoredDirs()

		tasks.register("initializeModule", InitializeModuleTask::class.java) {
			group = "build"
			description = "Scaffolds a new reactor module."
			rootDir.set(project.rootDir)
			modulesDir.set(modulesRoot)
			basePackage.set(config.basePackage)
			testFramework.set(testFrameworkKind().id)
		}

		tasks.register("analyzeCoupling", CouplingReportTask::class.java) {
			group = "verification"
			description = "Generates the Kotlin/JPMS coupling report."
			rootDir = project.rootDir
			modulesDir = modulesRoot
			ignoredDirs = ignored
			basePackage = config.basePackage
			reactorNameValue = config.baseReactorName
		}

		tasks.register("couplingUi", CouplingUiTask::class.java) {
			group = "verification"
			description = "Serves the coupling viewer on loopback."
			dependsOn("analyzeCoupling")
			rootDir = project.rootDir
			port = config.trimmed(ReactorConfig.KEY_COUPLING_UI_PORT)
		}

		val publicExportVersions = objects.mapProperty(String::class.java, String::class.java)
		gradle.projectsEvaluated {
			publicExportVersions.set(subprojects.associate { it.name to it.version.toString() })
			publicExportVersions.finalizeValue()
		}

		tasks.register("publicExport", PublicExportTask::class.java) {
			group = "build"
			description = "Exports an OSS module without tests, Git metadata, or generated output."
			rootDir.set(project.rootDir)
			reactorModules.from(provider { getReactorModules() })
			reactorRootDir.set(modulesRoot)
			checkDocs.set(config.boolean(ReactorConfig.KEY_EXPORT_CHECK_DOCS))
			ignoredDirs.set(ignored)
			templatesRelativeDir.set(config.docsTemplatesDir)
			outputRelativeDir.set(config.docsOutputDir)
			moduleVersions.set(publicExportVersions)
			propertiesMap.set(collectDocProperties())
			linkMode.set(config.docsLinkMode)
			scmBaseUrl.set(config.scmUrl)
			scmBranch.set(config.docsScmBranch)
		}

		registerReactorRootTasks()
		applyReactorExtensions("root")
		registerReactorProfiles(isRoot = true)
		configureReactorBinaryDependencies()
	}
}
