package org.jbax

import org.gradle.testkit.runner.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// End-to-end tests exercising the parent reactor infrastructure strictly under JUnit 5 (zero TestNG in catalog).
class JUnitReactorInfrastructureTest {
	@TempDir lateinit var tempDir: File

	private fun createPureJUnitReactor(name: String, viewsDir: File): File {
		val root = File(tempDir, name).apply { mkdirs() }
		File(root, "gradle/libs.versions.toml").apply {
			parentFile.mkdirs()
			writeText(
				"""
				[versions]
				java = "27"
				pmd = "7.26.0"
				spotbugs = "4.9.8"
				jacoco = "0.8.16"
				junit = "5.11.4"

				[libraries]
				junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit" }
				junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version = "1.11.4" }
				""".trimIndent() + "\n"
			)
		}
		File(root, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(root, "gradle/reactor.properties").writeText(
			"""
			reactor.name=junit-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.views.root=${viewsDir.absolutePath}
			reactor.test.framework=junit
			reactor.test.require-suite=true
			reactor.test.timeout=5m
			reactor.test.reports=true
			reactor.cpd.min-tokens=15
			reactor.release.tag.format=v{version}
			reactor.release.prepare.tasks=render-docs,test,javadoc
			reactor.release.prepare.tasks.root=
			reactor.version.initial=1.0.0
			reactor.profiles.file=gradle/profiles.properties
			""".trimIndent() + "\n"
		)
		File(root, "gradle/profiles.properties").writeText(
			"""
			quickcheck.run=compile
			quickcheck.choose=test --tests *, test
			quickcheck.reject=javadoc, jar, jacoco*, --rerun-tasks
			quickcheck.timeout=30s
			""".trimIndent() + "\n"
		)
		File(root, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "junit-lab"
			plugins { id("org.jbax.reactor-view") }
			dependencyResolutionManagement {
				repositories { mavenCentral() }
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			""".trimIndent() + "\n"
		)
		File(root, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		return root
	}

	private fun runGradle(projectDir: File, vararg args: String): GradleRunner =
		GradleRunner.create()
			.withProjectDir(projectDir)
			.withPluginClasspath()
			.withArguments(*args, "--stacktrace")

	@Test
	fun `junit reactor supports initializeModule, private tests, prepareRelease, and real viewList test-failure plus non-src update detection`() {
		val viewsDir = File(tempDir, "views").apply { mkdirs() }
		val root = createPureJUnitReactor("junit-e2e", viewsDir)

		// 1. initializeModule under reactor.test.framework=junit must NOT create testng.xml.
		val scaffold = runGradle(root, "initializeModule", "--mode=OSS", "--module=demo").build()
		assertEquals(TaskOutcome.SUCCESS, scaffold.task(":initializeModule")?.outcome)
		val demoDir = File(root, "modules/demo")
		assertTrue(File(demoDir, "build.gradle.kts").isFile)
		assertFalse(File(demoDir, "src/test/resources/testng.xml").exists(), "JUnit scaffolding must not create testng.xml")

		// Add production class + public JUnit 5 test + private sibling test repo (demo-tests) without any suite XML.
		File(demoDir, "src/main/java/module-info.java").writeText("module org.example.demo { exports org.example.demo; }\n")
		File(demoDir, "src/main/java/org/example/demo/Calc.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.demo;
				/// Basic calculator.
				public final class Calc {
					/// Adds two integers.
					public static int add(int a, int b) { return a + b; }
				}
				""".trimIndent() + "\n"
			)
		}
		File(demoDir, "src/test/java/org/example/demo/CalcPublicTest.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.demo;
				import org.junit.jupiter.api.*;
				import static org.junit.jupiter.api.Assertions.*;
				class CalcPublicTest {
					@Test void addsNumbers() { assertEquals(5, Calc.add(2, 3)); }
				}
				""".trimIndent() + "\n"
			)
		}
		val privateTestsDir = File(root, "modules/demo-tests").apply { mkdirs() }
		File(privateTestsDir, "src/test/java/org/example/demo/CalcPrivateTest.java").apply {
			parentFile.mkdirs()
			writeText(
				"""
				package org.example.demo;
				import org.junit.jupiter.api.*;
				import static org.junit.jupiter.api.Assertions.*;
				class CalcPrivateTest {
					@Test void privateNegativeCheck() { assertEquals(-1, Calc.add(2, -3)); }
				}
				""".trimIndent() + "\n"
			)
		}

		// 2. Both public and private JUnit 5 tests execute cleanly under quickcheck --tests *.
		val passRun = runGradle(root, ":demo:quickcheck", "--tests", "*").build()
		assertEquals(TaskOutcome.SUCCESS, passRun.task(":demo:quickcheck")?.outcome)
		val xmlDir = File(demoDir, "build/test-results/test")
		assertTrue(File(xmlDir, "TEST-org.example.demo.CalcPublicTest.xml").isFile)
		assertTrue(File(xmlDir, "TEST-org.example.demo.CalcPrivateTest.xml").isFile)

		// 3. prepareRelease works end-to-end on a pure-JUnit module.
		val git = GitRepo(demoDir)
		git.run("init")
		git.run("config", "user.email", "test@example.com")
		git.run("config", "user.name", "Test")
		git.run("add", ".")
		git.run("commit", "-m", "initial")
		val releaseRes = runGradle(root, ":demo:prepareRelease", "--minor").build()
		assertEquals(TaskOutcome.SUCCESS, releaseRes.task(":demo:prepareRelease")?.outcome)
		assertEquals("v1.1.0", git.exactTagsAtHead("v*").singleOrNull())

		// 4. Real failing JUnit 5 tests (1 assertion failure + 1 uncaught runtime error) are detected by viewList.
		File(demoDir, "src/test/java/org/example/demo/FailingJUnitTest.java").writeText(
			"""
			package org.example.demo;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			class FailingJUnitTest {
				@Test void assertionFailure() { assertEquals(99, Calc.add(1, 1)); }
				@Test void runtimeError() { throw new IllegalStateException("boom"); }
			}
			""".trimIndent() + "\n"
		)
		val failRun = runGradle(root, ":demo:test").buildAndFail()
		assertEquals(TaskOutcome.FAILED, failRun.task(":demo:test")?.outcome)

		val viewDir = File(viewsDir, "junit-view").apply { mkdirs() }
		ViewSupport.writeManifest(
			viewDir,
			linkedMapOf(
				"schema" to 1,
				"kind" to ReactorViewKind.SHARED.id,
				"view" to "junit-view",
				"targets" to listOf("demo"),
				"createdAt" to "2026-01-01T00:00:00Z",
				"participants" to listOf(
					mapOf("name" to "demo", "kind" to ViewParticipant.KIND_MODULE, "repo" to demoDir.absolutePath, "git" to true)
				)
			)
		)

		val listRes = runGradle(root, "viewList").build()
		assertTrue(listRes.output.contains("junit-view\tshared\tfailing-tests(2)"), listRes.output)

		// 5. Editing a file inside a custom non-src/non-docs directory advances viewList UPDATED timestamp.
		val beforeUpdated = ViewListTask.scanViews(viewsDir).single().updatedAt
		val customFile = File(demoDir, "config/service.conf").apply { parentFile.mkdirs(); writeText("mode=fast\n") }
		val futureMillis = beforeUpdated.toEpochMilli() + 120_000L
		assertTrue(customFile.setLastModified(futureMillis))
		val afterUpdated = ViewListTask.scanViews(viewsDir).single().updatedAt
		assertTrue(afterUpdated.toEpochMilli() >= futureMillis, "Expected custom dir edit to advance updatedAt ($beforeUpdated -> $afterUpdated)")
	}
}
