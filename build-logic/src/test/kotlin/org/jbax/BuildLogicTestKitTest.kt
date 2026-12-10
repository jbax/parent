package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class BuildLogicTestKitTest {
	@TempDir
	lateinit var projectDir: File

	@Test
	fun `java conventions plugin configures a standalone fixture`() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.java-conventions\") }\n")
		File(projectDir, "gradle").mkdirs()
		projectDir.writeLines(
			"gradle/libs.versions.toml",
			"""
			[versions]
			java = "27"
			testng = "7.10.2"

			[libraries]
			testng = { module = "org.testng:testng", version.ref = "testng" }
			""".trimIndent()
		)
		val result = GradleRunner.create()
			.withProjectDir(projectDir)
			.withArguments("help", "--stacktrace")
			.withPluginClasspath()
			.build()
		result.assertBuildSuccessful()
	}

	@Test
	fun `junit test framework works without testng in catalog`() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"junit-fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.testing-conventions")
			}
			repositories { mavenCentral() }
			"""
		)
		File(projectDir, "gradle").mkdirs()
		projectDir.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.test.framework=junit
			reactor.test.require-suite=true
			reactor.test.forward-properties=demo.flag:DEMO_FLAG=false,demo.mode:DEMO_MODE
			"""
		)
		val testSrc = File(projectDir, "src/test/java/demo/ForwardedPropsTest.java")
		testSrc.parentFile.mkdirs()
		testSrc.writeText(
			"""
			package demo;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class ForwardedPropsTest {
				@Test
				void checksForwardedProperties() {
					assertEquals("false", System.getProperty("demo.flag"));
					assertEquals("false", System.getenv("DEMO_FLAG"));
					assertEquals("fast", System.getProperty("demo.mode"));
					assertEquals("fast", System.getenv("DEMO_MODE"));
				}
			}
			""".trimIndent() + "\n"
		)
		projectDir.writeLines(
			"gradle/libs.versions.toml",
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			junit5 = "5.10.2"
			junit-platform = "1.10.2"

			[libraries]
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit5" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version.ref = "junit-platform" }
			""".trimIndent()
		)
		val result = GradleRunner.create()
			.withProjectDir(projectDir)
			.withArguments("test", "-Ddemo.mode=fast", "--stacktrace")
			.withPluginClasspath()
			.build()
		result.assertBuildSuccessful()
	}

	@Test
	fun `none test framework skips default dependency and suite enforcement`() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"none-fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.testing-conventions")
			}
			"""
		)
		File(projectDir, "gradle").mkdirs()
		projectDir.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.test.framework=none
			reactor.test.require-suite=true
			"""
		)
		projectDir.writeLines(
			"gradle/libs.versions.toml",
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			""".trimIndent()
		)
		val result = GradleRunner.create()
			.withProjectDir(projectDir)
			.withArguments("test", "--stacktrace")
			.withPluginClasspath()
			.build()
		result.assertBuildSuccessful()
	}

	@Test
	fun `invalid test framework fails fast`() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"bad-fw\"\n")
		File(projectDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.java-conventions\") }\n")
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/reactor.properties").writeText("reactor.test.framework=bogus\n")
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		val result = GradleRunner.create()
			.withProjectDir(projectDir)
			.withArguments("help")
			.withPluginClasspath()
			.buildAndFail()
		assertTrue(result.output.contains("Invalid reactor.test.framework 'bogus'"))
	}

	@Test
	fun `discoverReactorModules finds nested monorepos without root build file and parses single-quoted project deps`() {
		val monorepo = projectDir.dir("my-monorepo")
		File(monorepo, "settings.gradle.kts").writeText("rootProject.name = \"mono\"\ninclude(\":sub\")\n")
		val flat = projectDir.dir("app")
		File(flat, "build.gradle.kts").writeText(
			"""
			dependencies {
				api(project(":core"))
				implementation(project(':util'))
			}
			"""
		)
		val otherReactor = projectDir.dir("other-reactor")
		File(otherReactor, "settings.gradle.kts").writeText("rootProject.name = \"other\"\n")
		File(otherReactor, "build.gradle.kts").writeText("// other reactor\n")
		File(otherReactor, "build-logic").mkdirs()
		val selfContained = projectDir.dir("self-contained")
		File(selfContained, "settings.gradle.kts").writeText("rootProject.name = \"self\"\ninclude(\":sub\")\n")
		File(selfContained, "build-logic").mkdirs()
		val discovered = discoverReactorModules(projectDir).map { it.name }.sorted()
		assertEquals(listOf("app", "my-monorepo", "self-contained"), discovered)
		assertTrue(monorepo.isNestedBuild())
		assertEquals(listOf("core", "util"), flat.declaredProjectDependencies())
	}

	@Test
	fun `targetJdk accepts older releases below 17`() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"jdk8-fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.java-conventions\") }\n")
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/reactor.properties").writeText("reactor.test.framework=none\n")
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		val result = GradleRunner.create()
			.withProjectDir(projectDir)
			.withArguments("help", "-PtargetJdk=8", "--stacktrace")
			.withPluginClasspath()
			.build()
		result.assertBuildSuccessful()
	}

	@Test
	fun `nested build inherits parent reactor properties and runs parent conventions`() {
		val workspace = projectDir.dir("workspace")
		val parent = workspace.dir("parent")
		File(parent, "gradle").mkdirs()
		parent.writeLines(
			"gradle/libs.versions.toml",
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			junit5 = "5.10.2"
			junit-platform = "1.10.2"
			pmd = "7.24.0"

			[libraries]
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit5" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version.ref = "junit-platform" }
			"""
		)
		File(parent, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"7.1\"\ninternal-release = \"AUTO\"\n")
		File(parent, "gradle/reactor.local.properties").writeText("reactor.views.root=/machine-local-leak\n")
		parent.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.test.framework=junit
			reactor.test.require-suite=false
			"""
		)

		val reports = workspace.dir("reports")
		reports.writeLines(
			"settings.gradle.kts",
			"""
			plugins { id("org.jbax.shared-catalogs") }

			rootProject.name = "reports"
			include(":reports-api")
			"""
		)
		val api = reports.dir("reports-api")
		api.writeLines(
			"build.gradle.kts",
			"""
			import org.jbax.*

			plugins { id("org.jbax.internal-conventions") }

			val inheritedGroup = reactorValue("reactor.group", "")
			val inheritedFramework = reactorValue("reactor.test.framework", "testng")
			val inheritedViewsRoot = reactorValue("reactor.views.root", "none")

			tasks.register("printInherited") {
				doLast { println("INHERITED group=" + inheritedGroup + " framework=" + inheritedFramework + " viewsRoot=" + inheritedViewsRoot) }
			}
			"""
		)
		File(api, "src/main/java/demo/reports/Api.java").apply { parentFile.mkdirs() }
			.writeText("package demo.reports;\n\npublic final class Api {\n\tprivate Api() {\n\t}\n}\n")

		val result = GradleRunner.create()
			.withProjectDir(reports)
			.withArguments("printInherited", ":reports-api:compileJava", "--stacktrace")
			.withPluginClasspath()
			.build()
		assertTrue(result.output.contains("INHERITED group=com.acme framework=junit viewsRoot=none"), result.output)
		result.assertBuildSuccessful()
	}

	@Test
	fun `shared-catalogs resolves catalogs from the reactor build dir and fails loudly when missing`() {
		val workspace = projectDir.dir("workspace")
		val buildDir = File(workspace, "build-parent")
		File(buildDir, "gradle").apply {
			mkdirs()
			File(this, "libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
			File(this, "release.versions.toml").writeText("[versions]\nrevision = \"7.1\"\n")
		}

		val module = workspace.dir("mod")
		File(module, "settings.gradle.kts").writeText("plugins { id(\"org.jbax.shared-catalogs\") }\nrootProject.name = \"mod\"\n")
		module.writeLines(
			"build.gradle.kts",
			"""
			val catalogs = extensions.getByType<VersionCatalogsExtension>()
			val javaVer = catalogs.named("libs").findVersion("java").get().requiredVersion
			val rev = catalogs.named("release").findVersion("revision").get().requiredVersion
			tasks.register("printCatalogs") { doLast { println("CATALOGS java=" + javaVer + " revision=" + rev) } }
			"""
		)
		val ok = GradleRunner.create()
			.withProjectDir(module)
			.withArguments("printCatalogs", "-Preactor.build.dir=build-parent", "--stacktrace")
			.withPluginClasspath()
			.build()
		assertTrue(ok.output.contains("CATALOGS java=27 revision=7.1"), ok.output)

		val lonely = projectDir.dir("lonely")
		File(lonely, "settings.gradle.kts").writeText("plugins { id(\"org.jbax.shared-catalogs\") }\nrootProject.name = \"lonely\"\n")
		val missing = GradleRunner.create()
			.withProjectDir(lonely)
			.withArguments("help")
			.withPluginClasspath()
			.buildAndFail()
		assertTrue(missing.output.contains("org.jbax.shared-catalogs could not find libs.versions.toml"), missing.output)
		assertTrue(missing.output.contains("reactor.build.dir"), missing.output)
	}
}
