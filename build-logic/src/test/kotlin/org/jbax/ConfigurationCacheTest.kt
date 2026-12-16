package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.jar.*
import javax.tools.*

/// Verifies Gradle configuration cache store and reuse across core reactor workflows.
class ConfigurationCacheTest {
	@TempDir lateinit var tempDir: File

	private fun createReactorFixture(name: String): File {
		val root = tempDir.dir(name)
		root.writeTestReactor(
			reactorName = "cc-demo",
			framework = "junit",
			extraProps = """
				reactor.docs.templates.dir=docs/templates
				reactor.docs.output.dir=.
				reactor.publish.pom.optional=true
			""",
			profiles = """
				quickcheck.run=compile
				quickcheck.choose=test --tests *, test
				quickcheck.reject=javadoc, jar, jacoco*, --rerun-tasks
				quickcheck.timeout=2m
			"""
		)
		root.writeFile("docs/templates/README.md", "# CC Demo\n\nVersion: @@PROPERTY(reactor.name)\n")
		root.writeFile("README.md", "# CC Demo\n\nVersion: cc-demo\n")

		val app = root.dir("modules/app")
		app.writeFile("settings.gradle.kts", "rootProject.name = \"app\"\n")
		app.writeFile(
			"build.gradle.kts",
			"""
			plugins {
				id("org.jbax.publishing-conventions")
			}
			""".trimIndent() + "\n"
		)
		app.writeFile(
			"src/main/java/org/example/app/Greeter.java",
			"""
			package org.example.app;
			public class Greeter {
				public static String greet() { return "hello"; }
			}
			""".trimIndent() + "\n"
		)
		app.writeFile(
			"src/test/java/org/example/app/GreeterTest.java",
			"""
			package org.example.app;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class GreeterTest {
				@Test void greets() { assertEquals("hello", Greeter.greet()); }
			}
			""".trimIndent() + "\n"
		)
		return root
	}

	private fun runCached(root: File, vararg args: String): BuildResult =
		GradleRunner.create()
			.withProjectDir(root)
			.withPluginClasspath()
			.withArguments(*args, "--configuration-cache", "--offline", "--stacktrace")
			.build()

	private fun assertStoreThenReuse(root: File, vararg args: String): Pair<BuildResult, BuildResult> {
		val first = runCached(root, *args)
		assertTrue(first.output.contains("Configuration cache entry stored."), "Expected CC store on run 1:\n${first.output}")
		val second = runCached(root, *args)
		assertTrue(second.output.contains("Reusing configuration cache."), "Expected CC reuse on run 2:\n${second.output}")
		return first to second
	}

	@Test
	fun `module compile, test, and jar store and reuse configuration cache`() {
		val root = createReactorFixture("cc-compile-test-jar")
		val (first, second) = assertStoreThenReuse(root, ":app:test", ":app:jar")
		assertEquals(TaskOutcome.SUCCESS, first.task(":app:test")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, first.task(":app:jar")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, second.task(":app:jar")?.outcome)
	}

	@Test
	fun `quickcheck profile with timeout budget service stores and reuses configuration cache`() {
		val root = createReactorFixture("cc-quickcheck")
		val (first, second) = assertStoreThenReuse(root, ":app:quickcheck", "--tests", "*")
		assertEquals(TaskOutcome.SUCCESS, first.task(":app:quickcheck")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, second.task(":app:quickcheck")?.outcome)
	}

	@Test
	fun `render-docs check and checkReactorHealth store and reuse configuration cache`() {
		val root = createReactorFixture("cc-docs-health")
		val (first, second) = assertStoreThenReuse(root, "render-docs", "--check", "checkReactorHealth")
		assertEquals(TaskOutcome.SUCCESS, first.task(":render-docs")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, first.task(":checkReactorHealth")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, second.task(":render-docs")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, second.task(":checkReactorHealth")?.outcome)
	}

