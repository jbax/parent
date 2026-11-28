package org.jbax

import org.gradle.api.*
import org.gradle.testfixtures.*
import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Tests render-docs direct-edit detection, non-injected prose reverse-sync into templates,
/// build failure enforcement, and automatic execution on deployment activities (publish & publicExport).
class RenderDocsDriftTest {
	@TempDir lateinit var root: File

	private fun setupDocProject(initGit: Boolean = false): Triple<File, File, File> {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.target.jdk=27\n")
		val mod = File(root, "demo").apply { mkdirs() }
		File(mod, "build.gradle.kts").writeText("// demo\n")
		val sample = File(mod, "src/main/java/Sample.java").apply { parentFile.mkdirs() }
		sample.writeText(
			"""
			public class Sample {
				// ##CODE_START:hello
				String msg = "hello";
				// ##CODE_END:hello
			}
			""".trimIndent() + "\n"
		)
		val templatesDir = File(mod, "docs/templates").apply { mkdirs() }
		val template = File(templatesDir, "README.md")
		template.writeText(
			"""
			# Demo Module [version]

			Original intro paragraph.

			@@INCLUDE_SNIPPET(src/main/java/Sample.java, hello)

			Original closing note.
			""".trimIndent() + "\n"
		)
		if (initGit) mod.gitInitAndCommit("init demo", branch = "main")
		return Triple(parent, mod, template)
	}

	private fun runRender(parent: File, mod: File, checkOnly: Boolean = false) {
		val project = ProjectBuilder.builder().withProjectDir(mod).build()
		val task = project.tasks.register("render-docs", RenderDocsTask::class.java).get()
		task.projectRootDir.set(mod)
		task.reactorRootDir.set(root)
		task.buildRootDir.set(parent)
		task.ignoredDirs.set(reactorIgnoredDirectories)
		task.templatesRelativeDir.set("docs/templates")
		task.outputRelativeDir.set("docs")
		task.docVersion.set("1.2.3")
		task.propertiesMap.set(mapOf("reactor.target.jdk" to "27"))
		task.checkOnly.set(checkOnly)
		task.renderDocs()
	}

	@Test
	fun `direct prose edit to rendered README copies non-injected changes back into template and fails build`() {
		val (parent, mod, template) = setupDocProject()
		runRender(parent, mod)

		val readme = File(mod, "README.md")
		assertTrue(readme.readText().contains("Original intro paragraph."))
		assertTrue(readme.readText().contains("String msg = \"hello\";"))

		/// User edits rendered README.md directly (changing prose above and below the snippet).
		val edited = readme.readText()
			.replace("Original intro paragraph.", "Improved intro paragraph edited directly.")
			.replace("Original closing note.", "Updated closing note.\nAdded an extra prose line.")
		readme.writeText(edited)

		/// render-docs MUST copy non-injected prose into template AND fail the build!
		val err = assertThrows(GradleException::class.java) { runRender(parent, mod) }
		assertTrue(err.message!!.contains("Direct edit detected"), err.message)
		assertTrue(err.message!!.contains("Copied non-injected prose changes back into template"), err.message)

		val rescuedTemplate = template.readText()
		assertTrue(rescuedTemplate.contains("# Demo Module [version]"), rescuedTemplate)
		assertTrue(rescuedTemplate.contains("@@INCLUDE_SNIPPET(src/main/java/Sample.java, hello)"), rescuedTemplate)
		assertTrue(rescuedTemplate.contains("Improved intro paragraph edited directly."), rescuedTemplate)
		assertTrue(rescuedTemplate.contains("Updated closing note.\nAdded an extra prose line."), rescuedTemplate)
		assertFalse(rescuedTemplate.contains("Original intro paragraph."), rescuedTemplate)

		/// Re-running render-docs after reviewing the rescued template succeeds cleanly!
		runRender(parent, mod)
		val finalReadme = readme.readText()
		assertTrue(finalReadme.contains("Improved intro paragraph edited directly."), finalReadme)
		assertTrue(finalReadme.contains("String msg = \"hello\";"), finalReadme)
	}

	@Test
	fun `direct edit detected via git status even when build baseline state file is absent`() {
		val (parent, mod, template) = setupDocProject(initGit = true)
		runRender(parent, mod)
		val git = GitRepo(mod)
		git.run("add", ".")
		git.run("commit", "-m", "commit rendered docs")

		/// Wipe build/render-docs state (simulates fresh clone or after clean).
		File(mod, "build").deleteRecursively()

		/// Edit README.md directly without touching template.
		val readme = File(mod, "README.md")
		readme.writeText(readme.readText().replace("Original closing note.", "Git-detected direct prose edit."))

		val err = assertThrows(GradleException::class.java) { runRender(parent, mod) }
		assertTrue(err.message!!.contains("Direct edit detected"), err.message)
		assertTrue(template.readText().contains("Git-detected direct prose edit."), template.readText())
		assertTrue(template.readText().contains("@@INCLUDE_SNIPPET(src/main/java/Sample.java, hello)"), template.readText())
	}

