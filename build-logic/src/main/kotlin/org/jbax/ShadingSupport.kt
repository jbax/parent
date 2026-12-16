package org.jbax

import com.github.jengelman.gradle.plugins.shadow.tasks.*
import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.compile.*
import org.gradle.api.tasks.javadoc.*
import org.gradle.external.javadoc.*
import org.gradle.jvm.tasks.*
import java.io.*
import java.util.zip.*

private val SHADE_LICENSE_NAMES = setOf("LICENSE", "LICENSE.TXT", "NOTICE", "NOTICE.TXT")
private val JAR_LIBRARY_VERSION_REGEX = Regex("(?i)-\\d+(?:\\.\\d+)*(?:[.-][A-Za-z0-9]+)*\\.jar$")

/// Finds the longest shared package prefix across `packages`.
fun findCommonPackagePrefix(packages: Set<String>): String {
	if (packages.isEmpty()) return ""
	var prefix = packages.first()
	for (pkg in packages) {
		while (!pkg.startsWith(prefix)) {
			prefix = prefix.substringBeforeLast(".", "")
			if (prefix.isEmpty()) break
		}
	}
	return prefix
}

/// Shortest owned packages covering `packages` so unrelated JDK roots are never relocated.
fun relocationRoots(packages: Set<String>): Set<String> {
	val roots = mutableSetOf<String>()
	for (pkg in packages.sortedBy { it.length }) {
		if (roots.none { pkg == it || pkg.startsWith("$it.") }) roots.add(pkg)
	}
	return roots
}

fun jarLibraryName(jar: File): String = jar.name.replace(JAR_LIBRARY_VERSION_REGEX, "")

/// Package names of all `.class` entries inside `jar` (excluding `module-info`).
fun packagesInJar(jar: File): Set<String> = mutableSetOf<String>().also { packages ->
	ZipFile(jar).use { zip ->
		zip.entries().asSequence()
			.filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.endsWith("module-info.class") && !it.name.startsWith("META-INF/") }
			.forEach { entry ->
				val slash = entry.name.lastIndexOf('/')
				if (slash > 0) packages.add(entry.name.substring(0, slash).replace('/', '.'))
			}
	}
}

private data class ShadeEmbedSpec(val jar: File, val relocations: List<Pair<String, String>>, val libName: String) : Serializable {
	fun formatRelocations(separator: String = ", ", arrow: String = " -> "): String =
		relocations.joinToString(separator) { "${it.first}$arrow${it.second}" }
}

private fun configurePostShadeRelocation(
	task: ShadowJar,
	shadeTargets: List<String>,
	mainSourceFiles: FileCollection,
	runtimeFiles: FileCollection,
	reactorBasePackage: String,
	relocationPrefix: String
) {
	task.doFirst {
		shadeTargets.forEach { className ->
			val path = className.replace(".", "/") + ".java"
			if (mainSourceFiles.none { it.path.endsWith(path) }) fail("BUILD FAILURE: Shading target class [$className] not found in sources.")
		}
		val libsToShade = mutableSetOf<String>()
		runtimeFiles.files.filter { it.isFile && it.extension == "jar" }.forEach { depFile ->
			val commonPrefix = findCommonPackagePrefix(packagesInJar(depFile))
			if (commonPrefix.isNotEmpty() && !commonPrefix.startsWith(reactorBasePackage)) libsToShade.add(commonPrefix)
		}
		val shadow = this as ShadowJar
		libsToShade.forEach { lib -> shadow.relocate(lib, "$reactorBasePackage.$relocationPrefix.shaded.${lib.substringAfterLast(".")}") }
	}
}

private fun configureShadeEmbedLicenseAction(task: Task, licenseDir: Provider<Directory>, specs: List<ShadeEmbedSpec>) {
	task.doLast {
		val out = licenseDir.file
		specs.forEach { spec ->
			val libDir = (out / "META-INF/licenses/${spec.libName}").ensureDir()
			(libDir / "RELOCATION.txt").writeUtf8(spec.formatRelocations("\n") + "\n")
			ZipFile(spec.jar).use { zip ->
				zip.entries().asSequence()
					.filter { !it.isDirectory && it.name.substringAfterLast('/').uppercase() in SHADE_LICENSE_NAMES }
					.forEach { entry ->
						zip.getInputStream(entry).use { input -> (libDir / entry.name.substringAfterLast('/')).outputStream().use { input.copyTo(it) } }
					}
			}
		}
	}
}

