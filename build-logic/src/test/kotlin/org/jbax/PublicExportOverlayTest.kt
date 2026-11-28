package org.jbax

import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Offline public export + private test overlay boundary.
class PublicExportOverlayTest {
	@TempDir lateinit var root: File

	@Test
	fun `public export omits tests and private overlay stays outside public origin`() {
		val reactor = File(root, "reactor").apply { mkdirs() }
		val module = File(reactor, "modules/sample").apply { mkdirs() }
		File(module, "build.gradle.kts").writeText("plugins { id(\"java\") }\nextra[\"isOss\"] = true\n")
		File(module, "src/main/java").mkdirs()
		File(module, "src/main/java/Public.java").writeText("public class Public {}\n")
		File(module, "src/test/java").mkdirs()
		File(module, "src/test/java/PrivateTest.java").writeText("public class PrivateTest {}\n")
		File(module, ".kotlin/cache.bin").apply { parentFile.mkdirs(); writeText("tmp") }
		File(module, "out/classes.txt").apply { parentFile.mkdirs(); writeText("tmp") }
		File(module, ".DS_Store").writeText("mac")
		File(module, "debug.log").writeText("log")
		File(module, "gradle/reactor.local.properties").apply { parentFile.mkdirs(); writeText("secret=1\n") }
		File(reactor, "gradle").mkdirs()
		File(reactor, "gradle/reactor.properties").writeText("reactor.modules.dir=modules\n")
		val project = ProjectBuilder.builder().withProjectDir(reactor).build()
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
		exported.gitInitAndCommit("public", branch = "main")
		GitRepo(root).run("clone", "--bare", exported.path, publicOrigin.path)
		GitRepo(root).run("clone", publicOrigin.path, publicWork.path)
		val overlay = File(publicWork, "src/test/java").apply { mkdirs() }
		File(overlay, "OverlayTest.java").writeText("public class OverlayTest {}\n")
		assertTrue(File(overlay, "OverlayTest.java").isFile)
		val publicLog = GitRepo(publicOrigin).run("log", "--all", "--name-only")
		assertFalse(publicLog.contains("src/test/"))
	}
}
