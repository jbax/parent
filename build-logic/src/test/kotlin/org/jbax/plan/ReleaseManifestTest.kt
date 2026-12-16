package org.jbax.plan

import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*

class ReleaseManifestTest {
	@Test
	fun `toml pins parent and dependency tags`() {
		val manifest = ReleaseManifest(
			module = "text",
			version = "1.0.4",
			jdk = 27,
			tag = "text_jdk27.1.0.4",
			parent = "parent-abc123",
			dependencies = mapOf("base" to "base_jdk27.1.0.4", "functional" to "functional_jdk27.1.0.4")
		)
		val toml = manifest.toToml()
		val parsed = parseToml<ReleaseManifestFile>(toml)
		assertEquals("text", parsed.release.module)
		assertEquals("text_jdk27.1.0.4", parsed.release.tag)
		assertEquals("parent-abc123", parsed.release.parent)
		assertEquals(27, parsed.release.jdk)
		assertEquals(listOf("base", "functional"), parsed.dependencies.keys.toList())
		assertEquals("base_jdk27.1.0.4", parsed.dependencies["base"])
		assertEquals("functional_jdk27.1.0.4", parsed.dependencies["functional"])
	}


	@Test
	fun `manifest rejects qualified release version`() {
		assertThrows(IllegalArgumentException::class.java) {
			ReleaseManifest("text", "1.0.4-rc.1", 21, "text_jdk21.1.0.4-rc.1", "sha", emptyMap())
		}
	}

	@Test
	fun `tag must match module jdk and version`() {
		assertThrows(IllegalArgumentException::class.java) {
			ReleaseManifest("text", "1.0.4", 21, "text_jdk27.1.0.4", "sha", emptyMap())
		}
		assertEquals("text_jdk21.1.0.4", ReleaseManifest("text", "1.0.4", 21, "text_jdk21.1.0.4", "sha", emptyMap()).tag)
	}
}
