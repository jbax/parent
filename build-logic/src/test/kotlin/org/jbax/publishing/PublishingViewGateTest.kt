package org.jbax.publishing

import org.gradle.testkit.runner.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class PublishingViewGateTest {
	@TempDir lateinit var projectDir: File

	private fun fixture(view: String) {
		File(projectDir, ".gitignore").writeText("build/\n.gradle/\n")
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText(
			"plugins { id(\"org.jbax.publishing-conventions\") }\ngroup = \"org.jbax\"\nversion = \"1.0.0\"\n"
		)
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(projectDir, "gradle/reactor.properties").writeText("reactor.group=org.jbax\n")
		File(projectDir, "gradle.view.properties").writeText(view)
		projectDir.gitInitAndCommit()
	}

	private fun runner(vararg args: String) = GradleRunner.create().withProjectDir(projectDir)
		.withArguments(*args, "--stacktrace").withPluginClasspath()

	@Test
	fun `shared view refuses local publish`() {
		fixture("reactor.view=text\nreactor.view.kind=shared\n")
		val result = runner("publishToMavenLocal").buildAndFail()
		assertTrue(result.output.contains("shared view"))
	}

	@Test
	fun `release-tag view allows local publish`() {
		fixture("reactor.view=text\nreactor.view.kind=release-tag\n")
		val result = runner("publishToMavenLocal").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
	}

	@Test
	fun `worktree view allows local publish`() {
		fixture("reactor.view=text\nreactor.view.kind=worktree\nreactor.version.qualifier=2611250000\n")
		val result = runner("publishToMavenLocal").build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
	}
}
