package org.jbax

import org.gradle.api.tasks.bundling.*
import org.gradle.api.tasks.compile.*
import org.gradle.jvm.tasks.*
import java.io.*

plugins {
	`java-library`
}

val latestJdk = project.latestJdk()
val targetJdk = project.targetJdk()
val currentJvmMajor = JavaVersion.current().majorVersion.toIntOrNull() ?: latestJdk

val latestToolchainSpec: JavaToolchainSpec.() -> Unit = { languageVersion = JavaLanguageVersion.of(latestJdk) }

java {
	toolchain(latestToolchainSpec)
	withSourcesJar()
	withJavadocJar()
	modularity.inferModulePath = true
}

fun declarableConfig(name: String): Configuration = configurations.maybeCreate(name).apply {
	isCanBeResolved = false
	isCanBeConsumed = false
}

fun extendConfig(name: String, vararg parents: Configuration) {
	configurations.named(name) { extendsFrom(*parents) }
}

fun javaLauncherFor(jdk: Int) = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(jdk) }

val optionalImplCfg = declarableConfig(ReactorConfig.CONFIG_OPTIONAL_IMPLEMENTATION)
val optionalApiCfg = declarableConfig(ReactorConfig.CONFIG_OPTIONAL_API)
val bomPlatformCfg = declarableConfig(ReactorConfig.CONFIG_BOM_PLATFORM)
extendConfig("compileOnly", optionalImplCfg, bomPlatformCfg)
extendConfig("compileOnlyApi", optionalApiCfg)
extendConfig("testImplementation", optionalImplCfg, optionalApiCfg, bomPlatformCfg)
listOf("implementation", "annotationProcessor", "testAnnotationProcessor").forEach { extendConfig(it, bomPlatformCfg) }

fun wireTestFrameworkDependencies(implConfig: String, runtimeConfig: String?) {
	when (project.testFrameworkKind()) {
		TestFramework.TESTNG -> dependencies.addProvider(implConfig, library("testng"))
		TestFramework.JUNIT -> {
			getCatalog(ReactorConfig.CATALOG_LIBS).findLibrary("junit-bom").ifPresent { dependencies.addProvider(implConfig, dependencies.platform(it)) }
			dependencies.addProvider(implConfig, library("junit-jupiter"))
			if (runtimeConfig != null) dependencies.addProvider(runtimeConfig, library("junit-platform-launcher"))
		}
		TestFramework.NONE -> {}
	}
}

wireTestFrameworkDependencies("testImplementation", "testRuntimeOnly")
applyConfiguredDependencies(ReactorConfig.KEY_DEPS_API, "api")
applyConfiguredDependencies(ReactorConfig.KEY_DEPS_IMPLEMENTATION, "implementation")
applyConfiguredDependencies(ReactorConfig.KEY_DEPS_COMPILE_ONLY, "compileOnly")
applyConfiguredDependencies(ReactorConfig.KEY_DEPS_TEST_IMPLEMENTATION, "testImplementation")
applyConfiguredDependencies(ReactorConfig.KEY_DEPS_TEST_RUNTIME_ONLY, "testRuntimeOnly")

if (file("src/testFixtures").isDirectory) pluginManager.apply("java-test-fixtures")
if (file("src/main/groovy").isDirectory || file("src/test/groovy").isDirectory) pluginManager.apply("groovy")

plugins.withId("java-test-fixtures") {
	extendConfig("testFixturesImplementation", bomPlatformCfg)
	wireTestFrameworkDependencies("testFixturesImplementation", null)
	applyConfiguredDependencies(ReactorConfig.KEY_DEPS_IMPLEMENTATION, "testFixturesImplementation")
	applyConfiguredDependencies(ReactorConfig.KEY_DEPS_COMPILE_ONLY, "testFixturesCompileOnly")
	applyConfiguredDependencies(ReactorConfig.KEY_DEPS_TEST_IMPLEMENTATION, "testFixturesImplementation")
	applyConfiguredDependencies(ReactorConfig.KEY_DEPS_TEST_RUNTIME_ONLY, "testFixturesRuntimeOnly")
}

if (file("src/jmh").isDirectory && getReactorConfig().boolean(ReactorConfig.KEY_JMH_ENABLED, true)) {
	val extendTestClasspath = getReactorConfig().boolean(ReactorConfig.KEY_JMH_EXTEND_TEST_CLASSPATH, false)
	val mainSourceSet = sourceSets.named("main").get()
	val testSourceSet = sourceSets.named("test").get()
	val jmhSourceSet = sourceSets.create("jmh") {
		compileClasspath += mainSourceSet.output
		runtimeClasspath += mainSourceSet.output
		if (extendTestClasspath) {
			compileClasspath += testSourceSet.output
			runtimeClasspath += testSourceSet.output
		}
	}
	listOf("implementation" to "testImplementation", "runtimeOnly" to "testRuntimeOnly").forEach { (mainCfg, testCfg) ->
		val targetCfg = "jmh${mainCfg.replaceFirstChar { it.uppercase() }}"
		val parents = if (extendTestClasspath) arrayOf(configurations.getByName(mainCfg), configurations.getByName(testCfg)) else arrayOf(configurations.getByName(mainCfg))
		extendConfig(targetCfg, *parents)
	}
	extendConfig("jmhCompileOnly", configurations.getByName("compileOnly"))
	val jmhVersion = versionStrOrDefault(ReactorConfig.CATALOG_LIBS, "jmh", ReactorConfig.DEFAULT_JMH_VERSION)
	dependencies.add("jmhImplementation", "org.openjdk.jmh:jmh-core:$jmhVersion")
	dependencies.add("jmhAnnotationProcessor", "org.openjdk.jmh:jmh-generator-annprocess:$jmhVersion")
	tasks.register<JavaExec>("jmh") {
		group = "benchmark"
		description = "Runs JMH benchmarks from src/jmh (-PjmhIncludes=<regex>, -PjmhArgs=<args>)."
		mainClass.set("org.openjdk.jmh.Main")
		classpath = jmhSourceSet.runtimeClasspath
		if (targetJdk < latestJdk) javaLauncher.set(javaLauncherFor(targetJdk))
		val includes = prop("jmhIncludes")
		val extraArgs = parseWhitespaceArgs(prop("jmhArgs").orEmpty())
		args(buildList {
			if (includes != null) add(includes)
			addAll(extraArgs)
		})
	}
}

