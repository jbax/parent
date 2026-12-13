package org.jbax

import com.github.spotbugs.snom.*
import de.aaschmid.gradle.plugins.cpd.*
import org.gradle.api.tasks.*

plugins {
	id("com.github.spotbugs")
}

spotbugs {
	ignoreFailures.set(true)
	showStackTraces.set(true)
	showProgress.set(true)
}

tasks.withType<SpotBugsTask>().configureEach {
	onlyIf { isExplicitStaticAnalysisRequested("spotbugs") }
	reports { create("xml") { required.set(true) }; create("html") { required.set(true) } }
}

val cpdClasspath = configurations.create("cpd") {
	description = "The CPD libraries used for copy/paste detection."
	isCanBeConsumed = false
	isCanBeResolved = true
	defaultDependencies {
		add(project.dependencies.create("net.sourceforge.pmd:pmd-dist:${versionStrOrDefault(ReactorConfig.CATALOG_LIBS, "pmd", ReactorConfig.DEFAULT_PMD_VERSION)}"))
	}
}

val configuredCpdMinTokens = cpdMinimumTokenCountOrNull()
val cpdReportsDir = layout.buildDirectory.dir("reports/cpd")

/// Register the `Cpd` task directly instead of applying `org.danilopianini.cpd`, whose `taskGraph.whenReady` hook
/// warns across every unrelated subproject whenever any task name ends with `check` (such as `quickcheck`).
tasks.register<Cpd>("cpdCheck") {
	group = "verification"
	description = "Copy/paste detection (CPD) for this module's main sources."
	pmdClasspath = cpdClasspath
	language = "java"
	encoding = "UTF-8"
	ignoreFailures = true
	failOnError = false
	failOnViolation = false
	ignoreIdentifiers = false
	ignoreLiterals = true
	ignoreAnnotations = true
	skipDuplicateFiles = false
	skipBlocks = true
	skipBlocksPattern = "#if 0|#endif"
	minimumTokenCount = configuredCpdMinTokens ?: 50
	reports {
		xml.required.set(true)
		text.required.set(true)
		csv.required.set(false)
		vs.required.set(false)
		all { outputLocation.set(cpdReportsDir.map { it.file("cpdCheck.$name") }) }
	}
	onlyIf { isExplicitStaticAnalysisRequested("cpd") }
	doFirst {
		if (configuredCpdMinTokens == null) failMissingSetting(ReactorConfig.KEY_CPD_MIN_TOKENS, "cpdCheck", "${ReactorConfig.KEY_CPD_MIN_TOKENS}=15", "-P${ReactorConfig.KEY_CPD_MIN_TOKENS}=15")
	}
	setSource(project.extensions.getByType<SourceSetContainer>().named("main").map { it.allJava })
}
