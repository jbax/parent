package org.jbax

import org.gradle.api.tasks.compile.*
import org.gradle.jvm.tasks.*

plugins {
	`java-library`
}

val latestJdk = project.latestJdk()
val targetJdk = project.targetJdk()

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(latestJdk)
	}
	withSourcesJar()
	withJavadocJar()
	modularity.inferModulePath = true
}

dependencies {
	when (project.testFrameworkKind()) {
		TestFramework.TESTNG -> testImplementation(library("testng"))
		TestFramework.JUNIT -> {
			testImplementation(library("junit-jupiter"))
			testRuntimeOnly(library("junit-platform-launcher"))
		}
		TestFramework.NONE -> {}
	}
}

val configuredCompilerArgs = parseWhitespaceArgs(getReactorConfig().rawValue(ReactorConfig.KEY_JAVA_COMPILER_ARGS).orEmpty())

/// Apply configured `reactor.java.compiler.args` and target older bytecode/API levels for backports.
tasks.withType<JavaCompile>().configureEach {
	if (configuredCompilerArgs.isNotEmpty()) options.compilerArgs.addAll(configuredCompilerArgs)
	if (targetJdk < latestJdk) options.release.set(targetJdk)
}

tasks.withType<Javadoc>().configureEach {
	isFailOnError = true
	javadocTool.set(javaToolchains.javadocToolFor { languageVersion = JavaLanguageVersion.of(latestJdk) })
	val snippetDir = file(ReactorConfig.DIR_TEST_JAVA)
	val doc = options as StandardJavadocDocletOptions
	doc.addStringOption("Xdoclint:none", "-quiet")
	if (snippetDir.isDirectory) doc.addStringOption("-snippet-path", snippetDir.absolutePath)
	listOf("apiNote:a:API Note:", "implSpec:a:Implementation Requirements:", "implNote:a:Implementation Note:")
		.forEach { doc.addStringOption("tag", it) }
}

tasks.withType<Jar>().configureEach {
	manifest {
		attributes("Implementation-Title" to project.name, "Implementation-Version" to project.version)
	}
}

/// Forces all dependencies from the classpath to the module path when `ext["forceModulePath"] = true`.
val forceModulePathEnabled = project.provider { project.extraBoolean("forceModulePath") }

registerRenderDocsTask()
registerPrepareReleaseTask(isRoot = false)

fun Task.moveClasspathToModulePath(
	enabled: Boolean,
	getClasspath: () -> Set<File>,
	clearClasspath: () -> Unit,
	applyJars: (Set<File>) -> Unit
) {
	doFirst {
		if (!enabled) return@doFirst
		val allJars = getClasspath()
		if (allJars.isEmpty()) return@doFirst
		applyJars(allJars)
		clearClasspath()
	}
}

tasks.named<JavaCompile>("compileJava").configure {
	val moduleName = project.name
	val emptyFiles = objects.fileCollection()
	moveClasspathToModulePath(forceModulePathEnabled.get(), { classpath.files }, { classpath = emptyFiles }) { jars ->
		logger.lifecycle("  [$moduleName] forcing ${jars.size} JARs onto Module Path...")
		options.compilerArgs.addAll(listOf("--module-path", jars.joinToString(File.pathSeparator)))
	}
}

tasks.named<Javadoc>("javadoc").configure {
	val emptyFiles = objects.fileCollection()
	moveClasspathToModulePath(forceModulePathEnabled.get(), { classpath.files }, { classpath = emptyFiles }) { jars ->
		(options as? StandardJavadocDocletOptions)?.modulePath = jars.toList()
	}
}