val configuredCompilerArgs = parseWhitespaceArgs(getReactorConfig().value(ReactorConfig.KEY_JAVA_COMPILER_ARGS))
val javadocStrict = getReactorConfig().boolean(ReactorConfig.KEY_JAVADOC_STRICT, true)

/// Apply configured `reactor.java.compiler.args` and target older bytecode/API levels for backports.
tasks.withType<JavaCompile>().configureEach {
	if (configuredCompilerArgs.isNotEmpty()) options.compilerArgs.addAll(configuredCompilerArgs)
	if (targetJdk < latestJdk) options.release.set(targetJdk)
}

plugins.withId("groovy") {
	tasks.withType<GroovyCompile>().configureEach {
		sourceCompatibility = targetJdk.toString()
		targetCompatibility = targetJdk.toString()
		if (targetJdk != currentJvmMajor || targetJdk < latestJdk) {
			javaLauncher.set(javaLauncherFor(targetJdk))
		}
	}
}

plugins.withId("org.jetbrains.kotlin.jvm") {
	extensions.findByName("kotlin")?.let { kotlinExt ->
		val jvmToolchainMethod = kotlinExt.javaClass.methods.firstOrNull { m ->
			m.name == "jvmToolchain" && m.parameterCount == 1 && (m.parameterTypes[0] == Int::class.javaPrimitiveType || m.parameterTypes[0] == Int::class.javaObjectType)
		}
		jvmToolchainMethod?.invoke(kotlinExt, targetJdk)
	}
}

tasks.withType<Javadoc>().configureEach {
	isFailOnError = javadocStrict
	javadocTool.set(javaToolchains.javadocToolFor(latestToolchainSpec))
	val snippetDir = file(ReactorConfig.DIR_TEST_JAVA)
	val doc = options as StandardJavadocDocletOptions
	doc.addStringOption("Xdoclint:none", "-quiet")
	if (snippetDir.isDirectory) doc.addStringOption("-snippet-path", snippetDir.absolutePath)
	listOf("apiNote:a:API Note:", "implSpec:a:Implementation Requirements:", "implNote:a:Implementation Note:").forEach { doc.addStringOption("tag", it) }
}

tasks.withType<AbstractArchiveTask>().configureEach {
	isPreserveFileTimestamps = false
	isReproducibleFileOrder = true
}

tasks.withType<Jar>().configureEach {
	manifest { attributes("Implementation-Title" to project.name, "Implementation-Version" to project.version) }
}

tasks.named<Jar>("jar").configure {
	val hasModuleInfo = project.layout.projectDirectory.file(ReactorConfig.FILE_MODULE_INFO).asFile.isFile
	val autoMode = project.getReactorConfig().automaticModuleNameMode()
	val automaticModuleName = project.provider {
		if (hasModuleInfo) ""
		else project.extraString("automaticModuleName").trimmedOrNull()
			?: if (autoMode == "auto") deriveAutomaticModuleName(project.getReactorConfig(), project.name) else ""
	}
	inputs.property("automaticModuleName", automaticModuleName)
	doFirst {
		automaticModuleName.get().trimmedOrNull()?.let { manifest.attributes(mapOf("Automatic-Module-Name" to it)) }
	}
}

/// Forces all dependencies from the classpath to the module path when `ext["forceModulePath"] = true`.
val forceModulePathEnabled = project.provider { project.extraBoolean("forceModulePath") }

registerRenderDocsTask()
registerPrepareReleaseTask(isRoot = false)

tasks.named<JavaCompile>("compileJava").configure {
	dependsOn(provider {
		if (configurations.getByName("annotationProcessor").allDependencies.isNotEmpty()) listOf(tasks.named("processResources"))
		else emptyList()
	})
	val moduleName = project.name
	val emptyFiles = objects.fileCollection()
	moveClasspathToModulePath(forceModulePathEnabled, { classpath.files }, { classpath = emptyFiles }) { jars ->
		logger.lifecycle("  [$moduleName] forcing ${jars.size} JARs onto Module Path...")
		options.compilerArgs.addAll(listOf("--module-path", jars.joinToString(File.pathSeparator)))
	}
}

tasks.named<Javadoc>("javadoc").configure {
	val emptyFiles = objects.fileCollection()
	moveClasspathToModulePath(forceModulePathEnabled, { classpath.files }, { classpath = emptyFiles }) { jars ->
		(options as? StandardJavadocDocletOptions)?.modulePath = jars.toList()
	}
}
