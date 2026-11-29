package org.jbax

import org.gradle.api.*
import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class ExtensionDirConfigTest {
	@TempDir lateinit var root: File

	private fun workspace(name: String = "workspace"): File {
		val parent = File(root, "$name/parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.name=tracked-reactor\nreactor.group=com.tracked\n")
		File(parent, "gradle/profiles.properties").writeText("tracked.run=help\n")
		return parent
	}

	private fun extensionDir(parent: File, name: String): File =
		File(parent.parentFile, "scripts/$name").apply { mkdirs() }

	private fun pointAt(parent: File, vararg dirs: String) {
		File(parent, "gradle/reactor.local.properties").writeText(
			"reactor.extensions.dir=" + dirs.joinToString(",") + "\n"
		)
	}

	private fun configOf(parent: File): ReactorConfig =
		ProjectBuilder.builder().withProjectDir(parent).build().getReactorConfig()

	@Test
	fun `extension directory supplies machine settings and profiles outside the repository`() {
		val parent = workspace()
		File(parent, "gradle/reactor.local.properties").writeText("reactor.views.root=/pointer-views\n")
		val extensions = extensionDir(parent, "extensions")
		File(extensions, "reactor.local.properties").writeText("reactor.base.package=com.machine\nreactor.views.root=~/machine-views\n")
		File(extensions, "profiles.local.properties").writeText("fast.run=help\nfast.choose=help\nfast.timeout=30s\n")
		pointAt(parent, "../scripts/extensions", "../scripts/missing-extensions")

		val config = configOf(parent)

		assertEquals("com.machine", config.value("reactor.base.package", ""))
		assertEquals("~/machine-views", config.value("reactor.views.root", ""))
		assertEquals("tracked-reactor", config.value("reactor.name", ""))
		val profiles = loadReactorProfiles(parent, config.allValues(), emptyMap())
		assertTrue(profiles.containsKey("tracked"), profiles.keys.toString())
		assertTrue(profiles.containsKey("fast"), profiles.keys.toString())
		assertFalse(File(parent, "gradle/profiles.local.properties").exists())
	}

	@Test
	fun `disjoint properties from several extension folders merge in any folder order`() {
		val parent = workspace()
		File(extensionDir(parent, "one"), "reactor.local.properties").writeText("reactor.base.package=com.one\n")
		File(extensionDir(parent, "two"), "reactor.local.properties").writeText("reactor.views.root=~/two-views\n")

		pointAt(parent, "../scripts/one", "../scripts/two")
		val forward = configOf(parent)
		pointAt(parent, "../scripts/two", "../scripts/one")
		val reversed = configOf(parent)

		listOf(forward, reversed).forEach { config ->
			assertEquals("com.one", config.value("reactor.base.package", ""))
			assertEquals("~/two-views", config.value("reactor.views.root", ""))
		}
	}

	@Test
	fun `conflicting reactor properties across extension folders fail loudly`() {
		val parent = workspace()
		val first = extensionDir(parent, "one")
		val second = extensionDir(parent, "two")
		File(first, "reactor.local.properties").writeText("reactor.views.root=/one\n")
		File(second, "reactor.local.properties").writeText("reactor.views.root=/two\n")
		pointAt(parent, "../scripts/one", "../scripts/two")

		val error = assertThrows<GradleException> { configOf(parent) }
		val message = error.message.orEmpty()

		assertTrue(message.contains("reactor.views.root"), message)
		assertTrue(message.contains(File(first, "reactor.local.properties").canonicalPath), message)
		assertTrue(message.contains(File(second, "reactor.local.properties").canonicalPath), message)
		assertTrue(message.contains("-Preactor.views.root"), message)
	}

	@Test
	fun `identical settings and duplicate folder entries are not conflicts`() {
		val parent = workspace()
		File(extensionDir(parent, "one"), "reactor.local.properties").writeText("reactor.base.package=com.shared\n")
		pointAt(parent, "../scripts/one", "../scripts/one")

		assertEquals("com.shared", configOf(parent).value("reactor.base.package", ""))
	}

	@Test
	fun `conflicting profile properties across extension folders fail loudly`() {
		val parent = workspace()
		val first = extensionDir(parent, "one")
		val second = extensionDir(parent, "two")
		File(first, "profiles.local.properties").writeText("fast.choose=help\n")
		File(second, "profiles.local.properties").writeText("fast.choose=test\n")
		pointAt(parent, "../scripts/one", "../scripts/two")

		val error = assertThrows<GradleException> { configOf(parent) }
		assertTrue(error.message.orEmpty().contains("fast.choose"), error.message.orEmpty())
	}

	@Test
	fun `no extension directory keeps the sibling profile overlay`() {
		val parent = workspace()
		File(parent, "gradle/profiles.local.properties").writeText("local.run=help\nlocal.choose=help\n")

		val profiles = loadReactorProfiles(parent, emptyMap(), emptyMap())

		assertTrue(profiles.containsKey("tracked"), profiles.keys.toString())
		assertTrue(profiles.containsKey("local"), profiles.keys.toString())
	}
}
