package org.jbax

import com.github.spotbugs.snom.*
import de.aaschmid.gradle.plugins.cpd.*
import org.gradle.api.tasks.*

plugins {
	id("com.github.spotbugs")
	id("org.danilopianini.cpd")
}

spotbugs {
	ignoreFailures.set(true)
	showStackTraces.set(true)
	showProgress.set(true)
}

fun isExplicitStaticAnalysisRequested(keyword: String): Boolean {
	if (gradle.startParameter.taskNames.any { it.contains(keyword, ignoreCase = true) }) return true
	val activeProfile = resolveActiveProfileForProject(project) ?: return false
	return activeProfile.expandedRunTasks().any { it.contains(keyword, ignoreCase = true) }
}

tasks.withType<SpotBugsTask>().configureEach {
	onlyIf { isExplicitStaticAnalysisRequested("spotbugs") }
	reports {
		create("xml") { required.set(true) }
		create("html") { required.set(true) }
	}
}

val configuredCpdMinTokens = cpdMinimumTokenCountOrNull()

cpd {
	language = "java"
	toolVersion = versionStr("libs", "pmd")
	isIgnoreFailures = true
	isFailOnError = false
	isFailOnViolation = false
	if (configuredCpdMinTokens != null) minimumTokenCount = configuredCpdMinTokens
}

tasks.named<Cpd>("cpdCheck") {
	group = "verification"
	description = "Copy/paste detection (CPD) for this module's main sources."
	ignoreFailures = true
	failOnError = false
	failOnViolation = false
	if (configuredCpdMinTokens != null) minimumTokenCount = configuredCpdMinTokens
	ignoreIdentifiers = false
	ignoreLiterals = true
	ignoreAnnotations = true
	reports {
		xml.required.set(true)
		text.required.set(true)
	}
	onlyIf { isExplicitStaticAnalysisRequested("cpd") }
	doFirst {
		if (configuredCpdMinTokens == null) {
			throw GradleException(
				"Missing required setting '${ReactorConfig.KEY_CPD_MIN_TOKENS}' for cpdCheck. " +
					"Configure it in gradle/reactor.properties (e.g. ${ReactorConfig.KEY_CPD_MIN_TOKENS}=15) or pass -P${ReactorConfig.KEY_CPD_MIN_TOKENS}=15."
			)
		}
	}
	setSource(project.extensions.getByType<SourceSetContainer>().named("main").map { it.allJava })
}
