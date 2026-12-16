package org.jbax.view

import org.gradle.api.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Self-contained temp reactor; no live reactor project is configured.
class CreateViewDependentsTest {
	@TempDir lateinit var root: File

	private fun parentScaffold(dirName: String = "parent"): File {
		val parent = root.dir(dirName)
		parent.writeFixtureSettings()
		File(parent, "build.gradle.kts").writeText("// fixture\n")
		parent.writeFakeWrapper()
		File(parent, "gradle").mkdirs()
		File(parent, "build-logic").mkdirs()
		File(parent, "gradle.properties").writeText("")
		File(parent, "gradle/reactor.properties").writeText(
			"reactor.modules.dir=modules\nreactor.ignored.dirs=parent,gradle,build,.gradle,.git\n"
		)
		return parent
	}

	private fun fixture(): File {
		val parent = parentScaffold()
		val modules = parent.dir("modules")
		val base = modules.dir("base")
		File(base, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		File(base, ".git").mkdirs()
		val text = modules.dir("text")
		File(text, "build.gradle.kts").writeText("dependencies { implementation(project(\":base\")) }\n")
		File(text, ".git").mkdirs()
		return parent
	}

	private fun task(parent: File): CreateViewTask {
		val project = parent.testProject()
		return project.tasks.register("createView", CreateViewTask::class.java).get()
	}

	@Test
	fun `dependents plan includes target and dependent`() {
		val parent = fixture()
		val views = root.dir("views")
		val task = task(parent)
		task.module.set("base"); task.viewName.set("deps"); task.viewsRoot.set(views.path); task.dependents.set(true)
		task.createView()
		val manifest = readJson<Map<String, Any?>>(File(views, "deps/.view.json"))
		assertEquals(listOf("base", "text"), (manifest["modules"] as List<*>).map { it.toString() }.sorted())
	}

	@Test
	fun `view settings keep the parent plugins block cleanly, point directly at live parent build-logic, and record reactor view parent dir without refresh scripts`() {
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
		val views = root.dir("views")
		val expectedSettings = parentSettings.replace(
			"includeBuild(\"build-logic\")",
			"includeBuild(\"${parent.canonicalFile.unixPath}/build-logic\")"
		)

		repeat(2) {
			val task = task(parent)
			task.module.set("base"); task.viewName.set("hooked"); task.viewsRoot.set(views.path)
			task.createView()
			assertEquals(expectedSettings, File(views, "hooked/settings.gradle.kts").readText())
		}
		assertFalse(File(views, "hooked/build-logic").exists(), "SHARED views must not copy build-logic/")
		assertEquals(parent.canonicalFile.unixPath, readPropertiesFile(File(views, "hooked/gradle.view.properties"))[ReactorConfig.KEY_VIEW_PARENT_DIR])
		assertFalse(File(views, ".view-refresh").exists())
	}

	@Test
	fun `overwrite guard rejects release-tag and invalid names mutate nothing`() {
		val parent = fixture()
		val views = root.dir("views")
		val existing = views.dir("existing")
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

	@Test
	fun `createView --all includes every discovered reactor module and clones and merges cleanly`() {
		val parent = parentScaffold("parent-all")
		val modulesDir = parent.dir("modules")
		val base = root.initModuleRepo("base", modulesDir)
		val text = root.initModuleRepo("text", modulesDir)
		GitRepo(text).commitFile("build.gradle.kts", "dependencies { implementation(project(\":base\")) }\n", "depend on base")
		val standalone = root.initModuleRepo("standalone", modulesDir)

		val views = root.dir("views-all")
		val proj = parent.testProject()

		expectGradleFailure("Cannot combine --all with --module") {
			proj.tasks.register("createAllWithModule", CreateViewTask::class.java).get().apply {
				all.set(true); module.set("base"); viewsRoot.set(views.path)
			}.createView()
		}
		expectGradleFailure("Cannot combine --all with --dependents") {
			proj.tasks.register("createAllWithDependents", CreateViewTask::class.java).get().apply {
				all.set(true); dependents.set(true); viewsRoot.set(views.path)
			}.createView()
		}

		// Create shared full-reactor view with default name `all`.
		proj.tasks.register("createAllView", CreateViewTask::class.java).get().apply {
			all.set(true); viewsRoot.set(views.path)
		}.createView()

		val sharedAll = File(views, "all")
		val sharedManifest = ViewManifest.read(sharedAll)
		assertEquals(ReactorViewKind.SHARED, sharedManifest.kind)
		assertEquals(listOf("base", "standalone", "text"), sharedManifest.modules.sorted())
		assertEquals("base,standalone,text", readPropertiesFile(sharedAll.viewPropsFile)[ReactorConfig.KEY_VIEW])

		// Clone the full-reactor shared view, edit disjoint modules, and merge atomically back into main.
		proj.tasks.register("cloneAllView", ViewCloneTask::class.java).get().apply {
			sourceView.set("all"); slug.set("cleanup-sweep"); viewsRoot.set(views.path)
		}.cloneView()

		val cloneDir = File(views, "cleanup-sweep")
		assertEquals(listOf("base", "standalone", "text"), ViewManifest.read(cloneDir).modules.sorted())
		GitRepo(File(cloneDir, "modules/base")).commitFile("base-sweep.txt", "clean\n", "base sweep")
		GitRepo(File(cloneDir, "modules/standalone")).commitFile("standalone-sweep.txt", "clean\n", "standalone sweep")

		proj.tasks.register("mergeAllView", ViewMergeTask::class.java).get().apply {
			view.set("cleanup-sweep"); viewsRoot.set(views.path)
		}.mergeView()

		assertTrue(File(base, "base-sweep.txt").isFile)
		assertTrue(File(standalone, "standalone-sweep.txt").isFile)
		assertFalse(cloneDir.exists())
	}
}
