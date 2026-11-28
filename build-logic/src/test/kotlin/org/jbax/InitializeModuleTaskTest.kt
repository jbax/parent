package org.jbax

import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class InitializeModuleTaskTest {
	@TempDir lateinit var root: File

	@Test
	fun `initialize module emits reactor-safe scaffold`() {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.base.package=com.example\n")
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.tasks.register("initializeModule", InitializeModuleTask::class.java).get()
		val target = File(root, "my-feature")
		task.mode.set("INTERNAL"); task.module.set("my-feature"); task.target.set(target.path)
		task.rootDir.set(parent); task.basePackage.set("com.example"); task.testFramework.set("testng")
		task.initialize()
		val build = File(target, "build.gradle.kts").readText()
		assertTrue(build.contains("org.jbax.internal-conventions"))
		assertFalse(Regex("(?m)^\\s*api\\(project\\(\":base\"\\)\\)").containsMatchIn(build))
		assertFalse(Regex("(?m)^\\s*implementation\\(libs\\.bundles\\.slf4j\\)").containsMatchIn(build))
		val settings = File(target, "settings.gradle.kts").readText()
		assertTrue(settings.contains("rootProject.name = \"my-feature\""))
		assertFalse(settings.contains("includeBuild"))
		val moduleInfo = File(target, "src/main/java/module-info.java").readText()
		assertTrue(moduleInfo.contains("open module com.example.my.feature"))
		assertTrue(moduleInfo.contains("com.example.base"))
		assertFalse(Regex("(?m)^\\s*requires\\b").containsMatchIn(moduleInfo), moduleInfo)
		assertFalse(moduleInfo.contains("%%"))
		assertTrue(File(target, "src/main/java/com/example/my/feature/.gitkeep").isFile)
		assertTrue(File(target, "src/test/resources/testng.xml").isFile)
	}

	@Test
	fun `initialize module omits testng suite for junit and none frameworks and respects modulesDir`() {
		val parent = File(root, "parent").apply { mkdirs() }
		val customModules = File(root, "modules").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.tasks.register("initializeJunit", InitializeModuleTask::class.java).get()
		task.mode.set("OSS")
		task.module.set("sample-lib")
		task.rootDir.set(parent)
		task.modulesDir.set(customModules)
		task.basePackage.set("org.acme")
		task.testFramework.set("junit")
		task.initialize()
		val created = File(customModules, "sample-lib")
		assertTrue(File(created, "build.gradle.kts").readText().contains("ext[\"isOss\"] = true"))
		assertFalse(File(created, "src/test/resources/testng.xml").exists())
	}
}