	@Test
	fun `publishToMavenLocal stores and reuses configuration cache`() {
		val root = createReactorFixture("cc-publish-local")
		val m2 = tempDir.dir("m2-local")
		val m2Arg = "-Dmaven.repo.local=${m2.absolutePath}"
		val (first, second) = assertStoreThenReuse(root, ":app:publishToMavenLocal", m2Arg)
		assertEquals(TaskOutcome.SUCCESS, first.task(":app:publishToMavenLocal")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, second.task(":app:publishToMavenLocal")?.outcome)
		assertTrue(m2.walkTopDown().any { it.isFile && it.name.endsWith(".pom") }, "Expected published POM in $m2")
	}

	private fun buildExternalDepJar(targetJar: File, pkg: String, className: String) {
		val work = tempDir.dir("ext-compile-$className")
		val src = work.writeFile("src/${pkg.replace('.', '/')}/$className.java", "package $pkg;\npublic class $className { public static String value() { return \"ok\"; } }\n")
		val out = work.dir("classes")
		val compiler = ToolProvider.getSystemJavaCompiler()
		assertEquals(0, compiler.run(null, null, null, "--release", "21", "-d", out.absolutePath, src.absolutePath))
		targetJar.parentFile?.mkdirs()
		JarOutputStream(targetJar.outputStream()).use { jar ->
			jar.putNextEntry(JarEntry("LICENSE.txt"))
			jar.write("MIT\n".toByteArray(Charsets.UTF_8))
			jar.closeEntry()
			out.walkTopDown().filter { it.isFile }.forEach { f ->
				val rel = out.toPath().relativize(f.toPath()).toString().replace('\\', '/')
				jar.putNextEntry(JarEntry(rel))
				jar.write(f.readBytes())
				jar.closeEntry()
			}
		}
	}

	@Test
	fun `clean test with TestNG strict guards stores and reuses configuration cache`() {
		val root = tempDir.dir("cc-testng-clean")
		root.writeTestReactor(reactorName = "cc-testng", framework = "testng")
		val mod = root.dir("modules/mod")
		mod.writeFile("settings.gradle.kts", "rootProject.name = \"mod\"\n")
		mod.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		mod.writeFile(
			"src/test/resources/testng.xml",
			"""
			<!DOCTYPE suite SYSTEM "https://testng.org/testng-1.0.dtd">
			<suite name="mod">
				<test name="all"><packages><package name="org.example.mod.*"/></packages></test>
			</suite>
			""".trimIndent() + "\n"
		)
		mod.writeFile(
			"src/test/java/org/example/mod/SampleTest.java",
			"""
			package org.example.mod;
			import org.testng.annotations.*;
			import static org.testng.Assert.*;
			public class SampleTest {
				@Test public void passes() { assertEquals(2, 1 + 1); }
			}
			""".trimIndent() + "\n"
		)

		val guardsJar = File(root, ".gradle/strict-test-guards/testng-guards.jar")
		val (first, second) = assertStoreThenReuse(root, ":mod:clean", ":mod:test")
		assertEquals(TaskOutcome.SUCCESS, first.task(":mod:test")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, second.task(":mod:test")?.outcome)
		assertTrue(guardsJar.isFile, "Expected shared TestNG guards jar under .gradle/strict-test-guards")

		guardsJar.parentFile.deleteTree()
		val third = runCached(root, ":mod:clean", ":mod:test")
		assertTrue(third.output.contains("Reusing configuration cache."), third.output)
		assertEquals(TaskOutcome.SUCCESS, third.task(":mod:test")?.outcome)
		assertTrue(guardsJar.isFile, "Expected TestNG guards jar recreated on cached run after directory cleanup")
	}

