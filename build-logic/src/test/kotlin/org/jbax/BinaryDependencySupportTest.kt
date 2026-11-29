package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.jar.*

class BinaryDependencySupportTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `version comparator orders numeric segments and prefers unqualified releases`() {
		assertTrue(compareReactorVersions("1.0.100", "1.0.99") > 0)
		assertTrue(compareReactorVersions("2.0.0", "1.9.999") > 0)
		assertTrue(compareReactorVersions("1.0.5", "1.0.5-2611271430") > 0)
		assertTrue(compareReactorVersions("1.0.5", "1.0.5-2611271548-rules-r2") > 0)
		assertTrue(isWorktreeQualifiedVersion("1.0.5-2611271430"))
		assertTrue(isWorktreeQualifiedVersion("1.0.5-2611271548-rules-r2"))
		assertFalse(isWorktreeQualifiedVersion("1.0.5"))
	}

	@Test
	fun `binary spec parser supports wildcards, pinned versions, and exclusions`() {
		val spec = parseBinaryDepSpec("*, !mid, core:1.0.5")
		assertTrue(spec.wildcard)
		assertEquals("1.0.5", spec.requestedVersion("core"))
		assertTrue(spec.includes("core", setOf("app")))
		assertTrue(spec.includes("other", setOf("app")))
		assertFalse(spec.includes("mid", setOf("app")))
		assertFalse(spec.includes("app", setOf("app")))
	}

	private fun createMultiModuleReactor(name: String, withTestArtifacts: Boolean = true): File {
		val root = File(tempDir, name).apply { mkdirs() }
		File(root, "gradle/libs.versions.toml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				[versions]
				java = "27"
				pmd = "7.26.0"
				spotbugs = "4.9.8"
				jacoco = "0.8.14"
				junit = "5.11.4"

				[libraries]
				junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit" }
				junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version = "1.11.4" }
				""".trimIndent() + "\n"
			)
		}
		File(root, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(root, "gradle/reactor.properties").writeText(
			"""
			reactor.name=bin-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=junit
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.cpd.min-tokens=15
			reactor.release.tag.format=v{version}
			reactor.release.prepare.tasks=test
			reactor.release.prepare.tasks.root=
			reactor.version.initial=1.0.0
			""".trimIndent() + "\n"
		)
		File(root, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "bin-lab"
			plugins { id("org.jbax.reactor-view") }
			dependencyResolutionManagement {
				repositories { mavenCentral() }
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			""".trimIndent() + "\n"
		)
		File(root, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")

		val coreDir = File(root, "modules/core").apply { mkdirs() }
		File(coreDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.internal-conventions") }
			ext["isOss"] = true
			ext["buildTestJar"] = true
			""".trimIndent() + "\n"
		)
		File(coreDir, "src/main/java/module-info.java").apply {
			parentFile.mkdirs()
			writeText("module org.example.core { exports org.example.core; }\n")
		}
		File(coreDir, "src/main/java/org/example/core/CoreVal.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.core;
				public final class CoreVal {
					public static String value() { return "core-v1"; }
				}
				""".trimIndent() + "\n"
			)
		}
		File(coreDir, "src/test/java/org/example/core/CoreTestHelper.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.core;
				public final class CoreTestHelper {
					public static String helper() { return "helper-ok"; }
				}
				""".trimIndent() + "\n"
			)
		}

		val midDir = File(root, "modules/mid").apply { mkdirs() }
		File(midDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.internal-conventions") }
			ext["isOss"] = true
			dependencies { api(project(":core")) }
			""".trimIndent() + "\n"
		)
		File(midDir, "src/main/java/module-info.java").apply {
			parentFile.mkdirs()
			writeText("module org.example.mid { requires transitive org.example.core; exports org.example.mid; }\n")
		}
		File(midDir, "src/main/java/org/example/mid/MidVal.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.mid;
				import org.example.core.*;
				public final class MidVal {
					public static String wrapped() { return "mid:" + CoreVal.value(); }
				}
				""".trimIndent() + "\n"
			)
		}

		val appDir = File(root, "modules/app").apply { mkdirs() }
		val appTestArtifacts = if (withTestArtifacts) "\n\ttestImplementation(project(path = \":core\", configuration = \"testArtifacts\"))" else ""
		File(appDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies {
				api(project(":mid"))$appTestArtifacts
			}
			""".trimIndent() + "\n"
		)
		File(appDir, "src/main/java/module-info.java").apply {
			parentFile.mkdirs()
			writeText("module org.example.app { requires org.example.mid; exports org.example.app; }\n")
		}
		File(appDir, "src/main/java/org/example/app/App.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.app;
				import org.example.mid.*;
				public final class App {
					public static String run() { return MidVal.wrapped(); }
				}
				""".trimIndent() + "\n"
			)
		}
		File(appDir, "src/test/java/org/example/app/AppTest.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.app;
				import org.example.core.*;
				import org.junit.jupiter.api.*;
				import static org.junit.jupiter.api.Assertions.*;
				class AppTest {
					@Test void usesBinaryDepsAndTestArtifacts() {
						assertEquals("mid:core-v1", App.run());
						assertEquals("helper-ok", CoreTestHelper.helper());
					}
				}
				""".trimIndent() + "\n"
			)
		}
		return root
	}

	private fun runGradle(projectDir: File, m2Dir: File, vararg args: String): GradleRunner =
		GradleRunner.create()
			.withProjectDir(projectDir)
			.withPluginClasspath()
			.withArguments("-Dmaven.repo.local=${m2Dir.absolutePath}", *args, "--stacktrace")

	@Test
	fun `build libs fallback skips compiling upstream modules and wires transitive module jars plus testArtifacts`() {
		val root = createMultiModuleReactor("bin-build-libs")
		val m2 = File(tempDir, "m2-empty").apply { mkdirs() }

		val built = runGradle(root, m2, ":core:jar", ":core:testJar", ":mid:jar", "--warning-mode=all").build()
		assertEquals(TaskOutcome.SUCCESS, built.task(":mid:jar")?.outcome)
		assertFalse(built.output.contains("Task.project"), built.output)
		assertFalse(built.output.contains("at execution time has been deprecated"), built.output)
		val midMeta = File(root, "modules/mid/build/libs").listFiles()?.firstOrNull { it.name.endsWith(".reactor-artifact.properties") }
		assertNotNull(midMeta, "Expected module artifact metadata file next to mid jar")
		assertTrue(midMeta!!.readText().contains("deps=core:"), midMeta.readText())

		// Break core and mid Java sources to prove neither is compiled when reactor.deps.binary=* is active.
		File(root, "modules/core/src/main/java/org/example/core/CoreVal.java").writeText("BROKEN JAVA SOURCE")
		File(root, "modules/mid/src/main/java/org/example/mid/MidVal.java").writeText("BROKEN JAVA SOURCE")

		val appTest = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		assertEquals(TaskOutcome.SUCCESS, appTest.task(":app:test")?.outcome)
		assertNull(appTest.task(":core:compileJava"), ":core:compileJava must be skipped")
		assertNull(appTest.task(":mid:compileJava"), ":mid:compileJava must be skipped")
		assertTrue(appTest.output.contains("[binary-dep] :mid ->"), appTest.output)
	}

	@Test
	fun `publishDepsToMavenLocal and mavenLocal substitution skip compiling upstream modules and support exclusions`() {
		val root = createMultiModuleReactor("bin-maven-local")
		val m2 = File(tempDir, "m2-populated").apply { mkdirs() }

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		assertEquals(TaskOutcome.SUCCESS, published.task(":app:publishDepsToMavenLocal")?.outcome)
		assertNotNull(published.task(":core:publishToMavenLocal"))
		assertNotNull(published.task(":mid:publishToMavenLocal"))
		assertNotNull(published.task(":core:testJar"))

		// Wipe mid build/libs so mid MUST come from mavenLocal, and break core source so core cannot compile.
		File(root, "modules/mid/build/libs").deleteRecursively()
		File(root, "modules/core/src/main/java/org/example/core/CoreVal.java").writeText("BROKEN JAVA SOURCE")

		val fromM2 = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		assertEquals(TaskOutcome.SUCCESS, fromM2.task(":app:test")?.outcome)
		assertNull(fromM2.task(":core:compileJava"))
		assertNull(fromM2.task(":mid:compileJava"))
		assertTrue(fromM2.output.contains("(mavenLocal)"), fromM2.output)

		// Exclusion !mid compiles mid from source while still taking core from mavenLocal.
		val excludeMid = runGradle(root, m2, ":app:test", "--rerun", "-Preactor.deps.binary=*,!mid").build()
		assertEquals(TaskOutcome.SUCCESS, excludeMid.task(":app:test")?.outcome)
		assertNull(excludeMid.task(":core:compileJava"))
		assertNotNull(excludeMid.task(":mid:compileJava"))

		// Release safety gate refuses prepareRelease when binary deps are active.
		val blockedRelease = runGradle(root, m2, ":app:prepareRelease", "-Preactor.deps.binary=*").buildAndFail()
		assertTrue(blockedRelease.output.contains("Refusing to run prepareRelease"), blockedRelease.output)
	}

	@Test
	fun `same-minute worktree qualifiers include clone slug so publishToMavenLocal never collides`() {
		val root = createMultiModuleReactor("bin-clone-qualifiers")
		val m2 = File(tempDir, "m2-clones").apply { mkdirs() }

		val pubA = runGradle(
			root, m2, ":core:publishToMavenLocal",
			"-Preactor.view=core", "-Preactor.view.kind=worktree", "-Preactor.version.qualifier=2611271548-rules-r2"
		).build()
		assertEquals(TaskOutcome.SUCCESS, pubA.task(":core:publishToMavenLocal")?.outcome)

		val pubB = runGradle(
			root, m2, ":core:publishToMavenLocal",
			"-Preactor.view=core", "-Preactor.view.kind=worktree", "-Preactor.version.qualifier=2611271548-rules-r3"
		).build()
		assertEquals(TaskOutcome.SUCCESS, pubB.task(":core:publishToMavenLocal")?.outcome)

		val coreRepo = File(m2, "org/example/core")
		val publishedDirs = coreRepo.listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty().toSet()
		assertTrue(publishedDirs.any { it.endsWith("-2611271548-rules-r2") }, "Missing rules-r2 artifact in $publishedDirs")
		assertTrue(publishedDirs.any { it.endsWith("-2611271548-rules-r3") }, "Missing rules-r3 artifact in $publishedDirs")
		assertEquals(2, publishedDirs.size, "Expected 2 isolated mavenLocal coordinates, got $publishedDirs")
	}

	@Test
	fun `mavenLocal binary substitution succeeds alongside eagerly resolved configurations such as shadeEmbed`() {
		val root = createMultiModuleReactor("bin-eager-config")
		val m2 = File(tempDir, "m2-eager").apply { mkdirs() }

		// Create a sibling module with an eagerly resolved configuration (mirrors :io's shadeEmbed in shading-conventions).
		val ioDir = File(root, "modules/io").apply { mkdirs() }
		val dummyJar = File(ioDir, "libs/tiny.jar").apply {
			parentFile.mkdirs()
			JarOutputStream(outputStream()).use { jos ->
				jos.putNextEntry(JarEntry("org/thirdparty/tiny/Marker.class"))
				jos.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
				jos.closeEntry()
			}
		}
		File(ioDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies {
				shadeEmbed(files("${dummyJar.absolutePath.replace("\\", "\\\\")}"))
			}
			val eagerCustom = configurations.create("eagerCustom") {
				isCanBeConsumed = false
				isCanBeResolved = true
			}
			afterEvaluate {
				eagerCustom.files
			}
			""".trimIndent() + "\n"
		)

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		assertEquals(TaskOutcome.SUCCESS, published.task(":app:publishDepsToMavenLocal")?.outcome)

		File(root, "modules/mid/build/libs").deleteRecursively()
		File(root, "modules/core/src/main/java/org/example/core/CoreVal.java").writeText("BROKEN JAVA SOURCE")

		val appTest = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		assertEquals(TaskOutcome.SUCCESS, appTest.task(":app:test")?.outcome)
		assertNull(appTest.task(":core:compileJava"))
		assertNull(appTest.task(":mid:compileJava"))
		assertTrue(appTest.output.contains("(mavenLocal)"), appTest.output)
	}

	@Test
	fun `dependencyInsight reports source projects, mavenLocal rule substitution, exclusions, and build libs fallback`() {
		val root = createMultiModuleReactor("bin-dependency-insight", withTestArtifacts = false)
		val m2 = File(tempDir, "m2-insight").apply { mkdirs() }

		val sourceMid = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid").build()
		assertTrue(sourceMid.output.contains("project ':mid'"), sourceMid.output)
		assertTrue(sourceMid.output.contains("Variant runtimeElements:"), sourceMid.output)
		assertFalse(sourceMid.output.contains("(selected by rule)"), sourceMid.output)

		val sourceCore = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "core").build()
		assertTrue(sourceCore.output.contains("project ':core'"), sourceCore.output)
		assertTrue(sourceCore.output.contains("\\--- project ':mid'"), sourceCore.output)

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		assertEquals(TaskOutcome.SUCCESS, published.task(":app:publishDepsToMavenLocal")?.outcome)

		val binaryMid = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid", "-Preactor.deps.binary=*").build()
		assertTrue(binaryMid.output.contains("[binary-dep] :mid -> mid:"), binaryMid.output)
		assertTrue(binaryMid.output.contains("(mavenLocal)"), binaryMid.output)
		assertTrue(binaryMid.output.contains("org.example:mid:"), binaryMid.output)
		assertTrue(binaryMid.output.contains("(selected by rule)"), binaryMid.output)
		assertTrue(binaryMid.output.contains("project ':mid' -> org.example:mid:"), binaryMid.output)
		assertTrue(binaryMid.output.contains("[binary-dep] :core -> core:"), binaryMid.output)

		val binaryCore = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "core", "-Preactor.deps.binary=*").build()
		assertTrue(binaryCore.output.contains("org.example:core:"), binaryCore.output)
		assertTrue(binaryCore.output.contains("\\--- org.example:mid:"), binaryCore.output)
		assertTrue(binaryCore.output.contains("(requested project ':mid')"), binaryCore.output)
		assertFalse(
			Regex("org\\.example:core:[^\\n]*\\(selected by rule\\)").containsMatchIn(binaryCore.output),
			"a module reached through another module's published pom has no rule reason: " + binaryCore.output
		)

		val excludedMid = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid", "-Preactor.deps.binary=*,!mid").build()
		assertTrue(excludedMid.output.contains("project ':mid'"), excludedMid.output)
		assertFalse(excludedMid.output.contains("(selected by rule)"), excludedMid.output)
		assertFalse(excludedMid.output.contains("[binary-dep] :mid ->"), excludedMid.output)

		val excludedCore = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "core", "-Preactor.deps.binary=*,!mid").build()
		assertTrue(excludedCore.output.contains("(selected by rule)"), excludedCore.output)
		assertTrue(excludedCore.output.contains("project ':core' -> org.example:core:"), excludedCore.output)

		val emptyM2 = File(tempDir, "m2-insight-empty").apply { mkdirs() }
		runGradle(root, emptyM2, ":core:jar", ":mid:jar").build()
		val libsFallback = runGradle(root, emptyM2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid", "-Preactor.deps.binary=*").build()
		assertTrue(
			libsFallback.output.contains("No dependencies matching given input were found in configuration ':app:testRuntimeClasspath'"),
			libsFallback.output
		)
		assertTrue(
			Regex("\\[binary-dep] :mid -> mid:[^\\n]*build/libs\\)").containsMatchIn(libsFallback.output),
			libsFallback.output
		)
	}
}
