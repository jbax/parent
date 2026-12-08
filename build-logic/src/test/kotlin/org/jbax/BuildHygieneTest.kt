package org.jbax

import org.gradle.testfixtures.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class BuildHygieneTest {
	@TempDir lateinit var tempDir: File

	private fun parentDir(): File = File(System.getProperty("user.dir")).canonicalFile.parentFile

	private fun kotlinFiles(relativeDir: String): List<File> =
		File(parentDir(), relativeDir).walkTopDown().filter { it.isFile && it.extension in setOf("kt", "kts") }.toList()

	@Test
	fun `build files and templates contain ASCII characters only`() {
		val parent = parentDir()
		val roots = listOf(
			File(parent, "build-logic/src/main"),
			File(parent, "build-logic/src/test"),
			File(parent, "build-logic/build.gradle.kts"),
			File(parent, "build-logic/settings.gradle.kts"),
			File(parent, "gradle"),
			File(parent, "templates"),
			File(parent, "docs/templates"),
			File(parent, "settings.gradle.kts"),
			File(parent, "build.gradle.kts"),
			File(parent, "gradle.properties")
		).filter { it.exists() }

		val violations = mutableListOf<String>()
		roots.forEach { root ->
			val files = if (root.isFile) listOf(root) else root.walkTopDown().filter { it.isFile }.toList()
			files.filter { file ->
				file.extension !in setOf("jar", "png", "zip") &&
					!(file.parentFile.name == "gradle" && file.name.startsWith("reactor") && file.extension == "properties") &&
					!file.name.endsWith(".local.properties")
			}.forEach { file ->
				file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
					val nonAscii = line.filter { it.code > 127 }
					if (nonAscii.isNotEmpty()) {
						violations += "${file.relativeTo(parent).invariantSeparatorsPath}:${idx + 1}: $nonAscii"
					}
				}
			}
		}
		assertTrue(violations.isEmpty(), "Non-ASCII characters found:\n${violations.joinToString("\n")}")
	}

	@Test
	fun `build logic sources and tests use star imports, triple-slash docs, tabs, and lazy task registration`() {
		val parent = parentDir()
		val singleImports = mutableListOf<String>()
		val blockDocs = mutableListOf<String>()
		val spaceIndents = mutableListOf<String>()
		val deprecatedCreates = mutableListOf<String>()
		val rawGitProcesses = mutableListOf<String>()
		val mainFiles = kotlinFiles("build-logic/src/main/kotlin")
		val testFiles = kotlinFiles("build-logic/src/test/kotlin")
		val gradleFiles = mainFiles + testFiles + listOf(
			File(parent, "settings.gradle.kts"),
			File(parent, "build.gradle.kts"),
			File(parent, "build-logic/build.gradle.kts"),
			File(parent, "build-logic/settings.gradle.kts")
		).filter { it.isFile }

		gradleFiles.forEach { file ->
			val rel = file.relativeTo(parent).invariantSeparatorsPath
			file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
				if (Regex("""^import\s+[^\s*]+$""").matches(line.trim())) singleImports += "$rel:${idx + 1}: $line"
				if (line.trimStart().startsWith("/**")) blockDocs += "$rel:${idx + 1}: $line"
				if (line.startsWith("    ")) spaceIndents += "$rel:${idx + 1}"
				if (line.contains("tasks.create(") && file.name != "BuildHygieneTest.kt") deprecatedCreates += "$rel:${idx + 1}: $line"
				if (file.name != "GitRepo.kt" && file.name != "BuildHygieneTest.kt" &&
					(line.contains("ProcessBuilder(\"git\"") || line.contains("ProcessBuilder(listOf(\"git\""))
				) {
					rawGitProcesses += "$rel:${idx + 1}: $line"
				}
			}
		}
		assertTrue(singleImports.isEmpty(), "Single-class imports found:\n${singleImports.joinToString("\n")}")
		assertTrue(blockDocs.isEmpty(), "Block /** */ doc comments found:\n${blockDocs.joinToString("\n")}")
		assertTrue(spaceIndents.isEmpty(), "4-space indentation found (use tabs):\n${spaceIndents.joinToString("\n")}")
		assertTrue(deprecatedCreates.isEmpty(), "Deprecated tasks.create(...) found:\n${deprecatedCreates.joinToString("\n")}")
		assertTrue(rawGitProcesses.isEmpty(), "Raw git ProcessBuilder found outside GitRepo:\n${rawGitProcesses.joinToString("\n")}")
	}

	@Test
	fun `every reactor properties entry has a documentation comment above it`() {
		val parent = parentDir()
		val files = listOf(
			File(parent, "gradle/reactor.properties"),
			File(parent, "templates/reactor.properties.common"),
			File(parent, "templates/reactor.properties.private"),
			File(parent, "templates/reactor.properties.public")
		).filter { it.isFile }
		val undocumented = mutableListOf<String>()
		files.forEach { file ->
			val lines = file.readLines(Charsets.UTF_8)
			lines.forEachIndexed { idx, line ->
				val trimmed = line.trim()
				if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && '=' in trimmed) {
					var cursor = idx - 1
					while (cursor >= 0 && lines[cursor].trim().let { it.isNotEmpty() && !it.startsWith("#") && '=' in it }) {
						cursor--
					}
					val header = if (cursor >= 0) lines[cursor].trim() else ""
					if (!header.startsWith("#")) {
						undocumented += "${file.relativeTo(parent).invariantSeparatorsPath}:${idx + 1}: $trimmed"
					}
				}
			}
		}
		assertTrue(undocumented.isEmpty(), "Undocumented properties found:\n${undocumented.joinToString("\n")}")
	}

	@Test
	fun `build logic has no hardcoded intellij views path`() {
		val parent = parentDir()
		val hits = File(parent, "build-logic/src/main").walkTopDown()
			.filter { it.isFile }
			.filter { it.readText(Charsets.UTF_8).contains("intellij-views") }
			.map { it.relativeTo(parent).invariantSeparatorsPath }
			.toList()
		assertTrue(hits.isEmpty(), "Hardcoded intellij-views found in: $hits")
	}

	@Test
	fun `viewsRoot defaults to build views and expands tilde`() {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		assertEquals(File(tempDir, "build/views").canonicalFile, ViewSupport.viewsRoot(project, null).canonicalFile)

		File(tempDir, "gradle").mkdirs()
		File(tempDir, "gradle/reactor.properties").writeText("reactor.views.root=~/custom-views\n")
		assertEquals(
			File(System.getProperty("user.home"), "custom-views").canonicalFile,
			ViewSupport.viewsRoot(project, null).canonicalFile
		)

		assertEquals(
			File(tempDir, "override-views").canonicalFile,
			ViewSupport.viewsRoot(project, "override-views").canonicalFile
		)
	}

	@Test
	fun `reactor config layers common properties before profile properties`() {
		File(tempDir, "gradle").mkdirs()
		File(tempDir, "gradle/reactor.common.properties").writeText(
			"""
			reactor.base.package=com.common
			reactor.target.jdk=25
			reactor.test.framework=junit
			""".trimIndent() + "\n"
		)
		File(tempDir, "gradle/reactor.properties").writeText(
			"""
			reactor.target.jdk=27
			reactor.name=override-reactor
			""".trimIndent() + "\n"
		)
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		assertEquals("com.common", project.reactorValue("reactor.base.package", ""))
		assertEquals("junit", project.reactorValue("reactor.test.framework", ""))
		assertEquals("27", project.reactorValue("reactor.target.jdk", ""))
		assertEquals("override-reactor", project.reactorValue("reactor.name", ""))
	}

	@Test
	fun `resolveWorkspaceRoots orders parent, modules dir, and extension grandparents without duplicates`() {
		val ws = File(tempDir, "ws").apply { mkdirs() }
		val buildRoot = File(ws, "views/my-view").apply { mkdirs() }
		val realRepo = File(ws, "monorepo").apply { mkdirs() }
		val extDir = File(realRepo, "scripts/gradle-extensions").apply { mkdirs() }
		val secondExtDir = File(realRepo, "daily-ops/gradle-extensions").apply { mkdirs() }
		File(buildRoot, "gradle").mkdirs()
		File(buildRoot, "gradle/reactor.properties").writeText(
			"""
			reactor.modules.dir=${realRepo.path}
			reactor.extensions.dir=${extDir.path},${secondExtDir.path}
			""".trimIndent() + "\n"
		)
		val project = ProjectBuilder.builder().withProjectDir(buildRoot).build()
		val roots = project.reactorWorkspaceRoots()
		assertEquals(
			listOf(buildRoot.parentFile.canonicalFile, realRepo.canonicalFile),
			roots
		)
	}
}