	@Test
	fun `postShadeJar and shadeEmbed store and reuse configuration cache`() {
		val root = tempDir.dir("cc-shading")
		root.writeTestReactor(reactorName = "cc-shade", framework = "none", extraProps = "reactor.target.jdk=21\n")
		val extJar = File(root, "libs/vendor-helper-1.0.jar")
		buildExternalDepJar(extJar, "com.vendor.helper", "VendorHelper")

		val shaded = root.dir("modules/shaded")
		shaded.writeFile("settings.gradle.kts", "rootProject.name = \"shaded\"\n")
		shaded.writeFile(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			reactorModule {
				shade.set(true)
				mainClass.set("org.example.shaded.Main")
			}
			dependencies { implementation(files("${extJar.unixPath}")) }
			""".trimIndent() + "\n"
		)
		shaded.writeFile(
			"src/main/java/org/example/shaded/Main.java",
			"package org.example.shaded;\npublic class Main { public static void main(String[] args) { com.vendor.helper.VendorHelper.value(); } }\n"
		)

		val embed = root.dir("modules/embed")
		embed.writeFile("settings.gradle.kts", "rootProject.name = \"embed\"\n")
		embed.writeFile(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies { "shadeEmbed"(files("${extJar.unixPath}")) }
			""".trimIndent() + "\n"
		)
		embed.writeFile(
			"src/main/java/org/example/embed/UseEmbedded.java",
			"package org.example.embed;\npublic class UseEmbedded { public static String call() { return org.example.embed.shaded.helper.VendorHelper.value(); } }\n"
		)

		val (shadeFirst, shadeSecond) = assertStoreThenReuse(root, ":shaded:postShadeJar")
		assertEquals(TaskOutcome.SUCCESS, shadeFirst.task(":shaded:postShadeJar")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, shadeSecond.task(":shaded:postShadeJar")?.outcome)
		assertTrue(File(shaded, "build/libs/shaded-shaded.jar").isFile)

		val (embedFirst, embedSecond) = assertStoreThenReuse(root, ":embed:jar")
		assertEquals(TaskOutcome.SUCCESS, embedFirst.task(":embed:jar")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, embedSecond.task(":embed:jar")?.outcome)
	}

	@Test
	fun `single-module auto-view ignores edits to unrelated sibling build scripts under configuration cache`() {
		val root = createReactorFixture("cc-autoview-isolation")
		val other = root.dir("modules/other")
		other.writeFile("settings.gradle.kts", "rootProject.name = \"other\"\n")
		other.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")

		val first = runCached(root, ":app:test")
		assertTrue(first.output.contains("Configuration cache entry stored."), first.output)

		other.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n// unrelated edit\n")
		val second = runCached(root, ":app:test")
		assertTrue(second.output.contains("Reusing configuration cache."), "Unrelated module edit invalidated CC:\n${second.output}")
	}

	@Test
	fun `root-only auto-view skips subprojects for root-qualified render-docs while unqualified render-docs runs subprojects`() {
		val root = createReactorFixture("cc-root-only-autoview")

		val (rootOnlyFirst, rootOnlySecond) = assertStoreThenReuse(root, ":render-docs", "--check", "checkReactorHealth")
		assertEquals(TaskOutcome.SUCCESS, rootOnlyFirst.task(":render-docs")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, rootOnlyFirst.task(":checkReactorHealth")?.outcome)
		assertNull(rootOnlyFirst.task(":app:render-docs"), "Root-qualified :render-docs must not link :app")
		assertFalse(rootOnlyFirst.output.contains("> Configure project :app"), rootOnlyFirst.output)
		assertEquals(TaskOutcome.SUCCESS, rootOnlySecond.task(":render-docs")?.outcome)

		val allDocs = runCached(root, "render-docs", "--check")
		assertEquals(TaskOutcome.SUCCESS, allDocs.task(":render-docs")?.outcome)
		assertEquals(TaskOutcome.SUCCESS, allDocs.task(":app:render-docs")?.outcome)
	}

