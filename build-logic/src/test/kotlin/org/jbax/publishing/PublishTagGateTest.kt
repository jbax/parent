package org.jbax.publishing

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import org.gradle.testkit.runner.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Remote publish-gate tests: every rejection must occur before any HTTP request.
class PublishTagGateTest {
	@TempDir lateinit var projectDir: File
	private lateinit var server: WireMockServer

	@BeforeEach
	fun start() {
		server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(201)))
	}

	@AfterEach
	fun stop() = server.stop()

	private fun fixture(view: String? = null, missingSecrets: Boolean = false): GitRepo {
		File(projectDir, ".gitignore").writeText("build/\n.gradle/\n")
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText(
			"plugins { id(\"org.jbax.publishing-conventions\") }\ngroup = \"org.jbax\"\nversion = \"1.0.0\"\n"
		)
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(projectDir, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.publish.backport.url=http://127.0.0.1:${server.port()}/repo
			reactor.publish.backport.allow-insecure=true
			reactor.publish.require-tag=true
			${if (missingSecrets) "reactor.secrets.file=${projectDir.path}/missing.properties" else ""}
			""".trimIndent()
		)
		if (view != null) File(projectDir, "gradle.view.properties").writeText(view)
		return projectDir.gitInitAndCommit()
	}

	private fun run(): BuildResult = GradleRunner.create()
		.withProjectDir(projectDir)
		.withArguments("publishMavenPublicationToBackportRepository", "--stacktrace", "-PtargetJdk=21")
		.withPluginClasspath().buildAndFail()

	private fun assertRejectedBeforeHttp(result: BuildResult, contains: String) {
		assertTrue(result.output.contains(contains), result.output)
		assertTrue(server.allServeEvents.isEmpty(), "HTTP request was made before the gate failed")
	}

	@Test
	fun `shared view rejects remote publish before HTTP`() {
		fixture("reactor.view=text\nreactor.view.kind=shared\n", missingSecrets = true)
		assertRejectedBeforeHttp(run(), "shared view")
	}

	@Test
	fun `worktree view rejects remote publish before HTTP`() {
		fixture("reactor.view=text\nreactor.view.kind=worktree\nreactor.version.qualifier=2611250000\n", missingSecrets = true)
		assertRejectedBeforeHttp(run(), "Only the reactor or a release-tag")
	}

	@Test
	fun `untagged head rejects before secrets load`() {
		fixture(missingSecrets = true)
		val result = run()
		assertRejectedBeforeHttp(result, "not on an exact tag")
		assertTrue(!result.output.contains("secrets file"))
	}

	@Test
	fun `dirty head rejects before secrets load`() {
		fixture(missingSecrets = true).run("tag", "fixture_jdk21.1.0.0")
		File(projectDir, "build.gradle.kts").appendText("\n// dirty\n")
		val result = run()
		assertRejectedBeforeHttp(result, "working tree is not clean")
		assertTrue(!result.output.contains("secrets file"))
	}

	@Test
	fun `multiple exact tags reject before HTTP`() {
		val repo = fixture(missingSecrets = true)
		repo.run("tag", "fixture_jdk21.1.0.0")
		repo.run("tag", "fixture_jdk21.1.0.1")
		assertRejectedBeforeHttp(run(), "Multiple")
	}
}
