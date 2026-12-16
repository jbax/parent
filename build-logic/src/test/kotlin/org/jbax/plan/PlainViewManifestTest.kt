package org.jbax.plan

import org.jbax.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.io.*

class PlainViewManifestTest {
	@Test
	fun `manifest is shared plain-view json`() {
		val manifest = ViewManifest.shared(
			view = "text \"lab\"",
			targets = listOf("text"),
			mode = "dependencies",
			modulesDir = File("/tmp/reactor"),
			modules = listOf("base", "text"),
			order = listOf("base", "text"),
			cycles = emptyList(),
			planHash = "sha256:" + "a".repeat(64),
			createdAt = "2026-11-25T00:00:00Z"
		)
		val json = manifest.toJson()
		val parsed = parseJson<ViewManifest>(json)
		assertEquals(ReactorViewKind.SHARED, manifest.kind)
		assertEquals("shared", manifest.rawKind)
		assertEquals(ReactorViewKind.SHARED, parsed.kind)
		assertEquals("shared", parsed.rawKind)
		assertEquals("text \"lab\"", parsed.view)
		assertEquals(listOf("text"), parsed.targets)
		assertEquals(listOf("base", "text"), parsed.modules)
		assertEquals(emptyList<List<String>>(), parsed.cycles)
		assertTrue(parsed.planHash.orEmpty().startsWith("sha256:"))
	}
}