	@Test
	fun `fixed-filename Jar invalidates and updates manifest Implementation-Version when resolved version changes`() {
		val root = tempDir.dir("cc-fixed-jar-version")
		root.writeTestReactor(reactorName = "cc-fixed-jar", framework = "none")
		val app = root.dir("modules/app")
		app.writeFile("settings.gradle.kts", "rootProject.name = \"app\"\n")
		app.writeFile(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.named<org.gradle.jvm.tasks.Jar>("jar") { archiveFileName.set("fixed.jar") }
			""".trimIndent() + "\n"
		)
		app.writeFile("src/main/java/org/example/app/App.java", "package org.example.app;\npublic class App {}\n")

		val fixedJar = File(app, "build/libs/fixed.jar")
		val v1 = runCached(root, ":app:jar", "-Preactor.version.qualifier=v1")
		assertEquals(TaskOutcome.SUCCESS, v1.task(":app:jar")?.outcome)
		assertTrue(fixedJar.readJarManifestText().contains("-v1"), fixedJar.readJarManifestText())

		val v2 = runCached(root, ":app:jar", "-Preactor.version.qualifier=v2")
		assertEquals(TaskOutcome.SUCCESS, v2.task(":app:jar")?.outcome)
		assertTrue(fixedJar.readJarManifestText().contains("-v2"), fixedJar.readJarManifestText())
	}

	@Test
	fun `osgi bundle generation stores and reuses configuration cache and excludes internal packages`() {
		val root = tempDir.dir("cc-osgi")
		root.writeTestReactor(
			reactorName = "cc-osgi",
			framework = "none",
			extraProps = """
				reactor.osgi.enabled=true
				reactor.osgi.description=OSGi Test Bundle
			""".trimIndent() + "\n"
		)
		val lib = root.dir("modules/lib")
		lib.writeFile("settings.gradle.kts", "rootProject.name = \"lib\"\n")
		lib.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		lib.writeFile("src/main/java/org/example/pub/Api.java", "package org.example.pub;\npublic class Api {}\n")
		lib.writeFile("src/main/java/org/example/internal/Hidden.java", "package org.example.internal;\npublic class Hidden {}\n")

		val (first, second) = assertStoreThenReuse(root, ":lib:jar")
		assertEquals(TaskOutcome.SUCCESS, first.task(":lib:jar")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, second.task(":lib:jar")?.outcome)

		val manifest = lib.findMainJar().readJarManifestText().replace("\r\n ", "").replace("\n ", "")
		assertTrue(manifest.contains("Bundle-SymbolicName: org.example.lib"), manifest)
		val exportLine = manifest.lineSequence().firstOrNull { it.startsWith("Export-Package:") } ?: ""
		assertTrue(exportLine.contains("org.example.pub"), manifest)
		assertFalse(exportLine.contains("org.example.internal"), manifest)
	}

	@Test
	fun `modulesDir version catalog overrides rootDir libs catalog without duplicate from error`() {
		val ws = tempDir.dir("cc-catalog-override")
		val parentDir = ws.dir("parent")
		val modulesDir = ws.dir("mods")
		parentDir.dir("build-logic") // mark as reactor infrastructure root
		parentDir.writeReactorSharedCatalogSettings()
		parentDir.writeReactorBuildScript()
		parentDir.writeFile("gradle/libs.versions.toml", "[versions]\njava = \"27\"\n[libraries]\nroot-only = { module = \"com.example:root\", version = \"1.0\" }\n")
		parentDir.writeMinimalReleaseToml()
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=override-demo
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=../mods
			reactor.test.framework=none
			""".trimIndent() + "\n"
		)
		modulesDir.writeFile(
			"gradle/libs.versions.toml",
			"[versions]\njava = \"27\"\n[libraries]\nworkspace-lib = { module = \"com.example:ws\", version = \"1.0\" }\n"
		)
		val mod = modulesDir.dir("sample")
		mod.writeFile("settings.gradle.kts", "rootProject.name = \"sample\"\n")
		mod.writeFile(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			val coords = libs.workspace.lib.get().toString()
			check(coords == "com.example:ws:1.0") { "Unexpected catalog entry: ${'$'}coords" }
			""".trimIndent() + "\n"
		)

		val (first, second) = assertStoreThenReuse(parentDir, ":sample:classes")
		assertEquals(TaskOutcome.UP_TO_DATE, first.task(":sample:classes")?.outcome)
		assertEquals(TaskOutcome.UP_TO_DATE, second.task(":sample:classes")?.outcome)
	}
}
