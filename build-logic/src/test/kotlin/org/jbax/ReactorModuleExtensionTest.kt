package org.jbax

import org.jbax.plan.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class ReactorModuleExtensionTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `reactorModule DSL configures typed module properties and defers SpotBugs and Shadow plugins until requested`() {
		val root = tempDir.dir("reactor")
		root.writeMinimalLibsToml()
		root.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"0.1\"\n")
		root.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=demo-reactor
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=none
			reactor.cpd.min-tokens=15
			reactor.version.format.internal=0.1.0
			reactor.version.format.oss=1.0.0
			""".trimIndent() + "\n"
		)
		root.writeLines(
			"settings.gradle.kts",
			"""
			plugins { id("org.jbax.shared-catalogs") }
			rootProject.name = "demo-reactor"
			include(":core", ":app")
			project(":core").projectDir = file("modules/core")
			project(":app").projectDir = file("modules/app")
			"""
		)
		root.writeReactorBuildScript()

		val core = root.dir("modules/core")
		core.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			reactorModule {
				oss.set(true)
				buildTestJar.set(true)
				automaticModuleName.set("org.example.custom.core")
			}
			"""
		)
		core.writeFile("src/main/java/org/example/core/Core.java", "package org.example.core; public class Core {}\n")
		core.writeFile("src/test/java/org/example/core/CoreHelper.java", "package org.example.core; public class CoreHelper {}\n")
		core.gitInitAndCommit("init core")

		val app = root.dir("modules/app")
		app.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies { api(project(":core")) }
			println("PLUGINS spotbugs=${'$'}{plugins.hasPlugin("com.github.spotbugs")} shadow=${'$'}{plugins.hasPlugin("com.gradleup.shadow")}")
			"""
		)
		app.writeFile("src/main/java/org/example/app/App.java", "package org.example.app; public class App {}\n")
		app.gitInitAndCommit("init app")
		root.gitInitAndCommit("init root")

		// 1. Normal compilation / jar leaves both SpotBugs and Shadow unapplied and honors typed reactorModule settings.
		val normal = root.gradleRunner(":core:jar", ":core:testJar", ":app:compileJava").buildOk()
		assertTrue(normal.output.contains("PLUGINS spotbugs=false shadow=false"), normal.output)
		assertTrue(normal.output.contains("core (v1.0.1) -> Open-Source"), normal.output)
		val coreJar = File(core, "build/libs").listFiles()?.firstOrNull { it.name.endsWith(".jar") && !it.name.endsWith("-tests.jar") }
		assertNotNull(coreJar)
		val manifestText = java.util.jar.JarFile(coreJar!!).use { it.manifest.mainAttributes.getValue("Automatic-Module-Name") }
		assertEquals("org.example.custom.core", manifestText)

		// 2. Requesting spotbugs activates com.github.spotbugs lazily.
		val withSpotBugs = root.gradleRunner(":app:spotbugsMain", "--dry-run").buildOk()
		assertTrue(withSpotBugs.output.contains("PLUGINS spotbugs=true shadow=false"), withSpotBugs.output)

		// 3. Typed reactorViewPlan and releaseManifest tasks accept @Option CLI flags cleanly.
		val planOut = root.gradleRunner("reactorViewPlan", "--view=app", "--mode=dependencies", "--output=build/custom-plan.json").buildOk()
		assertTrue(File(root, "build/custom-plan.json").isFile, planOut.output)
		assertTrue(File(root, "build/custom-plan.json").readText().contains("\"core\""), File(root, "build/custom-plan.json").readText())

		root.gradleRunner("releaseManifest", "--module=core", "--version=2.3.4", "-PtargetJdk=21").buildOk()
		val parsed = readToml<ReleaseManifestFile>(File(root, "build/release/core/release-dependencies.toml"))
		assertEquals("core_jdk21.2.3.4", parsed.release.tag)
	}
}