	@Test
	fun `direct edit inside injected snippet preserves directive, rescues surrounding prose, and reports skipped region`() {
		val (parent, mod, template) = setupDocProject()
		runRender(parent, mod)

		val readme = File(mod, "README.md")
		val edited = readme.readText()
			.replace("Original intro paragraph.", "Rescued intro despite snippet edit.")
			.replace("String msg = \"hello\";", "String msg = \"hacked directly in readme\";")
			.replace("Original closing note.", "Rescued closing despite snippet edit.")
		readme.writeText(edited)

		val err = assertThrows(GradleException::class.java) { runRender(parent, mod) }
		assertTrue(err.message!!.contains("Could not backport edits inside injected region"), err.message)
		assertTrue(err.message!!.contains("@@INCLUDE_SNIPPET"), err.message)

		val rescuedTemplate = template.readText()
		assertTrue(rescuedTemplate.contains("Rescued intro despite snippet edit."), rescuedTemplate)
		assertTrue(rescuedTemplate.contains("Rescued closing despite snippet edit."), rescuedTemplate)
		assertTrue(rescuedTemplate.contains("@@INCLUDE_SNIPPET(src/main/java/Sample.java, hello)"), rescuedTemplate)
		assertFalse(rescuedTemplate.contains("hacked directly in readme"), rescuedTemplate)

		/// Re-running render-docs reconciles README.md back to authoritative snippet while keeping rescued prose.
		runRender(parent, mod)
		val reconciled = readme.readText()
		assertTrue(reconciled.contains("Rescued intro despite snippet edit."), reconciled)
		assertTrue(reconciled.contains("String msg = \"hello\";"), reconciled)
		assertFalse(reconciled.contains("hacked directly in readme"), reconciled)
	}

	@Test
	fun `check mode fails on stale rendered doc without reverting template edits`() {
		val (parent, mod, template) = setupDocProject()
		runRender(parent, mod)

		/// Edit template normally; do NOT run render-docs yet.
		template.writeText(template.readText().replace("Original intro paragraph.", "Intentional template update."))

		/// --check MUST fail without reverting the template back to old README prose!
		val err = assertThrows(GradleException::class.java) { runRender(parent, mod, checkOnly = true) }
		assertTrue(err.message!!.contains("out of date with template"), err.message)
		assertTrue(template.readText().contains("Intentional template update."), "check mode must never revert template edits")

		/// Normal render-docs updates README cleanly, then --check passes!
		runRender(parent, mod, checkOnly = false)
		assertTrue(File(mod, "README.md").readText().contains("Intentional template update."))
		runRender(parent, mod, checkOnly = true)
	}

