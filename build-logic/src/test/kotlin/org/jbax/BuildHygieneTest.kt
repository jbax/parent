package org.jbax

import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.zip.*

class BuildHygieneTest {
	@TempDir lateinit var tempDir: File

	private fun kotlinFiles(relativeDir: String): List<File> =
		File(parentRepoDir(), relativeDir).walkTopDown().filter { it.isFile && it.extension in setOf("kt", "kts") }.toList()

	@Test
	fun `build files and templates contain ASCII characters only`() {
		val parent = parentRepoDir()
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
		val parent = parentRepoDir()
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
		val parent = parentRepoDir()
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
		val parent = parentRepoDir()
		val hits = File(parent, "build-logic/src/main").walkTopDown()
			.filter { it.isFile }
			.filter { it.readText(Charsets.UTF_8).contains("intellij-views") }
			.map { it.relativeTo(parent).invariantSeparatorsPath }
			.toList()
		assertTrue(hits.isEmpty(), "Hardcoded intellij-views found in: $hits")
	}

	@Test
	fun `viewsRoot defaults to build views and expands tilde`() {
		val project = tempDir.testProject()
		assertEquals(File(tempDir, "build/views").canonicalFile, viewsRoot(project, null).canonicalFile)

		File(tempDir, "gradle").mkdirs()
		File(tempDir, "gradle/reactor.properties").writeText("reactor.views.root=~/custom-views\n")
		assertEquals(
			File(System.getProperty("user.home"), "custom-views").canonicalFile,
			viewsRoot(project, null).canonicalFile
		)

		assertEquals(
			File(tempDir, "override-views").canonicalFile,
			viewsRoot(project, "override-views").canonicalFile
		)
	}

	@Test
	fun `reactor config layers common properties before profile properties`() {
		File(tempDir, "gradle").mkdirs()
		tempDir.writeLines(
			"gradle/reactor.common.properties",
			"""
			reactor.base.package=com.common
			reactor.target.jdk=25
			reactor.test.framework=junit
			"""
		)
		tempDir.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.target.jdk=27
			reactor.name=override-reactor
			"""
		)
		val project = tempDir.testProject()
		assertEquals("com.common", project.reactorValue("reactor.base.package", ""))
		assertEquals("junit", project.reactorValue("reactor.test.framework", ""))
		assertEquals("27", project.reactorValue("reactor.target.jdk", ""))
		assertEquals("override-reactor", project.reactorValue("reactor.name", ""))
	}

	@Test
	fun `resolveWorkspaceRoots orders parent, modules dir, and extension grandparents without duplicates`() {
		val ws = tempDir.dir("ws")
		val buildRoot = ws.dir("views/my-view")
		val realRepo = ws.dir("monorepo")
		val extDir = realRepo.dir("scripts/gradle-extensions")
		val secondExtDir = realRepo.dir("daily-ops/gradle-extensions")
		File(buildRoot, "gradle").mkdirs()
		buildRoot.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.modules.dir=${realRepo.path}
			reactor.extensions.dir=${extDir.path},${secondExtDir.path}
			"""
		)
		val project = buildRoot.testProject()
		val roots = project.reactorWorkspaceRoots()
		assertEquals(
			listOf(buildRoot.parentFile.canonicalFile, realRepo.canonicalFile),
			roots
		)
	}

	@Test
	fun `isWindowsOs matches Windows only and rejects Darwin and Unix`() {
		assertTrue(isWindowsOs("Windows 11"))
		assertTrue(isWindowsOs("windows server 2022"))
		assertFalse(isWindowsOs("Darwin"))
		assertFalse(isWindowsOs("Mac OS X"))
		assertFalse(isWindowsOs("Linux"))
		assertFalse(isWindowsOs(""))
	}

	@Test
	fun `build-logic runtime classpath contains only directories and readable jar archives`() {
		val cp = System.getProperty("buildLogic.runtimeClasspath") ?: fail("Missing buildLogic.runtimeClasspath system property")
		val invalid = mutableListOf<String>()
		cp.split(File.pathSeparatorChar).filter { it.isNotBlank() }.forEach { entry ->
			val file = File(entry)
			if (file.isDirectory) return@forEach
			if (!file.isFile || !file.name.endsWith(".jar", ignoreCase = true)) {
				invalid += "${file.name} (not a .jar archive)"
				return@forEach
			}
			runCatching { ZipFile(file).use { it.entries().hasMoreElements() } }
				.onFailure { invalid += "${file.name} (${it.javaClass.simpleName}: ${it.message})" }
		}
		assertTrue(
			invalid.isEmpty(),
			"Non-JAR or unreadable archives on build-logic runtimeClasspath (breaks Kotlin script compiler FastJarFileSystem):\n${invalid.joinToString("\n")}"
		)
	}
}
