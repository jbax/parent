package org.jbax

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.plugins.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.bundling.*
import org.gradle.api.tasks.compile.*
import org.gradle.api.tasks.javadoc.*
import org.gradle.external.javadoc.*
import org.gradle.jvm.toolchain.*
import java.io.*

internal fun JavaToolchainService.launcherFor(jdk: Int) = launcherFor { languageVersion.set(JavaLanguageVersion.of(jdk)) }

/// Standard Java library, toolchain, JPMS, JMH, Javadoc, archive reproducibility, and docs/release conventions.
class JavaConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		pluginManager.apply("java-library")

		val latestJdk = latestJdk()
		val targetJdk = targetJdk()
		val currentJvmMajor = JavaVersion.current().majorVersion.toIntOrNull() ?: latestJdk
		val toolchains = extensions.getByType(JavaToolchainService::class.java)
		val sourceSets = extensions.getByType(SourceSetContainer::class.java)
		val latestToolchainSpec: Action<JavaToolchainSpec> = Action { languageVersion.set(JavaLanguageVersion.of(latestJdk)) }

		extensions.configure(JavaPluginExtension::class.java) {
			toolchain(latestToolchainSpec)
			withSourcesJar()
			withJavadocJar()
			modularity.inferModulePath.set(true)
		}

		fun declarableConfig(name: String): Configuration = configurations.maybeCreate(name).apply {
			isCanBeResolved = false
			isCanBeConsumed = false
		}

		fun extendConfig(name: String, vararg parents: Configuration) {
			configurations.named(name) { extendsFrom(*parents) }
		}

		val optionalImplCfg = declarableConfig(ReactorConfig.CONFIG_OPTIONAL_IMPLEMENTATION)
		val optionalApiCfg = declarableConfig(ReactorConfig.CONFIG_OPTIONAL_API)
		val bomPlatformCfg = declarableConfig(ReactorConfig.CONFIG_BOM_PLATFORM)
		extendConfig("compileOnly", optionalImplCfg, bomPlatformCfg)
		extendConfig("compileOnlyApi", optionalApiCfg)
		extendConfig("testImplementation", optionalImplCfg, optionalApiCfg, bomPlatformCfg)
		listOf("implementation", "annotationProcessor", "testAnnotationProcessor").forEach { extendConfig(it, bomPlatformCfg) }

		fun wireTestFrameworkDependencies(implConfig: String, runtimeConfig: String?) {
			when (testFrameworkKind()) {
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

		val config = getReactorConfig()
		if (file("src/jmh").isDirectory && config.boolean(ReactorConfig.KEY_JMH_ENABLED, true)) {
			val extendTestClasspath = config.boolean(ReactorConfig.KEY_JMH_EXTEND_TEST_CLASSPATH, false)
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
			tasks.register("jmh", JavaExec::class.java) {
				group = "benchmark"
				description = "Runs JMH benchmarks from src/jmh (-PjmhIncludes=<regex>, -PjmhArgs=<args>)."
				mainClass.set("org.openjdk.jmh.Main")
				classpath = jmhSourceSet.runtimeClasspath
				if (targetJdk < latestJdk) javaLauncher.set(toolchains.launcherFor(targetJdk))
				val includes = prop("jmhIncludes")
				val extraArgs = parseWhitespaceArgs(prop("jmhArgs").orEmpty())
				args(buildList {
					if (includes != null) add(includes)
					addAll(extraArgs)
				})
			}
		}

		val configuredCompilerArgs = config.whitespaceArgs(ReactorConfig.KEY_JAVA_COMPILER_ARGS)
		val javadocStrict = config.boolean(ReactorConfig.KEY_JAVADOC_STRICT, true)

		/// Apply configured `reactor.java.compiler.args` and target older bytecode/API levels for backports.
		tasks.withType(JavaCompile::class.java).configureEach {
			if (configuredCompilerArgs.isNotEmpty()) options.compilerArgs.addAll(configuredCompilerArgs)
			if (targetJdk < latestJdk) options.release.set(targetJdk)
		}

		plugins.withId("groovy") {
			tasks.withType(GroovyCompile::class.java).configureEach {
				sourceCompatibility = targetJdk.toString()
				targetCompatibility = targetJdk.toString()
				if (targetJdk != currentJvmMajor || targetJdk < latestJdk) {
					javaLauncher.set(toolchains.launcherFor(targetJdk))
				}
			}
		}

		plugins.withId("org.jetbrains.kotlin.jvm") {
			extensions.findByName("kotlin")?.let { configureKotlinJvmToolchain(it, targetJdk) }
		}

		tasks.withType(Javadoc::class.java).configureEach {
			isFailOnError = javadocStrict
			javadocTool.set(toolchains.javadocToolFor(latestToolchainSpec))
			val snippetDir = file(ReactorConfig.DIR_TEST_JAVA)
			val doc = options as StandardJavadocDocletOptions
			doc.addStringOption("Xdoclint:none", "-quiet")
			if (snippetDir.isDirectory) doc.addStringOption("-snippet-path", snippetDir.absolutePath)
			listOf("apiNote:a:API Note:", "implSpec:a:Implementation Requirements:", "implNote:a:Implementation Note:").forEach { doc.addStringOption("tag", it) }
		}

		tasks.withType(AbstractArchiveTask::class.java).configureEach {
			isPreserveFileTimestamps = false
			isReproducibleFileOrder = true
		}

		tasks.withType(org.gradle.jvm.tasks.Jar::class.java).configureEach {
			manifest { attributes(mapOf("Implementation-Title" to project.name, "Implementation-Version" to project.version)) }
		}

		val moduleExt = reactorModuleExtension()

		tasks.named("jar", org.gradle.jvm.tasks.Jar::class.java).configure {
			val hasModuleInfo = layout.projectDirectory.file(ReactorConfig.FILE_MODULE_INFO).asFile.isFile
			val autoMode = config.automaticModuleNameMode()
			val derivedAutoName = if (!hasModuleInfo && autoMode == "auto") deriveAutomaticModuleName(config, project.name) else ""
			val automaticModuleName = if (hasModuleInfo) providers.provider { "" }
			else moduleExt.automaticModuleName.map { it.trimmedOrNull() ?: derivedAutoName }.orElse(derivedAutoName)
			inputs.property("automaticModuleName", automaticModuleName)
			doFirst {
				automaticModuleName.get().trimmedOrNull()?.let { manifest.attributes(mapOf("Automatic-Module-Name" to it)) }
			}
		}

		val forceModulePathEnabled = moduleExt.forceModulePath

		registerRenderDocsTask()
		registerGenerateApiCatalogTask()
		registerPrepareReleaseTask(isRoot = false)

		val apConfig = configurations.named("annotationProcessor")
		val processResourcesTask = tasks.named("processResources")
		val moduleName = project.name
		val emptyCompileFiles = objects.fileCollection()
		tasks.named("compileJava", JavaCompile::class.java).configure {
			dependsOn(apConfig.map { if (it.allDependencies.isNotEmpty()) listOf(processResourcesTask) else emptyList() })
			moveClasspathToModulePath(forceModulePathEnabled, { classpath.files }, { classpath = emptyCompileFiles }) { jars ->
				logger.lifecycle("  [$moduleName] forcing ${jars.size} JARs onto Module Path...")
				options.compilerArgs.addAll(listOf("--module-path", jars.joinToString(File.pathSeparator)))
			}
		}

		val emptyJavadocFiles = objects.fileCollection()
		tasks.named("javadoc", Javadoc::class.java).configure {
			moveClasspathToModulePath(forceModulePathEnabled, { classpath.files }, { classpath = emptyJavadocFiles }) { jars ->
				(options as? StandardJavadocDocletOptions)?.modulePath = jars.toList()
			}
		}
	}
}
