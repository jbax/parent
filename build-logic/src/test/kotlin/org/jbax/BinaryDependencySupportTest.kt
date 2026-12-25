package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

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
		val root = tempDir.dir(name).writeTestReactor(
			reactorName = "bin-lab",
			jacoco = "0.8.14",
			extraProps = """
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.cpd.min-tokens=15
			reactor.release.tag.format=v{version}
			reactor.release.prepare.tasks=test
			reactor.release.prepare.tasks.root=
			reactor.version.initial=1.0.0
			"""
		)

		val coreDir = root.dir("modules/core")
		coreDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			ext["isOss"] = true
			ext["buildTestJar"] = true
			"""
		)
		coreDir.writeFile("src/main/java/module-info.java", "module org.example.core { exports org.example.core; }\n")
		coreDir.writeFile(
			"src/main/java/org/example/core/CoreVal.java",
			"""
			package org.example.core;
			public final class CoreVal {
				public static String value() { return "core-v1"; }
			}
			""".trimIndent() + "\n"
		)
		coreDir.writeFile(
			"src/test/java/org/example/core/CoreTestHelper.java",
				"""
				package org.example.core;
				public final class CoreTestHelper {
					public static String helper() { return "helper-ok"; }
				}
				""".trimIndent() + "\n"
		)

		val midDir = root.dir("modules/mid")
		midDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			ext["isOss"] = true
			dependencies { api(project(":core")) }
			"""
		)
		midDir.writeFile("src/main/java/module-info.java", "module org.example.mid { requires transitive org.example.core; exports org.example.mid; }\n")
		midDir.writeFile(
			"src/main/java/org/example/mid/MidVal.java",
			"""
			package org.example.mid;
			import org.example.core.*;
			public final class MidVal {
				public static String wrapped() { return "mid:" + CoreVal.value(); }
			}
			""".trimIndent() + "\n"
		)

		val appDir = root.dir("modules/app")
		val appTestArtifacts = if (withTestArtifacts) "\n\ttestImplementation(testArtifacts(\":core\"))" else ""
		appDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies {
				api(project(":mid"))$appTestArtifacts
			}
			"""
		)
		appDir.writeFile("src/main/java/module-info.java", "module org.example.app { requires org.example.mid; exports org.example.app; }\n")
		appDir.writeFile(
			"src/main/java/org/example/app/App.java",
			"""
			package org.example.app;
			import org.example.mid.*;
			public final class App {
				public static String run() { return MidVal.wrapped(); }
			}
			""".trimIndent() + "\n"
		)
		appDir.writeFile(
			"src/test/java/org/example/app/AppTest.java",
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
		return root
	}

	private fun breakSource(root: File, module: String, className: String) {
		File(root, "modules/$module/src/main/java/org/example/$module/$className.java").writeText("BROKEN JAVA SOURCE")
	}

	private fun runGradle(projectDir: File, m2Dir: File, vararg args: String): GradleRunner =
		projectDir.gradleRunner("-Dmaven.repo.local=${m2Dir.absolutePath}", *args)

	@Test
	fun `build libs fallback skips compiling upstream modules and wires transitive module jars plus testArtifacts`() {
		val root = createMultiModuleReactor("bin-build-libs")
		val m2 = tempDir.dir("m2-empty")

		val built = runGradle(root, m2, ":core:jar", ":core:testJar", ":mid:jar", "--warning-mode=all").build()
		built.assertSucceeded(":mid:jar")
		assertFalse(built.output.contains("Task.project"), built.output)
		assertFalse(built.output.contains("at execution time has been deprecated"), built.output)
		val midMeta = File(root, "modules/mid/build/libs").listFiles()?.firstOrNull { it.name.endsWith(".reactor-artifact.properties") }
		assertNotNull(midMeta, "Expected module artifact metadata file next to mid jar")
		assertTrue(midMeta!!.readText().contains("deps=core:"), midMeta.readText())

		// Break core and mid Java sources to prove neither is compiled when reactor.deps.binary=* is active.
		breakSource(root, "core", "CoreVal")
		breakSource(root, "mid", "MidVal")

		val appTest = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		appTest.assertSucceeded(":app:test")
		assertNull(appTest.task(":core:compileJava"), ":core:compileJava must be skipped")
		assertNull(appTest.task(":mid:compileJava"), ":mid:compileJava must be skipped")
		assertTrue(appTest.output.contains("[binary-dep] :mid ->"), appTest.output)
	}

	@Test
	fun `publishDepsToMavenLocal and mavenLocal substitution skip compiling upstream modules and support exclusions`() {
		val root = createMultiModuleReactor("bin-maven-local")
		val m2 = tempDir.dir("m2-populated")

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		published.assertSucceeded(":app:publishDepsToMavenLocal")
		assertNotNull(published.task(":core:publishToMavenLocal"))
		assertNotNull(published.task(":mid:publishToMavenLocal"))
		assertNotNull(published.task(":core:testJar"))

		// Wipe mid build/libs so mid MUST come from mavenLocal, and break core source so core cannot compile.
		File(root, "modules/mid/build/libs").deleteRecursively()
		breakSource(root, "core", "CoreVal")

		val fromM2 = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		fromM2.assertSucceeded(":app:test")
		assertNull(fromM2.task(":core:compileJava"))
		assertNull(fromM2.task(":mid:compileJava"))
		fromM2.assertOutputContains("(mavenLocal)")

		// Exclusion !mid compiles mid from source while still taking core from mavenLocal.
		val excludeMid = runGradle(root, m2, ":app:test", "--rerun", "-Preactor.deps.binary=*,!mid").build()
		excludeMid.assertSucceeded(":app:test")
		assertNull(excludeMid.task(":core:compileJava"))
		assertNotNull(excludeMid.task(":mid:compileJava"))

		// Release safety gate refuses prepareRelease when binary deps are active.
		val blockedRelease = runGradle(root, m2, ":app:prepareRelease", "-Preactor.deps.binary=*").buildAndFail()
		assertTrue(blockedRelease.output.contains("Refusing to run prepareRelease"), blockedRelease.output)
	}

	@Test
	fun `same-minute worktree qualifiers include clone slug so publishToMavenLocal never collides`() {
		val root = createMultiModuleReactor("bin-clone-qualifiers")
		val m2 = tempDir.dir("m2-clones")

		val pubA = runGradle(
			root, m2, ":core:publishToMavenLocal",
			"-Preactor.view=core", "-Preactor.view.kind=worktree", "-Preactor.version.qualifier=2611271548-rules-r2"
		).build()
		pubA.assertSucceeded(":core:publishToMavenLocal")

		val pubB = runGradle(
			root, m2, ":core:publishToMavenLocal",
			"-Preactor.view=core", "-Preactor.view.kind=worktree", "-Preactor.version.qualifier=2611271548-rules-r3"
		).build()
		pubB.assertSucceeded(":core:publishToMavenLocal")

		val coreRepo = File(m2, "org/example/core")
		val publishedDirs = coreRepo.listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty().toSet()
		assertTrue(publishedDirs.any { it.endsWith("-2611271548-rules-r2") }, "Missing rules-r2 artifact in $publishedDirs")
		assertTrue(publishedDirs.any { it.endsWith("-2611271548-rules-r3") }, "Missing rules-r3 artifact in $publishedDirs")
		assertEquals(2, publishedDirs.size, "Expected 2 isolated mavenLocal coordinates, got $publishedDirs")
	}

	@Test
	fun `mavenLocal binary substitution succeeds alongside eagerly resolved configurations such as shadeEmbed`() {
		val root = createMultiModuleReactor("bin-eager-config")
		val m2 = tempDir.dir("m2-eager")

		// Create a sibling module with an eagerly resolved configuration (mirrors :io's shadeEmbed in shading-conventions).
		val ioDir = root.dir("modules/io")
		val dummyJar = File(ioDir, "libs/tiny.jar").writeEmptyJar("org/thirdparty/tiny/Marker.class", byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
		ioDir.writeLines(
			"build.gradle.kts",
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
			"""
		)

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		published.assertSucceeded(":app:publishDepsToMavenLocal")

		File(root, "modules/mid/build/libs").deleteRecursively()
		breakSource(root, "core", "CoreVal")

		val appTest = runGradle(root, m2, ":app:test", "-Preactor.deps.binary=*").build()
		appTest.assertSucceeded(":app:test")
		assertNull(appTest.task(":core:compileJava"))
		assertNull(appTest.task(":mid:compileJava"))
		appTest.assertOutputContains("(mavenLocal)")
	}

	@Test
	fun `dependencyInsight reports source projects, mavenLocal rule substitution, exclusions, and build libs fallback`() {
		val root = createMultiModuleReactor("bin-dependency-insight", withTestArtifacts = false)
		val m2 = tempDir.dir("m2-insight")

		val sourceMid = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid").build()
		assertTrue(sourceMid.output.contains("project ':mid'"), sourceMid.output)
		assertTrue(sourceMid.output.contains("Variant runtimeElements:"), sourceMid.output)
		assertFalse(sourceMid.output.contains("(selected by rule)"), sourceMid.output)

		val sourceCore = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "core").build()
		assertTrue(sourceCore.output.contains("project ':core'"), sourceCore.output)
		assertTrue(sourceCore.output.contains("\\--- project ':mid'"), sourceCore.output)

		val published = runGradle(root, m2, ":app:publishDepsToMavenLocal").build()
		published.assertSucceeded(":app:publishDepsToMavenLocal")

		val binaryMid = runGradle(root, m2, ":app:dependencyInsight", "--configuration", "testRuntimeClasspath", "--dependency", "mid", "-Preactor.deps.binary=*").build()
		assertTrue(binaryMid.output.contains("[binary-dep] :mid -> mid:"), binaryMid.output)
		binaryMid.assertOutputContains("(mavenLocal)")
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

		val emptyM2 = tempDir.dir("m2-insight-empty")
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

	private fun writeSyntheticMavenArtifact(m2Dir: File, group: String, artifactId: String, version: String, pomContent: String, withJar: Boolean = true) {
		val dir = File(m2Dir, "${group.replace('.', '/')}/$artifactId/$version")
		dir.mkdirs()
		File(dir, "$artifactId-$version.pom").writeText(pomContent.trimIndent() + "\n")
		if (withJar) {
			File(dir, "$artifactId-$version.jar").writeEmptyJar(
				"com/example/$artifactId/Marker.class",
				byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
			)
		}
	}

	@Test
	fun `build libs substitution propagates regular and enforced BOM platforms for versionless external dependencies`() {
		val root = tempDir.dir("bin-bom-propagation").writeTestReactor(
			reactorName = "bin-bom-lab",
			extraProps = """
			reactor.test.timeout=5m
			reactor.module.allow-custom-tasks.app=verifyBinaryPlatforms
			"""
		)
		val m2 = tempDir.dir("m2-bom")
		writeSyntheticMavenArtifact(
			m2,
			"com.example",
			"demo-bom",
			"1.0.0",
			"""
			<project>
				<modelVersion>4.0.0</modelVersion>
				<groupId>com.example</groupId>
				<artifactId>demo-bom</artifactId>
				<version>1.0.0</version>
				<packaging>pom</packaging>
				<dependencyManagement>
					<dependencies>
						<dependency><groupId>com.example</groupId><artifactId>demo-api</artifactId><version>1.0.0</version></dependency>
						<dependency><groupId>com.example</groupId><artifactId>demo-impl</artifactId><version>1.0.0</version></dependency>
					</dependencies>
				</dependencyManagement>
			</project>
			""",
			withJar = false
		)
		writeSyntheticMavenArtifact(
			m2,
			"com.example",
			"demo-enforced-bom",
			"1.0.0",
			"""
			<project>
				<modelVersion>4.0.0</modelVersion>
				<groupId>com.example</groupId>
				<artifactId>demo-enforced-bom</artifactId>
				<version>1.0.0</version>
				<packaging>pom</packaging>
				<dependencyManagement>
					<dependencies>
						<dependency><groupId>com.example</groupId><artifactId>demo-enforced</artifactId><version>1.0.0</version></dependency>
					</dependencies>
				</dependencyManagement>
			</project>
			""",
			withJar = false
		)
		writeSyntheticMavenArtifact(
			m2,
			"com.example",
			"demo-dsl-bom",
			"1.0.0",
			"""
			<project>
				<modelVersion>4.0.0</modelVersion>
				<groupId>com.example</groupId>
				<artifactId>demo-dsl-bom</artifactId>
				<version>1.0.0</version>
				<packaging>pom</packaging>
				<dependencyManagement>
					<dependencies>
						<dependency><groupId>com.example</groupId><artifactId>demo-dsl</artifactId><version>1.0.0</version></dependency>
					</dependencies>
				</dependencyManagement>
			</project>
			""",
			withJar = false
		)
		listOf("demo-api" to "1.0.0", "demo-impl" to "1.0.0", "demo-dsl" to "1.0.0", "demo-enforced" to "1.0.0", "demo-enforced" to "2.0.0").forEach { (id, ver) ->
			writeSyntheticMavenArtifact(
				m2,
				"com.example",
				id,
				ver,
				"""
				<project>
					<modelVersion>4.0.0</modelVersion>
					<groupId>com.example</groupId>
					<artifactId>$id</artifactId>
					<version>$ver</version>
				</project>
				"""
			)
		}

		val m2Uri = m2.toURI().toString()
		val midDir = root.dir("modules/mid")
		midDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			ext["isOss"] = true
			repositories { maven { url = uri("$m2Uri") } }
			dependencies {
				implementation(platform("com.example:demo-bom:1.0.0"))
				implementation(enforcedPlatform("com.example:demo-enforced-bom:1.0.0"))
				bomPlatform("com.example:demo-dsl-bom:1.0.0")
				api("com.example:demo-api")
				api("com.example:demo-dsl")
				api("com.example:demo-enforced:2.0.0")
				implementation("com.example:demo-impl")
			}
			"""
		)
		midDir.writeFile("src/main/java/module-info.java", "module org.example.mid { exports org.example.mid; }\n")
		midDir.writeFile("src/main/java/org/example/mid/MidVal.java", "package org.example.mid;\npublic final class MidVal { public static String ok() { return \"ok\"; } }\n")

		val appDir = root.dir("modules/app")
		appDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			repositories { maven { url = uri("$m2Uri") } }
			dependencies {
				api(project(":mid"))
			}
			tasks.register("verifyBinaryPlatforms") {
				doLast {
					val catAttr = org.gradle.api.attributes.Category.CATEGORY_ATTRIBUTE
					val apiPlatforms = configurations.getByName("api").dependencies
						.withType<ExternalModuleDependency>()
						.mapNotNull { dep -> dep.attributes.getAttribute(catAttr)?.name?.let { "${'$'}{dep.group}:${'$'}{dep.name}:${'$'}{dep.version}=${'$'}it" } }
						.sorted()
					println("API_PLATFORMS=" + apiPlatforms.joinToString(","))
					val compileIds = configurations.getByName("compileClasspath").incoming.resolutionResult.allComponents
						.mapNotNull { it.moduleVersion?.let { mv -> "${'$'}{mv.group}:${'$'}{mv.name}:${'$'}{mv.version}" } }
						.sorted()
					println("COMPILE_IDS=" + compileIds.joinToString(","))
					val runtimeIds = configurations.getByName("runtimeClasspath").incoming.resolutionResult.allComponents
						.mapNotNull { it.moduleVersion?.let { mv -> "${'$'}{mv.group}:${'$'}{mv.name}:${'$'}{mv.version}" } }
						.sorted()
					println("RUNTIME_IDS=" + runtimeIds.joinToString(","))
				}
			}
			"""
		)
		appDir.writeFile("src/main/java/module-info.java", "module org.example.app { requires org.example.mid; exports org.example.app; }\n")
		appDir.writeFile("src/main/java/org/example/app/App.java", "package org.example.app;\nimport org.example.mid.*;\npublic final class App { public static String run() { return MidVal.ok(); } }\n")

		val built = runGradle(root, m2, ":mid:jar", "--offline").build()
		built.assertSucceeded(":mid:jar")

		// Break mid source to ensure build/libs substitution runs rather than source compilation.
		breakSource(root, "mid", "MidVal")

		val verified = runGradle(root, m2, ":app:verifyBinaryPlatforms", "-Preactor.deps.binary=*", "--offline").build()
		verified.assertSucceeded(":app:verifyBinaryPlatforms")
		assertTrue(
			verified.output.contains("API_PLATFORMS=com.example:demo-bom:1.0.0=platform,com.example:demo-dsl-bom:1.0.0=platform,com.example:demo-enforced-bom:1.0.0=enforced-platform"),
			verified.output
		)
		val compileIdsLine = verified.output.lineSequence().firstOrNull { it.startsWith("COMPILE_IDS=") }
			?: fail("Missing COMPILE_IDS in output:\n${verified.output}")
		val runtimeIdsLine = verified.output.lineSequence().firstOrNull { it.startsWith("RUNTIME_IDS=") }
			?: fail("Missing RUNTIME_IDS in output:\n${verified.output}")
		assertTrue(compileIdsLine.contains("com.example:demo-api:1.0.0"), compileIdsLine)
		assertTrue(compileIdsLine.contains("com.example:demo-dsl:1.0.0"), compileIdsLine)
		assertTrue(compileIdsLine.contains("com.example:demo-enforced:1.0.0"), compileIdsLine)
		assertFalse(compileIdsLine.contains("com.example:demo-enforced:2.0.0"), compileIdsLine)
		assertTrue(runtimeIdsLine.contains("com.example:demo-api:1.0.0"), runtimeIdsLine)
		assertTrue(runtimeIdsLine.contains("com.example:demo-dsl:1.0.0"), runtimeIdsLine)
		assertTrue(runtimeIdsLine.contains("com.example:demo-enforced:1.0.0"), runtimeIdsLine)
		assertFalse(runtimeIdsLine.contains("com.example:demo-enforced:2.0.0"), runtimeIdsLine)
		assertTrue(runtimeIdsLine.contains("com.example:demo-impl:1.0.0"), runtimeIdsLine)
	}
}
