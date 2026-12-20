package org.jbax

import com.github.spotbugs.snom.*
import de.aaschmid.gradle.plugins.cpd.*
import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.specs.*
import org.gradle.api.tasks.*
import java.io.*

internal val DEFAULT_JMH_SOURCE_EXCLUDES = listOf("**/jmh_generated/**", "**/*_jmhType*.java")
internal val DEFAULT_JMH_CLASS_EXCLUDES = listOf("**/jmh_generated/**", "**/*_jmhType*.class", "org/openjdk/jmh/**")
internal val DEFAULT_JMH_AGENT_EXCLUDES = listOf("*.jmh_generated.*", "*_jmhType*", "org.openjdk.jmh.*")

private val PACKAGE_DECL_REGEX = Regex("""^\s*package\s+([A-Za-z_][\w.]*)\s*;""")

/// Collects internal class path stems (`pkg/Outer`) for every generated `.java` file under `generatedDir`.
internal fun collectGeneratedClassStems(generatedDir: File): Set<String> {
	if (!generatedDir.isDirectory) return emptySet()
	val stems = LinkedHashSet<String>()
	generatedDir.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { javaFile ->
		val pkg = javaFile.useLines(Charsets.UTF_8) { lines ->
			lines.take(40).firstNotNullOfOrNull { PACKAGE_DECL_REGEX.find(it)?.groupValues?.get(1) }
		}
		val base = javaFile.nameWithoutExtension
		stems += if (pkg.isNullOrEmpty()) base else "${pkg.replace('.', '/')}/$base"
	}
	return stems
}

/// Configuration-cache-safe `FileTreeElement` spec excluding compiled `.class` files whose source lives under `generatedDir`.
private class GeneratedClassExcludeSpec(private val generatedDir: File) : Spec<FileTreeElement> {
	@Transient private var excludedStems: Set<String>? = null

	private fun stems(): Set<String> = excludedStems ?: collectGeneratedClassStems(generatedDir).also { excludedStems = it }

	override fun isSatisfiedBy(element: FileTreeElement): Boolean {
		if (element.isDirectory) return false
		val rel = element.relativePath.pathString
		if (!rel.endsWith(".class")) return false
		val stems = stems()
		if (stems.isEmpty()) return false
		return rel.removeSuffix(".class").substringBefore('$') in stems
	}
}

/// Filters `baseClasses` to drop JMH/generated classes and `extraExcludes` while preserving task dependencies and CC safety.
internal fun filterAnalyzedClasses(baseClasses: FileCollection, generatedDir: File, excludeGlobs: List<String>): FileCollection =
	baseClasses.asFileTree.matching {
		include("**/*.class")
		excludeGlobs.forEach(::exclude)
		exclude(GeneratedClassExcludeSpec(generatedDir))
	}

/// Normalizes a user JaCoCo exclude pattern into dot-delimited class-name glob syntax for `JacocoTaskExtension.excludes`.
internal fun toJacocoAgentExclude(pattern: String): String {
	var p = pattern.trim().replace('\\', '/')
	if (p.endsWith(".class")) p = p.removeSuffix(".class")
	if (p.endsWith("/**")) p = p.removeSuffix("/**") + ".*"
	p = p.replace("**/", "*.")
	return p.replace('/', '.')
}

/// Normalizes a user JaCoCo exclude pattern into slash-delimited file glob syntax for `JacocoReport.classDirectories`.
internal fun toJacocoReportExclude(pattern: String): String {
	val p = pattern.trim().replace('\\', '/')
	if ('/' in p || p.endsWith(".class")) return p
	val normalized = p.replace('.', '/')
	return when {
		normalized.endsWith("/*") -> normalized.removeSuffix("/*") + "/**"
		normalized.endsWith("*") -> "$normalized.class"
		else -> "$normalized.class"
	}
}

/// True when `file` equals or resides inside `dir`.
internal fun isPathInsideDir(file: File, dir: File): Boolean =
	file.toPath().toAbsolutePath().normalize().startsWith(dir.toPath().toAbsolutePath().normalize())

/// Lazy SpotBugs and direct CPD static analysis task registration with automatic JMH and generated-code exclusions.
class StaticAnalysisConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project): Unit = with(project) {
		val config = getReactorConfig()
		val generatedDirFile = layout.buildDirectory.dir("generated").get().asFile
		val spotbugsRequested = isExplicitStaticAnalysisRequested("spotbugs")
		val spotbugsEnabled = config.boolean(ReactorConfig.KEY_SPOTBUGS_ENABLED, true)
		val spotbugsExcludes = DEFAULT_JMH_CLASS_EXCLUDES + config.csvList(ReactorConfig.KEY_SPOTBUGS_EXCLUDES)
		if (isStaticAnalysisPluginNeeded("spotbugs")) {
			pluginManager.apply("com.github.spotbugs")
			extensions.configure(SpotBugsExtension::class.java) {
				ignoreFailures.set(true)
				showStackTraces.set(true)
				showProgress.set(true)
			}
			tasks.withType(SpotBugsTask::class.java).configureEach {
				val isJmhTask = name.equals("spotbugsJmh", ignoreCase = true)
				onlyIf { spotbugsRequested && spotbugsEnabled && !isJmhTask }
				if (!isJmhTask) {
					classes = filterAnalyzedClasses(classDirs, generatedDirFile, spotbugsExcludes)
				}
				reports {
					listOf("xml", "html").forEach { create(it) { required.set(true) } }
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

		val cpdEnabled = config.boolean(ReactorConfig.KEY_CPD_ENABLED, true)
		val configuredCpdMinTokens = cpdMinimumTokenCountOrNull()
		val cpdIgnoreLiterals = config.boolean(ReactorConfig.KEY_CPD_IGNORE_LITERALS, true)
		val cpdExcludes = DEFAULT_JMH_SOURCE_EXCLUDES + config.csvList(ReactorConfig.KEY_CPD_EXCLUDES)
		val cpdRequested = isExplicitStaticAnalysisRequested("cpd")
		val cpdReportsDir = layout.buildDirectory.dir("reports/cpd")
		val mainHandWrittenJava = extensions.getByType(SourceSetContainer::class.java).named("main").map { ss ->
			ss.allJava.srcDirs.filter { !isPathInsideDir(it, generatedDirFile) }
		}

		/// Register `Cpd` directly instead of applying `org.danilopianini.cpd`, whose `taskGraph.whenReady` hook
		/// warns across every unrelated subproject whenever any task name ends with `check` (such as `quickcheck`).
		tasks.register("cpdCheck", Cpd::class.java) {
			group = "verification"
			description = "Copy/paste detection (CPD) for this module's hand-written main sources."
			pmdClasspath = cpdClasspath
			language = "java"
			encoding = "UTF-8"
			ignoreFailures = true
			failOnError = false
			failOnViolation = false
			ignoreIdentifiers = false
			ignoreLiterals = cpdIgnoreLiterals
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
			onlyIf { cpdRequested && cpdEnabled }
			doFirst {
				if (configuredCpdMinTokens == null) failMissingSetting(ReactorConfig.KEY_CPD_MIN_TOKENS, "cpdCheck", "${ReactorConfig.KEY_CPD_MIN_TOKENS}=15", "-P${ReactorConfig.KEY_CPD_MIN_TOKENS}=15")
			}
			setSource(mainHandWrittenJava)
			include("**/*.java")
			cpdExcludes.forEach(::exclude)
		}
	}
}
