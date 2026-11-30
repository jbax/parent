package org.jbax

import com.github.jengelman.gradle.plugins.shadow.tasks.*
import org.gradle.api.tasks.bundling.*
import org.gradle.external.javadoc.*
import java.util.zip.*

plugins {
	id("com.gradleup.shadow")
	`java-library`
}

val projectPathNamespace = project.name.replace("-", ".")
val reactorBasePackage = getReactorConfig().value(ReactorConfig.KEY_BASE_PACKAGE, ReactorConfig.DEFAULT_BASE_PACKAGE)
val shadedBase = if (projectPathNamespace.endsWith(".shaded")) "$reactorBasePackage.$projectPathNamespace" else "$reactorBasePackage.$projectPathNamespace.shaded"
val licenseNames = setOf("LICENSE", "LICENSE.TXT", "NOTICE", "NOTICE.TXT")

class ShadeEmbedSpec(val jar: File, val relocations: List<Pair<String, String>>, val libName: String)

fun packagesInJar(jar: File): Set<String> = mutableSetOf<String>().also { packages ->
	ZipFile(jar).use { zip ->
		zip.entries().asSequence()
			.filter { !it.isDirectory && it.name.endsWith(".class") && !it.name.endsWith("module-info.class") }
			.forEach { entry ->
				val slash = entry.name.lastIndexOf('/')
				if (slash > 0) packages.add(entry.name.substring(0, slash).replace('/', '.'))
			}
	}
}

