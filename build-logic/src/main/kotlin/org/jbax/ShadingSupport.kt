package org.jbax

import com.github.jengelman.gradle.plugins.shadow.tasks.*
import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.compile.*
import org.gradle.api.tasks.javadoc.*
import org.gradle.external.javadoc.*
import org.gradle.jvm.tasks.*
import java.io.*
import java.util.zip.*

private val SHADE_LICENSE_NAMES = setOf("LICENSE", "LICENSE.TXT", "NOTICE", "NOTICE.TXT")

private class ShadeEmbedSpec(val jar: File, val relocations: List<Pair<String, String>>, val libName: String) {
	fun formatRelocations(separator: String = ", ", arrow: String = " -> "): String =
		relocations.joinToString(separator) { "${it.first}$arrow${it.second}" }
}

/// Wires `postShadeJar` (when `ext["shade"] = true`), `shadeEmbed`, and `shadeBundle` for this module.
internal fun Project.configureReactorShading() {
	val projectPathNamespace = name.replace("-", ".")
	val reactorBasePackage = getReactorConfig().basePackage
	val shadedBase = if (projectPathNamespace.endsWith(".shaded")) "$reactorBasePackage.$projectPathNamespace" else "$reactorBasePackage.$projectPathNamespace.shaded"

	val shadeEmbed = configurations.create("shadeEmbed") { isCanBeConsumed = false; isCanBeResolved = true; isTransitive = false }
	val shadeBundle = configurations.create("shadeBundle") { isCanBeConsumed = false; isCanBeResolved = true }

	afterEvaluate {
		if (extraBoolean("shade")) configurePostShadeJar(reactorBasePackage, projectPathNamespace)
		if (shadeEmbed.dependencies.isNotEmpty()) configureShadeEmbed(shadeEmbed, reactorBasePackage, shadedBase)
		if (shadeBundle.dependencies.isNotEmpty()) configureShadeBundle(shadeBundle, reactorBasePackage, projectPathNamespace)
	}
}

private fun Project.mainSourceSet(): SourceSet = extensions.getByType(SourceSetContainer::class.java).getByName("main")

private fun Project.configurePostShadeJar(reactorBasePackage: String, projectPathNamespace: String) {
	val depsDir = layout.buildDirectory.dir("deps")
	val copyDeps = tasks.register("copyDeps", Copy::class.java) {
		from(configurations.getByName("runtimeClasspath"))
		into(depsDir)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}
	val extra = extensions.extraProperties
	tasks.register("postShadeJar", ShadowJar::class.java) {
		dependsOn("jar", copyDeps)
		from(provider { layout.buildDirectory.file("libs/${project.name}-${project.version}.jar") })
		from(depsDir)
		configurations.set(emptyList())

		val shadeSuffix = artifactIdSuffix()
		val explicitName = extraString("shadedJarName")
		archiveFileName.set(when {
			explicitName != null && shadeSuffix.isEmpty() -> explicitName
			explicitName != null -> explicitName.removeSuffix(".jar") + shadeSuffix + ".jar"
			else -> "${project.name}$shadeSuffix-shaded.jar"
		})

		mergeServiceFiles()
		manifest {
			val attrs = mutableMapOf<String, Any>("Implementation-Title" to project.name)
			extraString("mainClass")?.let { attrs["Main-Class"] = it }
			extraString("agentClass")?.let {
				attrs["Agent-Class"] = it
				attrs["Can-Retransform-Classes"] = extra.has("canRetransform")
				attrs["Can-Redefine-Classes"] = extra.has("canRedefine")
			}
			attributes(attrs)
		}

		val mainSourceFiles = project.mainSourceSet().allSource
		val shadeTargets = listOfNotNull(extraString("agentClass"), extraString("mainClass"))
		val relocationPrefix = extraString("relocationPrefix") ?: projectPathNamespace
		inputs.property("relocationTarget", "$reactorBasePackage.$relocationPrefix")
		doFirst {
			shadeTargets.forEach { className ->
				val path = className.replace(".", "/") + ".java"
				if (mainSourceFiles.none { it.path.endsWith(path) }) fail("BUILD FAILURE: Shading target class [$className] not found in sources.")
			}
			val libsToShade = mutableSetOf<String>()
			depsDir.file.childFiles.filter { it.extension == "jar" }.forEach { depFile ->
				val commonPrefix = findCommonPackagePrefix(packagesInJar(depFile))
				if (commonPrefix.isNotEmpty() && !commonPrefix.startsWith(reactorBasePackage)) libsToShade.add(commonPrefix)
			}
			libsToShade.forEach { lib -> relocate(lib, "$reactorBasePackage.$relocationPrefix.shaded.${lib.substringAfterLast(".")}") }
		}
	}
	tasks.named("build") { dependsOn("postShadeJar") }
}

private fun Project.configureShadeEmbed(shadeEmbed: Configuration, reactorBasePackage: String, shadedBase: String) {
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
		specs.forEach { spec -> from(zipTree(spec.jar)); spec.relocations.forEach { (from, to) -> relocate(from, to) } }
		exclude("META-INF/**", "module-info.class")
		archiveClassifier.set("")
		archiveFileName.set("relocated.jar")
		destinationDirectory.set(layout.buildDirectory.dir("shade-embed"))
	}

	val writeLicenses = tasks.register("writeShadeEmbedLicenses") {
		group = "build"
		description = "Copies LICENSE/NOTICE from shadeEmbed jars and records relocations"
		outputs.dir(licenseDir)
		doLast {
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

	val unpackTask = tasks.register("unpackShadeEmbed", Copy::class.java) {
		dependsOn(relocateTask, writeLicenses)
		from(provider { zipTree(relocatedJar.file) })
		from(licenseDir)
		into(classesDir)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	val mainSourceSet = mainSourceSet()
	val compileJavaTask = tasks.named("compileJava", JavaCompile::class.java)
	val patchArg = moduleName?.let { "$it=${classesDir.file.absolutePath}" }

	compileJavaTask.configure {
		destinationDirectory.set(layout.buildDirectory.dir("tmp/compileJava/main"))
		dependsOn(unpackTask)
		inputs.dir(classesDir)
		if (patchArg != null) options.compilerArgs.addAll(listOf("--patch-module", patchArg)) else classpath += files(classesDir)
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
		if (patchArg != null) (options as StandardJavadocDocletOptions).addStringOption("-patch-module", patchArg) else classpath += files(classesDir)
	}
}

private fun Project.configureShadeBundle(shadeBundle: Configuration, reactorBasePackage: String, projectPathNamespace: String) {
	val bundledGroups = shadeBundle.dependencies.mapNotNull { it.group }.toSet()
	if (bundledGroups.isEmpty()) fail("shadeBundle: dependencies have no group ids")

	val automaticModuleName = extraString("automaticModuleName") ?: "$reactorBasePackage.$projectPathNamespace"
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

/// Applies `com.gradleup.shadow`, `java-library`, and reactor shading conventions.
class ShadingConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		pluginManager.apply("com.gradleup.shadow")
		pluginManager.apply("java-library")
		configureReactorShading()
	}
}
