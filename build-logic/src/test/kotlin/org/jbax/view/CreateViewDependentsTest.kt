package org.jbax.view

import groovy.json.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Self-contained temp reactor; no live reactor project is configured.
class CreateViewDependentsTest {
	@TempDir lateinit var root: File

	private fun fixture(): File {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(parent, "build.gradle.kts").writeText("// fixture\n")
		File(parent, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(parent, "gradle").mkdirs()
		File(parent, "build-logic").mkdirs()
		File(parent, "gradle.properties").writeText("")
		File(parent, "gradle/reactor.properties").writeText(
			"reactor.modules.dir=modules\nreactor.ignored.dirs=parent,gradle,build,.gradle,.git\n"
		)
		val modules = File(parent, "modules").apply { mkdirs() }
		val base = File(modules, "base").apply { mkdirs() }
		File(base, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		File(base, ".git").mkdirs()
		val text = File(modules, "text").apply { mkdirs() }
		File(text, "build.gradle.kts").writeText("dependencies { implementation(project(\":base\")) }\n")
		File(text, ".git").mkdirs()
		return parent
	}

	private fun task(parent: File): CreateViewTask {
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		return project.tasks.register("createView", CreateViewTask::class.java).get()
	}

	@Test
	fun `dependents plan includes target and dependent`() {
		val parent = fixture()
		val views = File(root, "views").apply { mkdirs() }
		val task = task(parent)
		task.module.set("base"); task.viewName.set("deps"); task.viewsRoot.set(views.path); task.dependents.set(true)
		task.createView()
		@Suppress("UNCHECKED_CAST")
		val manifest = JsonSlurper().parse(File(views, "deps/.view.json")) as Map<String, Any?>
		assertEquals(listOf("base", "text"), (manifest["modules"] as List<*>).map { it.toString() }.sorted())
	}

	@Test
	fun `view settings keep the parent plugins block and append the refresh hook exactly once`() {
		val parent = fixture()
		val parentSettings = """
			rootProject.name = "fixture"

			pluginManagement {
				includeBuild("build-logic")
			}

			plugins {
				id("org.jbax.shared-catalogs")
				id("org.jbax.reactor-view")
			}
		""".trimIndent() + "\n"
		File(parent, "settings.gradle.kts").writeText(parentSettings)
		val views = File(root, "views").apply { mkdirs() }
		val expected = parentSettings.trimEnd() + "\napply(from = \"../.view-refresh/hooked.settings.gradle.kts\")\n"

		repeat(2) {
			val task = task(parent)
			task.module.set("base"); task.viewName.set("hooked"); task.viewsRoot.set(views.path)
			task.createView()
			assertEquals(expected, File(views, "hooked/settings.gradle.kts").readText())
		}
		assertTrue(File(views, ".view-refresh/hooked.settings.gradle.kts").isFile)
	}

	@Test
	fun `overwrite guard rejects release-tag and invalid names mutate nothing`() {
		val parent = fixture()
		val views = File(root, "views").apply { mkdirs() }
		val existing = File(views, "existing").apply { mkdirs() }
		File(existing, "gradle.view.properties").writeText("reactor.view.kind=release-tag\n")
		val overwrite = task(parent)
		overwrite.module.set("base"); overwrite.viewName.set("existing"); overwrite.viewsRoot.set(views.path)
		assertThrows(GradleException::class.java) { overwrite.createView() }
		assertTrue(File(existing, "gradle.view.properties").readText().contains("release-tag"))

		listOf("..", ".").forEach { invalid ->
			val task = task(parent)
			task.module.set("base"); task.viewName.set(invalid); task.viewsRoot.set(views.path)
			assertThrows(GradleException::class.java) { task.createView() }
			assertTrue(!File(views, "deps").exists())
		}
	}
}
