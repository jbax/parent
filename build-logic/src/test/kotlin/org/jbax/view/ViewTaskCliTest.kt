package org.jbax.view

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// CLI-level checks in an isolated fixture, not the live reactor.
class ViewTaskCliTest {
	@TempDir
	lateinit var projectDir: File

	private fun fixture() {
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
	}

	private fun runner(vararg args: String) = GradleRunner.create()
		.withProjectDir(projectDir)
		.withArguments(*args, "--stacktrace")
		.withPluginClasspath()

	private fun run(vararg args: String) = runner(*args).buildAndFail()

	@Test
	fun `missing viewSync argument prints usage and available views`() {
		fixture()
		val result = run("viewSync", "--views-root=${File(projectDir, "views").path}")
		assertTrue(result.output.contains("Usage: ./gradlew viewSync"))
		assertTrue(result.output.contains("Worktree views"))
	}

	@Test
	fun `viewStatus derives the current view from the project directory`() {
		fixture()
		File(projectDir, ".view.json").writeText(
			"""{"schema":1,"kind":"shared","view":"fixture","targets":[],"modules":[],"participants":[]}"""
		)
		val result = runner("viewStatus", "--json").build()
		assertTrue(result.output.contains("fixture"))
		assertTrue(result.output.contains("\"participants\""))
	}

	@Test
	fun `missing viewClone source prints shared view list`() {
		fixture()
		val result = run("viewClone", "--slug=test", "--views-root=${File(projectDir, "views").path}")
		assertTrue(result.output.contains("Usage: ./gradlew viewClone"))
		assertTrue(result.output.contains("Shared views"))
	}
}
