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
import java.util.*

class BackportRepositoryWireMockTest {
	@TempDir
	lateinit var projectDir: File
	private lateinit var server: WireMockServer

	@BeforeEach
	fun start() {
		server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(201)))
	}

	@AfterEach
	fun stop() = server.stop()

	private fun fixture(): File {
		val secrets = File.createTempFile("jbax-wiremock-secrets", ".properties").apply {
			writeText("reactor.publish.backport.username=user\nreactor.publish.backport.password=pass\n")
			deleteOnExit()
		}
		File(projectDir, ".gitignore").writeText("build/\n.gradle/\n")
		File(projectDir, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.publishing-conventions") }
			group = "org.jbax"
			version = "1.0.0"
			""".trimIndent()
		)
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(projectDir, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.publish.backport.url=http://127.0.0.1:${server.port()}/repo
			reactor.publish.backport.allow-insecure=true
			reactor.publish.require-tag=false
			reactor.secrets.file=${secrets.absolutePath}
			""".trimIndent()
		)
		projectDir.gitInitAndCommit()
		return secrets
	}

	private fun publish(): BuildResult =
		GradleRunner.create().withProjectDir(projectDir)
			.withArguments("publishMavenPublicationToBackportRepository", "--stacktrace", "-PtargetJdk=21")
			.withPluginClasspath().build()

	@Test
	fun `backport publish uses secrets, POM, and no module metadata`() {
		fixture()
		val result = publish()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val auth = "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray())
		server.verify(putRequestedFor(urlMatching("/repo/.*")).withHeader("Authorization", equalTo(auth)))
		val requests = server.allServeEvents.map { it.request }
		val pom = requests.firstOrNull { it.url.endsWith(".pom") }
		assertTrue(pom != null, "no POM upload")
		assertTrue(pom!!.bodyAsString.contains("<artifactId>fixture-jdk21</artifactId>"))
		assertTrue(requests.none { it.url.endsWith(".module") }, "Gradle module metadata was uploaded")
	}

	@Test
	fun `unauthorized repository fails without leaking password`() {
		fixture()
		server.resetAll()
		server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(401)))
		val result = runCatching { publish() }.exceptionOrNull()
		assertTrue(result != null)
		val text = result!!.message.orEmpty()
		assertTrue(text.contains("401") || text.contains("Unauthorized"))
		assertTrue(!text.contains("pass"))
	}
}