/// Wires `postShadeJar` (when `ext["shade"] = true`), `shadeEmbed`, and `shadeBundle` for this module.
internal fun Project.configureReactorShading(archiveOps: ArchiveOperations) {
	val projectPathNamespace = name.replace("-", ".")
	val reactorBasePackage = getReactorConfig().basePackage
	val shadedBase = if (projectPathNamespace.endsWith(".shaded")) "$reactorBasePackage.$projectPathNamespace" else "$reactorBasePackage.$projectPathNamespace.shaded"

	val shadeEmbed = configurations.create("shadeEmbed") { isCanBeConsumed = false; isCanBeResolved = true; isTransitive = false }
	val shadeBundle = configurations.create("shadeBundle") { isCanBeConsumed = false; isCanBeResolved = true }

	val moduleExt = reactorModuleExtension()
	afterEvaluate {
		if (moduleExt.shade.get()) configurePostShadeJar(archiveOps, reactorBasePackage, projectPathNamespace)
		if (shadeEmbed.dependencies.isNotEmpty()) configureShadeEmbed(archiveOps, shadeEmbed, reactorBasePackage, shadedBase)
		if (shadeBundle.dependencies.isNotEmpty()) configureShadeBundle(shadeBundle, reactorBasePackage, projectPathNamespace)
	}
}

private fun Project.mainSourceSet(): SourceSet = extensions.getByType(SourceSetContainer::class.java).getByName("main")

private fun Project.configurePostShadeJar(archiveOps: ArchiveOperations, reactorBasePackage: String, projectPathNamespace: String) {
	val jarTask = tasks.named("jar", Jar::class.java)
	val runtimeClasspath = configurations.named("runtimeClasspath")
	val moduleExt = reactorModuleExtension()
	val mainSourceFiles: FileCollection = objects.fileCollection().from(mainSourceSet().allSource)
	val runtimeFiles: FileCollection = objects.fileCollection().from(runtimeClasspath)
	val shadeTargets = listOfNotNull(moduleExt.agentClass.orNull.trimmedOrNull(), moduleExt.mainClass.orNull.trimmedOrNull())
	val relocationPrefix = moduleExt.relocationPrefix.orNull.trimmedOrNull() ?: projectPathNamespace
	val shadeSuffix = artifactIdSuffix()
	val explicitName = moduleExt.shadedJarName.orNull.trimmedOrNull()
	val moduleName = project.name
	val mainClassAttr = moduleExt.mainClass.orNull.trimmedOrNull()
	val agentClassAttr = moduleExt.agentClass.orNull.trimmedOrNull()
	val canRetransformAttr = moduleExt.canRetransform.get()
	val canRedefineAttr = moduleExt.canRedefine.get()

	tasks.register("postShadeJar", ShadowJar::class.java) {
		dependsOn(jarTask)
		from(jarTask.map { archiveOps.zipTree(it.archiveFile) })
		configurations.set(listOf(runtimeClasspath.get()))

		archiveFileName.set(when {
			explicitName != null && shadeSuffix.isEmpty() -> explicitName
			explicitName != null -> explicitName.removeSuffix(".jar") + shadeSuffix + ".jar"
			else -> "$moduleName$shadeSuffix-shaded.jar"
		})

		mergeServiceFiles()
		manifest {
			val attrs = mutableMapOf<String, Any>("Implementation-Title" to moduleName)
			mainClassAttr?.let { attrs["Main-Class"] = it }
			agentClassAttr?.let {
				attrs["Agent-Class"] = it
				attrs["Can-Retransform-Classes"] = canRetransformAttr
				attrs["Can-Redefine-Classes"] = canRedefineAttr
			}
			attributes(attrs)
		}

		inputs.property("relocationTarget", "$reactorBasePackage.$relocationPrefix")
		configurePostShadeRelocation(this, shadeTargets, mainSourceFiles, runtimeFiles, reactorBasePackage, relocationPrefix)
	}
	tasks.named("build") { dependsOn("postShadeJar") }
}

