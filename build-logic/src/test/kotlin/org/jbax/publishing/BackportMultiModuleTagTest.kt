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

class BackportMultiModuleTagTest {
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

	@Test
	fun `multi-module backport publishes tagged text POM with base dependency`() {
		val secrets = File.createTempFile("jbax-secrets", ".properties").apply {
			writeText("reactor.publish.backport.username=user\nreactor.publish.backport.password=pass\n")
			deleteOnExit()
		}
		File(projectDir, ".gitignore").writeText("build/\n.gradle/\n")
		File(projectDir, "settings.gradle.kts").writeText("""
			rootProject.name = "reactor"
			include(":base", ":text")
			dependencyResolutionManagement {
				versionCatalogs {
					create("release") { version("revision", "0.0.0") }
					create("libs") { version("java", "27") }
				}
			}
		""".trimIndent())
		File(projectDir, "build.gradle.kts").writeText("allprojects { group = \"org.jbax\" }\n")
		listOf("base", "text").forEach { module ->
			File(projectDir, module).mkdirs()
			val dependency = if (module == "text") "dependencies { implementation(project(\":base\")) }\n" else ""
			File(File(projectDir, module), "build.gradle.kts").writeText(
				"plugins { id(\"java\"); id(\"org.jbax.versioning-conventions\"); id(\"org.jbax.publishing-conventions\") }\nextra[\"isOss\"] = true\n$dependency"
			)
		}
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(projectDir, "gradle.view.properties").writeText("reactor.view=text\nreactor.view.kind=release-tag\n")
		File(projectDir, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.publish.backport.url=http://127.0.0.1:${server.port()}/repo
			reactor.publish.backport.allow-insecure=true
			reactor.publish.require-tag=true
			reactor.version.tag-based=true
			reactor.secrets.file=${secrets.absolutePath}
			""".trimIndent()
		)
		listOf("base", "text").forEach { module ->
			val moduleDir = File(projectDir, module)
			File(moduleDir, ".gitignore").writeText("build/\n.gradle/\n")
			moduleDir.gitInitAndCommit().run("tag", "${module}_jdk21.1.0.0")
		}
		val result = GradleRunner.create().withProjectDir(projectDir)
			.withArguments(":text:publishMavenPublicationToBackportRepository", "--stacktrace", "-PtargetJdk=21")
			.withPluginClasspath().build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		val pom = server.allServeEvents.map { it.request }.first { it.url.endsWith(".pom") }
		assertTrue(pom.url.endsWith("text-jdk21-1.0.0.pom"), pom.url)
		assertTrue(pom.bodyAsString.contains("<artifactId>base-jdk21</artifactId>"), pom.bodyAsString)
	}
}
