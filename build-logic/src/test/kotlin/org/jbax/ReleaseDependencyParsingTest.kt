package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class ReleaseDependencyParsingTest {
	@TempDir lateinit var dir: File

	@Test
	fun `release dependencies exclude test-only project references`() {
		File(dir, "build.gradle.kts").writeText(
			"""
			dependencies {
				api(project(":base"))
				testImplementation(project(":internal-test-helper"))
				testImplementation(testArtifacts(":base-test"))
				testRuntimeOnly(project(":test-runtime"))
			}
			""".trimIndent()
		)
		assertEquals(listOf("base"), dir.declaredMainProjectDependencies())
		assertEquals(listOf("base", "internal-test-helper", "base-test", "test-runtime"), dir.declaredProjectDependencies())
	}
}
