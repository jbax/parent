package org.jbax

import org.gradle.api.*
import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class ReactorSecretsTest {
	@TempDir lateinit var dir: File

	private fun project(config: String): Project {
		File(dir, "gradle").mkdirs()
		File(dir, "gradle/reactor.properties").writeText(config)
		return ProjectBuilder.builder().withProjectDir(dir).build()
	}

	@Test
	fun `secrets file inside git is rejected unless allowed`() {
		val secrets = File(dir, "secrets.properties").apply { writeText("a=b\n") }
		File(dir, ".git").mkdirs()
		val project = project("reactor.secrets.file=${secrets.path}\n")
		assertThrows(GradleException::class.java) { project.getReactorSecrets() }
		File(dir, "gradle/reactor.properties").writeText(
			"reactor.secrets.file=${secrets.path}\nreactor.secrets.allow.in.repo=true\n"
		)
		val allowed = ProjectBuilder.builder().withProjectDir(dir).build()
		assertEquals(secrets.canonicalFile, allowed.getReactorSecrets().file)
	}

	@Test
	fun `env placeholder resolves in path`() {
		File(dir, "qa.properties").writeText("a=b\n")
		val project = project("reactor.secrets.file=${dir.path}/#{env}.properties\nreactor.secrets.env=qa\n")
		assertEquals(File(dir, "qa.properties").canonicalFile, project.getReactorSecrets().file)
	}
}