	@Test
	fun `deployment activities publish and publicExport enforce render-docs check automatically`() {
		val reactor = File(root, "deploy-lab").apply { mkdirs() }
		val modDir = File(reactor, "modules/alpha").apply { mkdirs() }
		File(reactor, "gradle").mkdirs()
		File(reactor, "gradle/reactor.properties").writeText(
			"""
			reactor.modules.dir=modules
			reactor.group=org.example
			reactor.publish.require-tag=false
			reactor.publish.record-manifest=false
			reactor.publish.tasks=render-docs
			reactor.export.check-docs=true
			reactor.test.framework=none
			""".trimIndent() + "\n"
		)
		File(reactor, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "deploy-lab"
			dependencyResolutionManagement {
				versionCatalogs {
					create("libs") { version("java", "27") }
					create("release") {
						version("revision", "1.0")
						version("internal-release", "AUTO")
					}
				}
			}
			include(":alpha")
			project(":alpha").projectDir = file("modules/alpha")
			""".trimIndent() + "\n"
		)
		File(reactor, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(modDir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			version = "1.0.0"
			""".trimIndent() + "\n"
		)
		File(modDir, ".gitignore").writeText("build/\n.gradle/\n")
		File(modDir, "docs/templates").mkdirs()
		File(modDir, "docs/templates/README.md").writeText("# Alpha [version]\n\nHello alpha.\n")
		val modGit = modDir.gitInitAndCommit("init alpha", branch = "main")

		/// 1. publish fails before docs are rendered!
		val publishMissing = GradleRunner.create().withProjectDir(reactor)
			.withArguments(":alpha:publish", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(publishMissing.output.contains("Missing rendered document 'README.md'"), publishMissing.output)

		/// 2. publicExport fails before docs are rendered and creates NO output directory!
		val exportOut = File(root, "exported-alpha")
		val exportMissing = GradleRunner.create().withProjectDir(reactor)
			.withArguments("publicExport", "--module=alpha", "--output=${exportOut.absolutePath}", "--stacktrace")
			.withPluginClasspath().buildAndFail()
		assertTrue(exportMissing.output.contains("Missing rendered document 'README.md'"), exportMissing.output)
		assertFalse(exportOut.exists(), "publicExport must not create output when doc check fails")

		/// 3. Render docs, commit, and both publish & publicExport succeed!
		GradleRunner.create().withProjectDir(reactor)
			.withArguments(":alpha:render-docs", "--stacktrace").withPluginClasspath().build()
		modGit.run("add", ".")
		modGit.run("commit", "-m", "render docs")

		val publishOk = GradleRunner.create().withProjectDir(reactor)
			.withArguments(":alpha:publish", "--stacktrace").withPluginClasspath().build()
		assertTrue(publishOk.output.contains(":alpha:render-docs"), publishOk.output)

		val exportOk = GradleRunner.create().withProjectDir(reactor)
			.withArguments("publicExport", "--module=alpha", "--output=${exportOut.absolutePath}", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(exportOk.output.contains("BUILD SUCCESSFUL"), exportOk.output)
		assertTrue(File(exportOut, "README.md").isFile)

		/// 4. Direct edit to README.md blocks publish AND rescues prose back to template!
		File(modDir, "README.md").writeText("# Alpha 1.0.0\n\nDirectly edited prose before publish.\n")
		val publishDirectEdit = GradleRunner.create().withProjectDir(reactor)
			.withArguments(":alpha:publish", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(publishDirectEdit.output.contains("Direct edit detected"), publishDirectEdit.output)
		assertTrue(File(modDir, "docs/templates/README.md").readText().contains("Directly edited prose before publish."))

		/// 5. Removing render-docs from reactor.publish.tasks and disabling reactor.export.check-docs skips render-docs completely!
		File(modDir, "README.md").delete()
		modGit.run("add", "-A")
		modGit.run("commit", "-m", "remove rendered readme")
		val publishOptOut = GradleRunner.create().withProjectDir(reactor)
			.withArguments(":alpha:publish", "-Preactor.publish.tasks=", "--stacktrace")
			.withPluginClasspath().build()
		assertFalse(publishOptOut.output.contains(":alpha:render-docs"), publishOptOut.output)

		val exportOptOutDir = File(root, "exported-alpha-opt-out")
		val exportOptOut = GradleRunner.create().withProjectDir(reactor)
			.withArguments("publicExport", "--module=alpha", "--output=${exportOptOutDir.absolutePath}", "-Preactor.export.check-docs=false", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(exportOptOut.output.contains("BUILD SUCCESSFUL"), exportOptOut.output)
		assertTrue(exportOptOutDir.isDirectory)

		/// 6. Invalid boolean for reactor.export.check-docs fails loudly instead of defaulting silently.
		val badBool = GradleRunner.create().withProjectDir(reactor)
			.withArguments("publicExport", "--module=alpha", "--output=${File(root, "exported-bad").absolutePath}", "-Preactor.export.check-docs=yes", "--stacktrace")
			.withPluginClasspath().buildAndFail()
		assertTrue(badBool.output.contains("Invalid boolean for 'reactor.export.check-docs'"), badBool.output)
	}

	@Test
	fun `stale state file never overwrites newer template edits committed in git`() {
		val (parent, mod, template) = setupDocProject(initGit = true)
		runRender(parent, mod)
		val git = GitRepo(mod)
		git.run("add", ".")
		git.run("commit", "-m", "initial rendered docs")

		/// Simulate state.properties drifting behind an earlier rendered commit while README.md is clean in git.
		val stateFile = File(mod, "build/render-docs/state.properties")
		stateFile.writeText(
			"""
			README.md.rendered=0000000000000000000000000000000000000000000000000000000000000000
			README.md.template=1111111111111111111111111111111111111111111111111111111111111111
			""".trimIndent() + "\n"
		)

		/// User edits the template and commits it before re-running render-docs.
		template.writeText(template.readText().replace("Original intro paragraph.", "Personal template comment that must never be nuked."))
		git.run("add", "docs/templates/README.md")
		git.run("commit", "-m", "user template edits")

		/// render-docs MUST render forward from the template instead of reverse-syncing old README prose back!
		runRender(parent, mod)
		assertTrue(template.readText().contains("Personal template comment that must never be nuked."), template.readText())
		assertTrue(File(mod, "README.md").readText().contains("Personal template comment that must never be nuked."))
	}

	@Test
	fun `editing both template and rendered doc fails with conflict without overwriting template`() {
		val (parent, mod, template) = setupDocProject(initGit = true)
		runRender(parent, mod)
		val git = GitRepo(mod)
		git.run("add", ".")
		git.run("commit", "-m", "commit rendered docs")

		/// Modify BOTH template and rendered README locally.
		template.writeText(template.readText().replace("Original intro paragraph.", "New template intro."))
		val readme = File(mod, "README.md")
		readme.writeText(readme.readText().replace("Original closing note.", "Direct readme closing edit."))

		val err = assertThrows(GradleException::class.java) { runRender(parent, mod) }
		assertTrue(err.message!!.contains("Conflict detected"), err.message)
		assertTrue(template.readText().contains("New template intro."), "conflict must never overwrite template edits")
		assertFalse(template.readText().contains("Direct readme closing edit."), "conflict must not blindly merge rendered prose over edited template")
	}
}
