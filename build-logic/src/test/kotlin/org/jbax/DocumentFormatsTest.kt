package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class DocumentFormatsTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `TomlDocument supports fluent set, in-place rewrite, escaping, and round-trip reading`() {
		val file = File(tempDir, "nested/sample.toml")
		TomlDocument.create()
			.comment("Generated manifest")
			.section("release")
			.set("module", "text")
			.set("module", "text \"v2\"")
			.set("jdk", 27)
			.set("oss", true)
			.set("optional", null as String?)
			.section("dependencies")
			.setAll(mapOf("z" to "v2.0.0", "a" to "v1.0.0"))
			.writeTo(file)

		val rendered = file.readText(Charsets.UTF_8)
		assertTrue(rendered.startsWith("# Generated manifest\n\n[release]\n"), rendered)
		assertTrue(rendered.contains("module = \"text \\\"v2\\\"\"\n"), rendered)
		assertTrue(rendered.contains("jdk = 27\n"), rendered)
		assertTrue(rendered.contains("oss = true\n"), rendered)
		assertFalse(rendered.contains("optional"), rendered)
		assertTrue(rendered.indexOf("a = \"v1.0.0\"") < rendered.indexOf("z = \"v2.0.0\""), rendered)

		val parsed = TomlDocument.read(file)
		assertEquals("text \"v2\"", parsed.get("release", "module"))
		assertEquals(27, parsed.getInt("release", "jdk"))
		assertEquals("true", parsed.get("release", "oss"))
		assertEquals(listOf("a" to "v1.0.0", "z" to "v2.0.0"), parsed.entries("dependencies"))
	}

	@Test
	fun `PropertiesFile preserves comments, rewrites existing keys in place, and supports removal`() {
		val file = File(tempDir, "sample.properties")
		file.writeText(
			"""
			# Header comment
			reactor.name=old-name
			reactor.view=base
			# Tail comment
			org.gradle.jvmargs=-Xmx2g
			""".trimIndent() + "\n"
		)

		PropertiesFile.read(file)
			.set("reactor.name", "new-name")
			.set("reactor.view", "base,core")
			.removeIf { it == "org.gradle.jvmargs" }
			.setIfNotBlank("reactor.extra", "ok")
			.setIfNotBlank("reactor.blank", "   ")
			.save()

		val text = file.readText(Charsets.UTF_8)
		assertTrue(text.contains("# Header comment\nreactor.name=new-name\nreactor.view=base,core\n# Tail comment\nreactor.extra=ok\n"), text)
		assertFalse(text.contains("org.gradle.jvmargs"), text)
		assertFalse(text.contains("reactor.blank"), text)

		val reread = PropertiesFile.read(file)
		assertEquals("new-name", reread.get("reactor.name"))
		assertEquals("base,core", reread.get("reactor.view"))
		assertEquals("ok", reread.get("reactor.extra"))
	}

	@Test
	fun `JsonDocument renders inline primitive arrays, nested objects, escaping, and round-trips`() {
		val file = File(tempDir, "manifest.json")
		JsonDocument.create()
			.set("schema", 1)
			.set("view", "text \"lab\"")
			.set("targets", listOf("base", "text"))
			.set("cycles", emptyList<List<String>>())
			.setObject("meta") {
				set("active", true)
				setIfNotNull("absent", null)
			}
			.writeTo(file)

		val raw = file.readText(Charsets.UTF_8)
		assertTrue(raw.contains("\"view\": \"text \\\"lab\\\"\""), raw)
		assertTrue(raw.contains("\"targets\": [\"base\", \"text\"]"), raw)
		assertTrue(raw.contains("\"cycles\": []"), raw)
		assertFalse(raw.contains("absent"), raw)

		val parsed = JsonDocument.read(file)
		assertEquals("text \"lab\"", parsed.string("view"))
		assertEquals(listOf("base", "text"), parsed.strings("targets"))
		parsed.set("view", "renamed").writeTo(file)
		assertEquals("renamed", JsonDocument.read(file).string("view"))
	}

	@Test
	fun `TomlDocument parses section headers with trailing comments and PropertiesFile ignores newline-only input`() {
		val toml = TomlDocument.parse("[release] # metadata\nmodule = \"text\" # name\n")
		assertEquals("text", toml.get("release", "module"))

		val props = PropertiesFile.parse("\n").set("reactor.view", "core").render()
		assertEquals("reactor.view=core\n", props)

		assertEquals("1.2.3", GitRepo.versionFromTag("v1.2.3-jdk21", "text", 21, "v{version}-jdk{jdk}"))
	}
}