private fun Project.configureShadeEmbed(archiveOps: ArchiveOperations, shadeEmbed: Configuration, reactorBasePackage: String, shadedBase: String) {
	val specs = shadeEmbed.files.filter { it.extension == "jar" }.map { jar ->
		val roots = relocationRoots(packagesInJar(jar))
		if (roots.isEmpty()) fail("shadeEmbed: no packages found in ${jar.name}")
		if (roots.any { it.startsWith(reactorBasePackage) }) fail("shadeEmbed: refusing to relocate $roots from ${jar.name}")
		val libName = if (roots.size == 1) roots.first().substringAfterLast(".") else jarLibraryName(jar).replace("-", ".")
		val relocations = roots.map { from -> from to if (roots.size == 1) "$shadedBase.$libName" else "$shadedBase.$libName.${from.substringAfterLast('.')}" }
		ShadeEmbedSpec(jar, relocations, libName).also { spec ->
			logger.lifecycle("  [${project.name}] shadeEmbed ${jar.name}: ${spec.formatRelocations()}")
		}
	}
	if (specs.isEmpty()) fail("shadeEmbed is declared but resolved to no jars")

	val relocatedJar = layout.buildDirectory.file("shade-embed/relocated.jar")
	val classesDir = layout.buildDirectory.dir("generated/shade-embed-classes")
	val licenseDir = layout.buildDirectory.dir("generated/shade-embed-licenses")
	val moduleName = jpmsModuleName(projectDir)

	val relocateTask = tasks.register("relocateShadeEmbed", ShadowJar::class.java) {
		group = "build"
		description = "Relocates shadeEmbed jars into $shadedBase.*"
		configurations.set(emptyList())
		inputs.property("relocations", specs.joinToString(";") { it.formatRelocations(",", "->") })
		specs.forEach { spec -> from(archiveOps.zipTree(spec.jar)); spec.relocations.forEach { (from, to) -> relocate(from, to) } }
		exclude("META-INF/**", "module-info.class")
		archiveClassifier.set("")
		archiveFileName.set("relocated.jar")
		destinationDirectory.set(layout.buildDirectory.dir("shade-embed"))
	}

	val writeLicenses = tasks.register("writeShadeEmbedLicenses") {
		group = "build"
		description = "Copies LICENSE/NOTICE from shadeEmbed jars and records relocations"
		outputs.dir(licenseDir)
		configureShadeEmbedLicenseAction(this, licenseDir, specs)
	}

	val unpackTask = tasks.register("unpackShadeEmbed", Copy::class.java) {
		dependsOn(relocateTask, writeLicenses)
		from(relocatedJar.map { archiveOps.zipTree(it) })
		from(licenseDir)
		into(classesDir)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	val mainSourceSet = mainSourceSet()
	val compileJavaTask = tasks.named("compileJava", JavaCompile::class.java)
	val patchArg = moduleName?.let { "$it=${classesDir.file.absolutePath}" }
	val classesFiles = objects.fileCollection().from(classesDir)

	compileJavaTask.configure {
		destinationDirectory.set(layout.buildDirectory.dir("tmp/compileJava/main"))
		dependsOn(unpackTask)
		inputs.dir(classesDir)
		if (patchArg != null) options.compilerArgs.addAll(listOf("--patch-module", patchArg)) else classpath += classesFiles
	}

	val embedTask = tasks.register("embedShadeEmbed", Sync::class.java) {
		group = "build"
		description = "Assembles javac output and relocated shadeEmbed classes into the main classes directory"
		from(compileJavaTask)
		from(unpackTask)
		into(mainSourceSet.java.destinationDirectory)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	mainSourceSet.compiledBy(embedTask)
	tasks.named(mainSourceSet.classesTaskName) { dependsOn(embedTask) }

	tasks.named("javadoc", Javadoc::class.java).configure {
		dependsOn(unpackTask)
		if (patchArg != null) (options as StandardJavadocDocletOptions).addStringOption("-patch-module", patchArg) else classpath += classesFiles
	}
}

private fun Project.configureShadeBundle(shadeBundle: Configuration, reactorBasePackage: String, projectPathNamespace: String) {
	val bundledGroups = shadeBundle.dependencies.mapNotNull { it.group }.toSet()
	if (bundledGroups.isEmpty()) fail("shadeBundle: dependencies have no group ids")

	pluginManager.apply("com.gradleup.shadow")
	val automaticModuleName = reactorModuleExtension().automaticModuleName.orNull.trimmedOrNull() ?: "$reactorBasePackage.$projectPathNamespace"
	val seen = mutableSetOf<String>()
	shadeBundle.incoming.resolutionResult.allComponents.forEach { component ->
		val id = component.moduleVersion ?: return@forEach
		if (id.group in bundledGroups || id.name.endsWith("-bom") || id.version.isBlank() || id.version == "unspecified") return@forEach
		val key = "${id.group}:${id.name}"
		if (seen.add(key)) dependencies.add("implementation", "$key:${id.version}")
	}

	tasks.named("jar", Jar::class.java) { enabled = false }

	val shadow = tasks.named("shadowJar", ShadowJar::class.java)
	shadow.configure {
		archiveClassifier.set("")
		configurations.set(listOf(shadeBundle))
		mergeServiceFiles()
		file("src/main/resources").takeIf { it.exists() }?.let { from(it) }
		dependencies { bundledGroups.forEach { group -> include(dependency("$group:.*:.*")) } }
		manifest { attributes(mapOf("Automatic-Module-Name" to automaticModuleName)) }
	}

	configurations.named("apiElements") { replaceOutgoingWith(shadow) }
	configurations.named("runtimeElements") { replaceOutgoingWith(shadow) }
	tasks.named("assemble") { dependsOn(shadow) }
	logger.lifecycle("  [${project.name}] shadeBundle groups=${bundledGroups.joinToString()} module=$automaticModuleName")
}

/// Applies `java-library` and reactor shading conventions, activating `com.gradleup.shadow` lazily only when `shadeBundle` is used.
class ShadingConventionsPlugin @javax.inject.Inject constructor(private val archiveOps: ArchiveOperations) : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		pluginManager.apply("java-library")
		configureReactorShading(archiveOps)
	}
}
