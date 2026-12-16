package org.jbax

import org.jbax.plan.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.nio.file.*
import javax.xml.parsers.*

class DocumentFormatsTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `Jackson 3 TOML mapper round-trips annotated ReleaseManifestFile data classes and escaping`() {
		val file = File(tempDir, "nested/sample.toml")
		val original = ReleaseManifestFile(
			release = ReleaseManifestHeader(module = "text \"v2\"", version = "1.2.3", jdk = 27, tag = "text_jdk27.1.2.3", parent = "abc123"),
			dependencies = linkedMapOf("a" to "v1.0.0", "z" to "v2.0.0")
		)
		file.writeUtf8(toToml(original))

		val parsed = readToml<ReleaseManifestFile>(file)
		assertEquals("text \"v2\"", parsed.release.module)
		assertEquals(27, parsed.release.jdk)
		assertNull(parsed.release.sponsor)
		assertEquals(mapOf("a" to "v1.0.0", "z" to "v2.0.0"), parsed.dependencies)
	}

	@Test
	fun `properties helpers preserve comments, rewrite existing keys in place, and support removal`() {
		val file = File(tempDir, "sample.properties")
		file.writeText(
			"""
			# Header comment
			reactor.name=old-name
			reactor.view=base
			org.gradle.jvmargs=-Xmx2g

			# Footer comment
			""".trimIndent() + "\n"
		)

		editPropertiesFile(file) {
			setProperty("reactor.name", "new-name")
			setProperty("reactor.view", "base,core")
			clearProperty("org.gradle.jvmargs")
			setProperty("reactor.extra", "ok")
		}

		val text = file.readText(Charsets.UTF_8)
		assertTrue(text.contains("# Header comment\nreactor.name=new-name\nreactor.view=base,core\n"), text)
		assertTrue(text.contains("# Footer comment\n"), text)
		assertTrue(text.contains("reactor.extra=ok\n"), text)
		assertFalse(text.contains("org.gradle.jvmargs"), text)

		val reread = readPropertiesFile(file)
		assertEquals("new-name", reread["reactor.name"])
		assertEquals("base,core", reread["reactor.view"])
		assertEquals("ok", reread["reactor.extra"])
	}

	private data class SampleJsonMeta(val active: Boolean, val absent: String? = null)
	private data class SampleJsonManifest(val schema: Int, val view: String, val targets: List<String>, val cycles: List<List<String>>, val meta: SampleJsonMeta)

	@Test
	fun `Jackson 3 JSON mapper round-trips annotated data classes, escaping, and non-null omission`() {
		val file = File(tempDir, "manifest.json")
		val original = SampleJsonManifest(1, "text \"lab\"", listOf("base", "text"), emptyList(), SampleJsonMeta(active = true, absent = null))
		file.writeUtf8(toJson(original))

		val raw = file.readText(Charsets.UTF_8)
		assertTrue(raw.contains("\"view\": \"text \\\"lab\\\"\""), raw)
		assertFalse(raw.contains("absent"), raw)

		val parsed = readJson<SampleJsonManifest>(file)
		assertEquals(original, parsed)
		file.writeUtf8(toJson(parsed.copy(view = "renamed")))
		assertEquals("renamed", readJson<SampleJsonManifest>(file).view)
	}

	@Test
	fun `Jackson 3 TOML parses section headers with trailing comments and properties helper ignores newline-only input`() {
		val toml = parseToml<ReleaseManifestFile>("[release] # metadata\nmodule = \"text\" # name\n")
		assertEquals("text", toml.release.module)

		val blankFile = File(tempDir, "blank.properties").apply { writeText("\n") }
		editPropertiesFile(blankFile) { setProperty("reactor.view", "core") }
		assertEquals("reactor.view=core\n", blankFile.readText(Charsets.UTF_8))

		assertEquals("1.2.3", GitRepo.versionFromTag("v1.2.3-jdk21", "text", 21, "v{version}-jdk{jdk}"))
	}

	@Test
	fun `properties helpers round-trip escapes, continuations, URLs, and comments losslessly`() {
		val file = File(tempDir, "escaped.properties")
		file.writeText(
			"# Keep comment\n" +
				"url=https://example.org/org/repo\n" +
				"continued=first \\\n" +
				"  second\n" +
				"win=C:\\\\Users\\\\dev\\\\work\n" +
				"lead=\\   spaced\n"
		)
		val parsed = loadPropertiesConfig(file)
		assertEquals("https://example.org/org/repo", parsed.getProperty("url"))
		assertEquals("first second", parsed.getProperty("continued"))
		assertEquals("""C:\Users\dev\work""", parsed.getProperty("win"))
		assertEquals("   spaced", parsed.getProperty("lead"))

		editPropertiesFile(file) {
			setProperty("jvm", "-XX:MaxMetaspaceSize=1g -Xmx2g")
			setProperty("uni", "caf\u00e9")
		}
		val raw = file.readText(Charsets.UTF_8)
		assertTrue(raw.contains("# Keep comment\n"), raw)
		assertTrue(raw.contains("url=https://example.org/org/repo\n"), raw)
		assertTrue(raw.contains("jvm=-XX:MaxMetaspaceSize=1g -Xmx2g\n"), raw)
		assertTrue(raw.contains("uni=caf\\u00E9\n"), raw)
		assertEquals("caf\u00e9", readPropertiesFile(file)["uni"])
	}

	@Test
	fun `Jackson 3 JSON mapper handles escapes, unicode, numbers, booleans, nulls, and rejects malformed input`() {
		val map = parseJson<Map<String, Any?>>(
			"""
			{
				"escaped": "quote:\" slash:\\ fwd:\/ bs:\b ff:\f nl:\n cr:\r tab:\t uni:\u00e9",
				"intVal": -42,
				"bigVal": 9223372036854775800,
				"decVal": 3.14159,
				"expVal": 1.5e-3,
				"yes": true,
				"no": false,
				"nothing": null,
				"nested": {
					"matrix": [[1, 2], [3, 4]],
					"objects": [{"k": "v1"}, {"k": "v2"}]
				}
			}
			""".trimIndent()
		)
		assertEquals("quote:\" slash:\\ fwd:/ bs:\b ff:\u000C nl:\n cr:\r tab:\t uni:\u00e9", map["escaped"])
		assertEquals(-42L, (map["intVal"] as Number).toLong())
		assertEquals(9223372036854775800L, (map["bigVal"] as Number).toLong())
		assertEquals(3.14159, (map["decVal"] as Number).toDouble())
		assertEquals(0.0015, (map["expVal"] as Number).toDouble())
		assertEquals(true, map["yes"])
		assertEquals(false, map["no"])
		assertNull(map["nothing"])

		@Suppress("UNCHECKED_CAST")
		val nested = map["nested"] as Map<String, Any?>
		@Suppress("UNCHECKED_CAST")
		val matrix = (nested["matrix"] as List<List<Number>>).map { row -> row.map(Number::toLong) }
		assertEquals(listOf(listOf(1L, 2L), listOf(3L, 4L)), matrix)
		assertEquals(listOf(mapOf("k" to "v1"), mapOf("k" to "v2")), nested["objects"])

		assertThrows(Exception::class.java) { parseJson<Map<String, Any?>>("""{"a": 1} trailing""") }
		assertThrows(Exception::class.java) { parseJson<Map<String, Any?>>("""{"a": [1, 2,]}""") }
		assertThrows(Exception::class.java) { parseJson<Map<String, Any?>>("""{"a": "\u123"}""") }
		assertThrows(Exception::class.java) { parseJson<Map<String, Any?>>("""[1, 2]""") }
	}

	@Test
	fun `DOM POM helpers inject optional dependencies and rewrite backport coordinates`() {
		val xml = """
			<project xmlns="http://maven.apache.org/POM/4.0.0">
				<dependencies>
					<dependency>
						<groupId>org.example</groupId>
						<artifactId>core</artifactId>
						<version>1.0.0</version>
					</dependency>
					<dependency>
						<groupId>org.other</groupId>
						<artifactId>ext</artifactId>
						<version>2.0.0</version>
					</dependency>
				</dependencies>
				<dependencyManagement>
					<dependencies>
						<dependency>
							<groupId>org.example</groupId>
							<artifactId>managed</artifactId>
							<version>1.0.0</version>
						</dependency>
						<dependency>
							<groupId>org.example</groupId>
							<artifactId>already-jdk21</artifactId>
							<version>1.0.0</version>
						</dependency>
					</dependencies>
				</dependencyManagement>
			</project>
		""".trimIndent()
		val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
			.newDocumentBuilder()
			.parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
		val root = doc.documentElement

		injectOptionalPomDependencies(
			root,
			listOf(
				Triple("org.other", "ext", "2.0.0"),
				Triple("org.example", "extra", "1.0.0")
			)
		)
		rewriteBackportDependencies(root, "org.example", "-jdk21")

		val deps = root.getElementsByTagNameNS("*", "dependency")
		val byArtifact = linkedMapOf<String, org.w3c.dom.Element>()
		for (i in 0 until deps.length) {
			val el = deps.item(i) as org.w3c.dom.Element
			val artifact = el.getElementsByTagNameNS("*", "artifactId").item(0).textContent.trim()
			byArtifact[artifact] = el
		}
		assertTrue("core-jdk21" in byArtifact, byArtifact.keys.toString())
		assertTrue("managed-jdk21" in byArtifact, byArtifact.keys.toString())
		assertTrue("already-jdk21" in byArtifact, byArtifact.keys.toString())
		assertTrue("extra-jdk21" in byArtifact, byArtifact.keys.toString())
		assertEquals("true", byArtifact["ext"]!!.getElementsByTagNameNS("*", "optional").item(0).textContent)
		assertEquals("true", byArtifact["extra-jdk21"]!!.getElementsByTagNameNS("*", "optional").item(0).textContent)
		assertEquals("compile", byArtifact["extra-jdk21"]!!.getElementsByTagNameNS("*", "scope").item(0).textContent)
	}

	@Test
	fun `deleteTree unlinks symlinked directories without deleting target contents`() {
		val realTarget = tempDir.dir("real-target")
		val sentinel = File(realTarget, "keep.txt").apply { writeText("precious") }
		val tree = tempDir.dir("to-delete")
		File(tree, "local.txt").writeText("ephemeral")
		Files.createSymbolicLink(File(tree, "linked-dir").toPath(), realTarget.toPath())

		assertTrue(tree.deleteTree())
		assertFalse(tree.exists())
		assertTrue(sentinel.isFile)
		assertEquals("precious", sentinel.readText())
	}
}
