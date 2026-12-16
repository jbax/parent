package org.jbax

import com.github.spotbugs.snom.*
import de.aaschmid.gradle.plugins.cpd.*
import org.gradle.api.*
import org.gradle.api.tasks.*

/// Lazy SpotBugs and direct CPD static analysis task registration.
class StaticAnalysisConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project): Unit = with(project) {
		val spotbugsRequested = isExplicitStaticAnalysisRequested("spotbugs")
		if (isStaticAnalysisPluginNeeded("spotbugs")) {
			pluginManager.apply("com.github.spotbugs")
			extensions.configure(SpotBugsExtension::class.java) {
				ignoreFailures.set(true)
				showStackTraces.set(true)
				showProgress.set(true)
			}
			tasks.withType(SpotBugsTask::class.java).configureEach {
				onlyIf { spotbugsRequested }
				reports {
					create("xml") { required.set(true) }
					create("html") { required.set(true) }
				}
			}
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
		val cpdRequested = isExplicitStaticAnalysisRequested("cpd")
		val cpdReportsDir = layout.buildDirectory.dir("reports/cpd")
		val mainAllJava = extensions.getByType(SourceSetContainer::class.java).named("main").map { it.allJava }

		/// Register `Cpd` directly instead of applying `org.danilopianini.cpd`, whose `taskGraph.whenReady` hook
		/// warns across every unrelated subproject whenever any task name ends with `check` (such as `quickcheck`).
		tasks.register("cpdCheck", Cpd::class.java) {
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
			onlyIf { cpdRequested }
			doFirst {
				if (configuredCpdMinTokens == null) failMissingSetting(ReactorConfig.KEY_CPD_MIN_TOKENS, "cpdCheck", "${ReactorConfig.KEY_CPD_MIN_TOKENS}=15", "-P${ReactorConfig.KEY_CPD_MIN_TOKENS}=15")
			}
			setSource(mainAllJava)
		}
	}
}
