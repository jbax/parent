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

	@Test
	fun `quoted configs, dependencies add, string templates, and dollar identifiers parse accurately`() {
		val mod = dir.dir("quoted-mod")
		mod.writeFile(
			"build.gradle.kts",
			"""
			val env = mapOf("k" to "v")
			val label${'$'}name = "prefix ${'$'}{env["k"]} \"quoted\""
			val raw = ${"\"\"\""}block ${'$'}{env["k"]} end${"\"\"\""}
			dependencies {
				api(project(":core"))
				"testImplementation"(project(":test-quoted"))
				"jmhImplementation"(project(":jmh-quoted"))
				dependencies.add("testRuntimeOnly", project(":test-added"))
				add("implementation", project(":impl-added"))
			}
			""".trimIndent() + "\n"
		)
		assertEquals(listOf("core", "impl-added"), mod.declaredMainProjectDependencies())
		assertEquals(listOf("core", "impl-added", "test-quoted", "jmh-quoted", "test-added"), mod.declaredProjectDependencies())
	}
}
