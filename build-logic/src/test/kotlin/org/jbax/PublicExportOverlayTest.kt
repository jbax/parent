package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Offline public export + private test overlay boundary.
class PublicExportOverlayTest {
	@TempDir lateinit var root: File

	@Test
	fun `public export omits tests and private overlay stays outside public origin`() {
		val reactor = root.dir("reactor")
		val module = reactor.dir("modules/sample")
		File(module, "build.gradle.kts").writeText("plugins { id(\"java\") }\nextra[\"isOss\"] = true\n")
		File(module, "src/main/java").mkdirs()
		File(module, "src/main/java/Public.java").writeText("public class Public {}\n")
		File(module, "src/test/java").mkdirs()
		File(module, "src/test/java/PrivateTest.java").writeText("public class PrivateTest {}\n")
		module.writeFile(".kotlin/cache.bin", "tmp")
		module.writeFile("out/classes.txt", "tmp")
		File(module, ".DS_Store").writeText("mac")
		File(module, "debug.log").writeText("log")
		module.writeFile("gradle/reactor.local.properties", "secret=1\n")
		File(reactor, "gradle").mkdirs()
		File(reactor, "gradle/reactor.properties").writeText("reactor.modules.dir=modules\n")
		val project = reactor.testProject()
		val exported = File(root, "export")
		val task = project.tasks.register("publicExport", PublicExportTask::class.java).get()
		task.module.set("sample"); task.output.set(exported.path)
		task.rootDir.set(reactor)
		task.reactorModules.from(File(reactor, "modules/sample"))
		task.export()
		assertTrue(File(exported, "src/main/java/Public.java").isFile)
		assertFalse(File(exported, "src/test").exists())
		assertFalse(File(exported, ".kotlin").exists())
		assertFalse(File(exported, "out").exists())
		assertFalse(File(exported, ".DS_Store").exists())
		assertFalse(File(exported, "debug.log").exists())
		assertFalse(File(exported, "gradle/reactor.local.properties").exists())

		val publicOrigin = File(root, "public-origin.git")
		val publicWork = File(root, "public-work")
		exported.gitInitAndCommit("public")
		GitRepo(root).run("clone", "--bare", exported.path, publicOrigin.path)
		GitRepo(root).run("clone", publicOrigin.path, publicWork.path)
		val overlay = publicWork.dir("src/test/java")
		File(overlay, "OverlayTest.java").writeText("public class OverlayTest {}\n")
		assertTrue(File(overlay, "OverlayTest.java").isFile)
		val publicLog = GitRepo(publicOrigin).run("log", "--all", "--name-only")
		assertFalse(publicLog.contains("src/test/"))
	}

	@Test
	fun `BuildScriptInspector exports publishing-conventions modules and excludes multi-line test dependencies from main deps`() {
		val reactor = root.dir("inspector-reactor")
		val module = reactor.dir("modules/oss-lib")
		module.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			dependencies {
				api(
					project(":core")
				)
				testImplementation(
					project(":test-helper")
				)
				testImplementation(
					testArtifacts(":base")
				)
			}
			"""
		)
		module.writeFile("src/main/java/PublicApi.java", "public class PublicApi {}\n")
		reactor.writeFile("gradle/reactor.properties", "reactor.modules.dir=modules\n")

		assertTrue(BuildScriptInspector.isPublishedOssLibrary(module))
		assertEquals(listOf("core"), module.declaredMainProjectDependencies())
		assertEquals(listOf("core", "test-helper", "base"), module.declaredProjectDependencies())

		val exported = File(root, "exported-oss-lib")
		val task = reactor.testProject().tasks.register("publicExportOss", PublicExportTask::class.java).get()
		task.module.set("oss-lib")
		task.output.set(exported.path)
		task.rootDir.set(reactor)
		task.reactorModules.from(module)
		task.export()
		assertTrue(File(exported, "src/main/java/PublicApi.java").isFile)
	}
}
