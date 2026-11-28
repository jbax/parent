package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class ReleaseManifestTaskTest {
	@TempDir lateinit var projectDir: File

	private fun fixture(
		cycle: Boolean = false,
		oss: Boolean = true,
		baseOss: Boolean = oss,
		textDependencies: String = "",
		helperDependencies: String = "",
		includeHelperInReactor: Boolean = false,
		helperTag: String? = null
	): String {
		File(projectDir, "settings.gradle.kts").writeText(
			"rootProject.name = \"reactor\"\ninclude(\":base\", \":text\", \":helper\")\n"
		)
		File(projectDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		val helperDir = File(projectDir, "helper").apply { mkdirs() }
		File(helperDir, "build.gradle.kts").writeText("plugins { id(\"java\") }\n$helperDependencies")
		val helperRepo = helperDir.gitInitAndCommit("helper")
		if (helperTag != null) helperRepo.run("tag", helperTag)
		val helperSha = helperRepo.run("rev-parse", "HEAD")
		listOf("base", "text").forEach { module ->
			val dir = File(projectDir, module).apply { mkdirs() }
			val dependencies = when {
				cycle -> "dependencies { implementation(project(\":${if (module == "base") "text" else "base"}\")) }\n"
				module == "text" -> "dependencies { implementation(project(\":base\")) }\n"
				else -> ""
			}
			File(dir, "build.gradle.kts").writeText(
				"plugins { id(\"java\") }\n" +
					(if (if (module == "base") baseOss else oss) "extra[\"isOss\"] = true\n" else "") + dependencies + (if (module == "text") textDependencies else "")
			)
			dir.gitInitAndCommit("module")
		}
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		val ignored = if (includeHelperInReactor) {
			"parent,gradle,build,.gradle,.git,modules"
		} else {
			"parent,gradle,build,.gradle,.git,modules,helper"
		}
		File(projectDir, "gradle/reactor.properties").writeText(
			"reactor.group=org.jbax\nreactor.modules.dir=.\nreactor.ignored.dirs=$ignored\n"
		)
		File(projectDir, "gradle.properties").writeText("reactor.release.module=text\nreactor.release.version=1.0.0\n")
		projectDir.gitInitAndCommit()
		return helperSha
	}

	private fun runner(vararg args: String) = GradleRunner.create().withProjectDir(projectDir)
		.withArguments(*args, "--stacktrace", "-PtargetJdk=21").withPluginClasspath()

	@Test
	fun `release manifest rejects cyclic production dependencies`() {
		fixture(cycle = true)
		val result = runner("releaseManifest").buildAndFail()
		assertTrue(result.output.contains("cyclic production dependencies"))
	}

	@Test
	fun `release manifest rejects non-oss modules`() {
		fixture(oss = false)
		val result = runner("releaseManifest").buildAndFail()
		assertTrue(result.output.contains("non-OSS") || result.output.contains("non-oss"))
	}

	@Test
	fun `release manifest writes reused tag TOML`() {
		fixture()
		val reuse = File(projectDir, "reuse.properties").apply { writeText("base=base_jdk21.9.9.9\n") }
		val result = runner("releaseManifest", "-Preactor.release.tags.file=${reuse.path}").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val toml = File(projectDir, "build/release/text/release-dependencies.toml").readText()
		assertTrue(toml.contains("base = \"base_jdk21.9.9.9\""))
		assertFalse(toml.contains("[test-dependencies]"), toml)
	}

	@Test
	fun `release manifest rejects transitive non-oss dependency`() {
		fixture(oss = true, baseOss = false)
		val result = runner("releaseManifest").buildAndFail()
		assertTrue(result.output.contains("non-OSS") || result.output.contains("non-oss"))
	}

	@Test
	fun `release manifest records test-only dependencies separately even with test cycles`() {
		val helperSha = fixture(
			textDependencies = "dependencies { testImplementation(project(\":helper\")) }\n",
			helperDependencies = "dependencies { implementation(project(\":text\")) }\n",
			includeHelperInReactor = true
		)
		val result = runner("releaseManifest").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val toml = File(projectDir, "build/release/text/release-dependencies.toml").readText()
		assertTrue(toml.contains("[dependencies]\nbase = \"base_jdk21.1.0.0\""), toml)
		assertTrue(toml.contains("[test-dependencies]\nhelper = \"$helperSha\""), toml)
	}

	@Test
	fun `release manifest records exact matching tag for tagged test-only dependency`() {
		fixture(
			textDependencies = "dependencies { testImplementation(project(\":helper\")) }\n",
			includeHelperInReactor = true,
			helperTag = "helper_jdk21.0.5.0"
		)
		val result = runner("releaseManifest").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val toml = File(projectDir, "build/release/text/release-dependencies.toml").readText()
		assertTrue(toml.contains("[test-dependencies]\nhelper = \"helper_jdk21.0.5.0\""), toml)
	}

	@Test
	fun `release manifest rejects unknown project dependency`() {
		fixture(textDependencies = "dependencies { testImplementation(project(\":helper\")) }\n", includeHelperInReactor = false)
		val result = runner("releaseManifest").buildAndFail()
		assertTrue(result.output.contains("unknown project dependencies"), result.output)
	}

	@Test
	fun `findProject conditional test helper does not trip guard`() {
		fixture(textDependencies = "dependencies { findProject(\":helper\")?.let { testImplementation(it) } }\n")
		val result = runner("releaseManifest").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
	}

	@Test
	fun `release manifest rejects wrong jdk reused tag`() {
		fixture()
		val reuse = File(projectDir, "reuse.properties").apply { writeText("base=base_jdk27.1.0.0\n") }
		val result = runner("releaseManifest", "-Preactor.release.tags.file=${reuse.path}").buildAndFail()
		assertTrue(result.output.contains("does not match base_jdk21"))
	}

	@Test
	fun `release manifest honors configured reactor release tag format and createView registers under arbitrary root dir`() {
		fixture()
		File(projectDir, "build-logic").mkdirs()
		File(projectDir, "gradle/reactor.properties").appendText("reactor.release.tag.format=v{version}\n")
		val result = runner("releaseManifest").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val toml = File(projectDir, "build/release/text/release-dependencies.toml").readText()
		assertTrue(toml.contains("tag = \"v1.0.0\""), toml)
		assertTrue(toml.contains("tagFormat = \"v{version}\""), toml)
		assertTrue(toml.contains("base = \"v1.0.0\""), toml)

		val tasksOut = runner("tasks", "--all").build().output
		assertTrue(tasksOut.contains("createView"), tasksOut)
	}
}