/// Evaluates `ext["shade"]` after module build script configuration.
afterEvaluate {
	if (!project.extraBoolean("shade")) return@afterEvaluate
	val copyDeps = tasks.register<Copy>("copyDeps") {
		from(configurations.runtimeClasspath)
		into(layout.buildDirectory.dir("deps"))
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	tasks.register<ShadowJar>("postShadeJar") {
		dependsOn("jar", copyDeps)
		from(project.provider { layout.buildDirectory.file("libs/${project.name}-${project.version}.jar") })
		from(layout.buildDirectory.dir("deps"))
		configurations = emptyList()

		val shadeSuffix = project.artifactIdSuffix()
		val explicitName = project.extraString("shadedJarName")
		archiveFileName.set(
			when {
				explicitName != null && shadeSuffix.isEmpty() -> explicitName
				explicitName != null -> explicitName.removeSuffix(".jar") + shadeSuffix + ".jar"
				else -> "${project.name}$shadeSuffix-shaded.jar"
			}
		)

		mergeServiceFiles()
		manifest {
			val attrs = mutableMapOf<String, Any>("Implementation-Title" to project.name)
			project.extraString("mainClass")?.let { attrs["Main-Class"] = it }
			project.extraString("agentClass")?.let {
				attrs["Agent-Class"] = it
				attrs["Can-Retransform-Classes"] = project.extra.has("canRetransform")
				attrs["Can-Redefine-Classes"] = project.extra.has("canRedefine")
			}
			attributes(attrs)
		}

		val mainSourceFiles = project.extensions.getByType<SourceSetContainer>()["main"].allSource
		val shadeTargets = listOfNotNull(project.extraString("agentClass"), project.extraString("mainClass"))
		val depsDir = layout.buildDirectory.dir("deps")
		val relocationPrefix = project.extraString("relocationPrefix") ?: projectPathNamespace
		inputs.property("relocationTarget", "$reactorBasePackage.$relocationPrefix")
		doFirst {
			shadeTargets.forEach { className ->
				val path = className.replace(".", "/") + ".java"
				if (mainSourceFiles.none { it.path.endsWith(path) }) {
					throw GradleException("BUILD FAILURE: Shading target class [$className] not found in sources.")
				}
			}

			val libsToShade = mutableSetOf<String>()
			depsDir.get().asFile.listFiles()?.filter { it.extension == "jar" }?.forEach { depFile ->
				val commonPrefix = findCommonPackagePrefix(packagesInJar(depFile))
				if (commonPrefix.isNotEmpty() && !commonPrefix.startsWith(reactorBasePackage)) {
					libsToShade.add(commonPrefix)
				}
			}

			libsToShade.forEach { lib -> relocate(lib, "$reactorBasePackage.$relocationPrefix.shaded.${lib.substringAfterLast(".")}") }
		}
	}

	tasks.named("build") { dependsOn("postShadeJar") }
}

/// Non-JPMS jars to relocate into this module: `dependencies { shadeEmbed(libs.foo) }`.
val shadeEmbed = configurations.create("shadeEmbed") {
	isCanBeConsumed = false
	isCanBeResolved = true
	isTransitive = false
}

afterEvaluate {
	if (shadeEmbed.dependencies.isEmpty()) return@afterEvaluate

	val specs = shadeEmbed.files.filter { it.extension == "jar" }.map { jar ->
		val roots = relocationRoots(packagesInJar(jar))
		if (roots.isEmpty()) throw GradleException("shadeEmbed: no packages found in ${jar.name}")
		if (roots.any { it.startsWith(reactorBasePackage) }) throw GradleException("shadeEmbed: refusing to relocate $roots from ${jar.name}")
		val libName = if (roots.size == 1) roots.first().substringAfterLast(".") else jarLibraryName(jar).replace("-", ".")
		val relocations = roots.map { from ->
			from to if (roots.size == 1) "$shadedBase.$libName" else "$shadedBase.$libName.${from.substringAfterLast('.')}"
		}
		logger.lifecycle("  [${project.name}] shadeEmbed ${jar.name}: ${relocations.joinToString { "${it.first} -> ${it.second}" }}")
		ShadeEmbedSpec(jar, relocations, libName)
	}
	if (specs.isEmpty()) throw GradleException("shadeEmbed is declared but resolved to no jars")

	val relocatedJar = layout.buildDirectory.file("shade-embed/relocated.jar")
	val classesDir = layout.buildDirectory.dir("generated/shade-embed-classes")
	val licenseDir = layout.buildDirectory.dir("generated/shade-embed-licenses")
	val moduleName = jpmsModuleName(projectDir)

	val relocateTask = tasks.register<ShadowJar>("relocateShadeEmbed") {
		group = "build"
		description = "Relocates shadeEmbed jars into $shadedBase.*"
		configurations = emptyList()
		inputs.property(
			"relocations",
			specs.joinToString(";") { spec -> spec.relocations.joinToString(",") { "${it.first}->${it.second}" } }
		)
		specs.forEach { spec ->
			from(zipTree(spec.jar))
			spec.relocations.forEach { (from, to) -> relocate(from, to) }
		}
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
			val out = licenseDir.get().asFile
			specs.forEach { spec ->
				val libDir = out.resolve("META-INF/licenses/${spec.libName}").apply { mkdirs() }
				libDir.resolve("RELOCATION.txt").writeText(spec.relocations.joinToString("\n") { "${it.first} -> ${it.second}" } + "\n")
				ZipFile(spec.jar).use { zip ->
					zip.entries().asSequence()
						.filter { !it.isDirectory && it.name.substringAfterLast('/').uppercase() in licenseNames }
						.forEach { entry ->
							zip.getInputStream(entry).use { input ->
								libDir.resolve(entry.name.substringAfterLast('/')).outputStream().use { input.copyTo(it) }
							}
						}
				}
			}
		}
	}

	val unpackTask = tasks.register<Copy>("unpackShadeEmbed") {
		dependsOn(relocateTask, writeLicenses)
		from(provider { zipTree(relocatedJar.get().asFile) })
		from(licenseDir)
		into(classesDir)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	val mainSourceSet = sourceSets.getByName("main")
	val compileJavaTask = tasks.named<JavaCompile>("compileJava")
	val patchArg = moduleName?.let { "$it=${classesDir.get().asFile.absolutePath}" }

	compileJavaTask.configure {
		destinationDirectory.set(layout.buildDirectory.dir("tmp/compileJava/main"))
		dependsOn(unpackTask)
		inputs.dir(classesDir)
		if (patchArg != null) options.compilerArgs.addAll(listOf("--patch-module", patchArg)) else classpath += files(classesDir)
	}

	val embedTask = tasks.register<Sync>("embedShadeEmbed") {
		group = "build"
		description = "Assembles javac output and relocated shadeEmbed classes into the main classes directory"
		from(compileJavaTask)
		from(unpackTask)
		into(mainSourceSet.java.destinationDirectory)
		duplicatesStrategy = DuplicatesStrategy.EXCLUDE
	}

	mainSourceSet.compiledBy(embedTask)
	tasks.named(mainSourceSet.classesTaskName) { dependsOn(embedTask) }

	tasks.named<Javadoc>("javadoc").configure {
		dependsOn(unpackTask)
		if (patchArg != null) (options as StandardJavadocDocletOptions).addStringOption("-patch-module", patchArg) else classpath += files(classesDir)
	}
}

fun Configuration.replaceOutgoingWith(archive: TaskProvider<out AbstractArchiveTask>) {
	outgoing.artifacts.clear()
	outgoing.artifact(archive)
	outgoing.variants.configureEach {
		artifacts.clear()
		artifact(archive)
	}
}

/// Third-party jars that become this module's published artifact with original packages preserved.
val shadeBundle = configurations.create("shadeBundle") {
	isCanBeConsumed = false
	isCanBeResolved = true
}

afterEvaluate {
	if (shadeBundle.dependencies.isEmpty()) return@afterEvaluate

	val bundledGroups = shadeBundle.dependencies.mapNotNull { it.group }.toSet()
	if (bundledGroups.isEmpty()) throw GradleException("shadeBundle: dependencies have no group ids")

	val automaticModuleName = project.extraString("automaticModuleName") ?: "$reactorBasePackage.$projectPathNamespace"
	val seen = mutableSetOf<String>()
	shadeBundle.incoming.resolutionResult.allComponents.forEach { component ->
		val id = component.moduleVersion ?: return@forEach
		if (id.group in bundledGroups || id.name.endsWith("-bom") || id.version.isBlank() || id.version == "unspecified") return@forEach
		val key = "${id.group}:${id.name}"
		if (seen.add(key)) dependencies.add("implementation", "$key:${id.version}")
	}

	tasks.named<Jar>("jar") { enabled = false }

	val shadow = tasks.named<ShadowJar>("shadowJar")
	shadow.configure {
		archiveClassifier.set("")
		configurations = listOf(shadeBundle)
		mergeServiceFiles()
		file("src/main/resources").takeIf { it.exists() }?.let { from(it) }
		dependencies {
			bundledGroups.forEach { group -> include(dependency("$group:.*:.*")) }
		}
		manifest { attributes("Automatic-Module-Name" to automaticModuleName) }
	}

	configurations.named("apiElements") { replaceOutgoingWith(shadow) }
	configurations.named("runtimeElements") { replaceOutgoingWith(shadow) }
	tasks.named("assemble") { dependsOn(shadow) }
	logger.lifecycle("  [${project.name}] shadeBundle groups=${bundledGroups.joinToString()} module=$automaticModuleName")
}
