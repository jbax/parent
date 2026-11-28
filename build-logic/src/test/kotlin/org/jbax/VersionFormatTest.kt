package org.jbax

import org.gradle.api.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.time.*

class VersionFormatTest {
	private val fixedNow = LocalDateTime.of(2026, 11, 25, 14, 30, 5)

	@Test
	fun `renders tokens lazily and caches repeated token evaluations`() {
		var shaCalls = 0
		var branchCalls = 0
		val values = mapOf<String, () -> String>(
			"tag" to { "1.2.0" },
			"distance" to { "3" },
			"sha" to { shaCalls++; "a1b2c3d" },
			"branch" to { branchCalls++; "main" }
		)
		val rendered = VersionFormat.render("{tag}.{distance}+{sha}-{sha}", values, fixedNow)
		assertEquals("1.2.0.3+a1b2c3d-a1b2c3d", rendered)
		assertEquals(1, shaCalls)
		assertEquals(0, branchCalls)
	}

	@Test
	fun `renders default and custom date patterns`() {
		assertEquals("2026.11.25", VersionFormat.render("{date}", emptyMap(), fixedNow))
		assertEquals("20261125-1430", VersionFormat.render("{date:yyyyMMdd-HHmm}", emptyMap(), fixedNow))
	}

	@Test
	fun `sanitizes branch segments safely`() {
		assertEquals("feature-foo-bar", VersionFormat.sanitizeSegment("feature/foo bar"))
		assertEquals("unknown", VersionFormat.sanitizeSegment("///"))
	}

	@Test
	fun `fails fast on unknown token, blank template, malformed braces, or bad date pattern`() {
		val unknown = assertThrows(GradleException::class.java) {
			VersionFormat.render("{tag}.{distnace}", mapOf("tag" to { "1.0.0" }), fixedNow)
		}
		assertTrue(unknown.message!!.contains("{distnace}"))

		assertThrows(GradleException::class.java) {
			VersionFormat.render("   ", emptyMap(), fixedNow)
		}
		assertThrows(GradleException::class.java) {
			VersionFormat.render("{tag.{distance}", mapOf("tag" to { "1.0" }, "distance" to { "1" }), fixedNow)
		}
		assertThrows(GradleException::class.java) {
			VersionFormat.render("{tag:yyyy}", mapOf("tag" to { "1.0" }), fixedNow)
		}
		assertThrows(GradleException::class.java) {
			VersionFormat.render("{date:not-a-valid-pattern-ZZZQQQ}", emptyMap(), fixedNow)
		}
	}
}
