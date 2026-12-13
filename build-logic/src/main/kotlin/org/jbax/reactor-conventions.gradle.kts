package org.jbax

import org.gradle.testing.jacoco.plugins.*

plugins {
	id("jacoco-report-aggregation")
}

dependencies {
	subprojects.forEach { sub ->
		sub.plugins.withId("java") { jacocoAggregation(project(sub.path)) }
	}
}

extensions.configure<ReportingExtension> {
	reports { register("jacocoRootReport", JacocoCoverageReport::class.java) { testSuiteName.set("test") } }
}

registerRenderDocsTask()
registerPrepareReleaseTask(isRoot = true)

val config = project.getReactorConfig()
val modulesRoot = project.reactorModulesRoot()
val ignored = project.reactorIgnoredDirs()

tasks.register<InitializeModuleTask>("initializeModule") {
	group = "build"
	description = "Scaffolds a new reactor module."
	rootDir = project.rootDir
	modulesDir = modulesRoot
	basePackage = config.basePackage
	testFramework = project.testFrameworkKind().id
}

tasks.register<CouplingReportTask>("analyzeCoupling") {
	group = "verification"
	description = "Generates the Kotlin/JPMS coupling report."
	rootDir = project.rootDir
	modulesDir = modulesRoot
	ignoredDirs = ignored
	basePackage = config.basePackage
	reactorNameValue = config.baseReactorName
}

tasks.register<CouplingUiTask>("couplingUi") {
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

tasks.register<PublicExportTask>("publicExport") {
	group = "build"
	description = "Exports an OSS module without tests, Git metadata, or generated output."
	rootDir.set(project.rootDir)
	reactorModules.from(project.getReactorModules())
	reactorRootDir.set(modulesRoot)
	checkDocs.set(config.boolean(ReactorConfig.KEY_EXPORT_CHECK_DOCS))
	ignoredDirs.set(ignored)
	templatesRelativeDir.set(config.docsTemplatesDir)
	outputRelativeDir.set(config.docsOutputDir)
	moduleVersions.set(publicExportVersions)
	propertiesMap.set(project.collectDocProperties())
	linkMode.set(config.docsLinkMode)
	scmBaseUrl.set(config.scmUrl)
	scmBranch.set(config.docsScmBranch)
}

registerReactorRootTasks()
applyReactorExtensions("root")
registerReactorProfiles(isRoot = true)
configureReactorBinaryDependencies()
