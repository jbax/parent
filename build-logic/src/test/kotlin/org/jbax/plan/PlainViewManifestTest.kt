package org.jbax.plan

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*

class PlainViewManifestTest {
	@Test
	fun `manifest is shared plain-view json`() {
		val manifest = PlainViewManifest(
			view = "text \"lab\"",
			targets = listOf("text"),
			mode = "dependencies",
			modulesDir = "/tmp/reactor",
			modules = listOf("base", "text"),
			order = listOf("base", "text"),
			cycles = emptyList(),
			planHash = "sha256:" + "a".repeat(64),
			createdAt = "2026-11-25T00:00:00Z"
		)
		val json = manifest.toJson()
		assertEquals("shared", manifest.kind)
		assertTrue(json.contains("\"kind\": \"shared\""))
		assertTrue(json.contains("\"view\": \"text \\\"lab\\\"\""))
		assertTrue(json.contains("\"targets\": [\"text\"]"))
		assertTrue(json.contains("\"modules\": [\"base\", \"text\"]"))
		assertTrue(json.contains("\"cycles\": []"))
		assertTrue(json.contains("\"planHash\": \"sha256:"))
	}
}
