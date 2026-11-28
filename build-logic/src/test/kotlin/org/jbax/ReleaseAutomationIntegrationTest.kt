package org.jbax

import groovy.json.*
import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// End-to-end integration scenarios for push-button multi-repo release automation
/// and not-so-happy failure paths (rollbacks, qualified tag guards, unversioned deps,
/// secret guards, and Gradle 10/11 deprecation hygiene).
class ReleaseAutomationIntegrationTest {
	@TempDir lateinit var root: File

	private fun assertNoOurDeprecations(output: String) {
		assertFalse(output.contains("Task.project"), "Task.project warning found:\n$output")
		assertFalse(output.contains("Starting an external process at configuration time"), "Config-time external process warning found:\n$output")
	}

	private fun setupReactor(
		includeBenchmark: Boolean = true,
		benchmarkGit: Boolean = true,
		baseGit: Boolean = true
	): Map<String, File> {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, ".gitignore").writeText("build/\n.gradle/\n")
		File(parent, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(parent, "build-logic").mkdirs()
		File(parent, "build-logic/.gitkeep").writeText("")
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/libs.versions.toml").writeText(
			"""
			[versions]
			java = "27"
			jacoco = "0.8.16"
			junit5 = "5.10.2"
			junit-platform = "1.10.2"

			[libraries]
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit5" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version.ref = "junit-platform" }
			""".trimIndent()
		)
		File(parent, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(parent, "gradle/reactor.properties").writeText(
			"""
			reactor.name=automation-reactor
			reactor.group=org.jbax
			reactor.base.package=org.jbax
			reactor.modules.dir=..
			reactor.test.framework=junit
			reactor.version.tag-based=true
			reactor.ignored.dirs=parent,gradle,build,.gradle,.git,views,text-tests
			""".trimIndent()
		)
		File(parent, "settings.gradle.kts").writeText(
			"""
			import java.io.*
			import java.util.*
			rootProject.name = "automation-reactor"
			dependencyResolutionManagement {
				repositories { mavenCentral() }
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			val viewProps = Properties().apply {
				val f = File(rootDir, "gradle.view.properties")
				if (f.isFile) f.reader().use { load(it) }
			}
			val rawModulesDir = viewProps.getProperty("reactor.modules.dir", "..")
			val modulesDir = File(rawModulesDir).let { if (it.isAbsolute) it else File(rootDir, it.path) }.canonicalFile
			val ignored = setOf("parent", "gradle", "build", ".gradle", ".git", "views", "text-tests", "parent-scaffold")
			modulesDir.listFiles()?.filter { it.isDirectory && it.name !in ignored && File(it, "build.gradle.kts").isFile }
				?.sortedBy { it.name }?.forEach { dir ->
					include(":${'$'}{dir.name}")
					project(":${'$'}{dir.name}").projectDir = dir
				}
			""".trimIndent()
		)
		File(parent, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(parent, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx1g\n")

		val base = File(root, "base").apply { mkdirs() }
		File(base, ".gitignore").writeText("build/\n.gradle/\n")
		File(base, "settings.gradle.kts").writeText("rootProject.name = \"base\"\n")
		File(base, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.testing-conventions")
				id("org.jbax.versioning-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			""".trimIndent()
		)
		File(base, "src/main/java/org/jbax/base").mkdirs()
		File(base, "src/main/java/org/jbax/base/Core.java").writeText(
			"package org.jbax.base;\npublic class Core { public static String id() { return \"core\"; } }\n"
		)
		if (baseGit) base.gitInitAndCommit("base init", branch = "main").run("tag", "base_jdk27.0.9.0")

		val text = File(root, "text").apply { mkdirs() }
		File(text, ".gitignore").writeText("build/\n.gradle/\n")
		File(text, "settings.gradle.kts").writeText("rootProject.name = \"text\"\n")
		val benchDep = if (includeBenchmark) "\n\ttestImplementation(project(\":benchmark\"))" else ""
		File(text, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.testing-conventions")
				id("org.jbax.versioning-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			dependencies {
				api(project(":base"))$benchDep
			}
			""".trimIndent()
		)
		File(text, "src/main/java/org/jbax/text").mkdirs()
		File(text, "src/main/java/org/jbax/text/Formatter.java").writeText(
			"package org.jbax.text;\nimport org.jbax.base.Core;\npublic class Formatter { public static String format(String s) { return Core.id() + \":\" + s; } }\n"
		)
		File(text, "src/test/java/org/jbax/text").mkdirs()
		File(text, "src/test/java/org/jbax/text/FormatterTest.java").writeText(
			"""
			package org.jbax.text;
			import org.junit.jupiter.api.*;
			import static org.junit.jupiter.api.Assertions.*;
			${if (includeBenchmark) "import org.jbax.benchmark.*;" else ""}
			class FormatterTest {
				@Test void formats() {
					assertEquals("core:ok", Formatter.format("ok"));
					${if (includeBenchmark) "assertEquals(\"bench:core:ok\", BenchHelper.measure(\"ok\"));" else ""}
				}
			}
			""".trimIndent()
		)
		text.gitInitAndCommit("text init", branch = "main")

		val result = mutableMapOf("parent" to parent, "base" to base, "text" to text)
		if (includeBenchmark) {
			val bench = File(root, "benchmark").apply { mkdirs() }
			File(bench, ".gitignore").writeText("build/\n.gradle/\n")
			File(bench, "settings.gradle.kts").writeText("rootProject.name = \"benchmark\"\n")
			File(bench, "build.gradle.kts").writeText(
				"""
				plugins {
					id("org.jbax.java-conventions")
					id("org.jbax.testing-conventions")
					id("org.jbax.versioning-conventions")
				}
				dependencies { implementation(project(":text")) }
				""".trimIndent()
			)
			File(bench, "src/main/java/org/jbax/benchmark").mkdirs()
			File(bench, "src/main/java/org/jbax/benchmark/BenchHelper.java").writeText(
				"package org.jbax.benchmark;\nimport org.jbax.text.Formatter;\npublic class BenchHelper { public static String measure(String s) { return \"bench:\" + Formatter.format(s); } }\n"
			)
			if (benchmarkGit) bench.gitInitAndCommit("bench init", branch = "main").run("tag", "benchmark_jdk27.0.5.0")
			result["benchmark"] = bench
		}

		parent.gitInitAndCommit("parent init", branch = "main")
		return result
	}

	private fun runGradle(dir: File, vararg args: String): BuildResult =
		GradleRunner.create().withProjectDir(dir)
			.withArguments(*args, "--warning-mode=all", "--stacktrace")
			.withPluginClasspath().build()

	private fun runGradleFail(dir: File, vararg args: String): BuildResult =
		GradleRunner.create().withProjectDir(dir)
			.withArguments(*args, "--warning-mode=all", "--stacktrace")
			.withPluginClasspath().buildAndFail()

	@Test
	fun `full automated release train with test cycle, tag reuse, detached build, status, publish, and cleanup`() {
		val repos = setupReactor()
		val parent = repos.getValue("parent")
		val base = repos.getValue("base")
		val text = repos.getValue("text")
		val bench = repos.getValue("benchmark")
		val viewsDir = File(root, "views")

		val reuseFile = File(root, "reuse.properties").apply { writeText("base=base_jdk27.0.9.0\n") }
		val manifestResult = runGradle(
			parent, "releaseManifest",
			"-Preactor.release.module=text",
			"-Preactor.release.version=1.0.0",
			"-Preactor.release.tags.file=${reuseFile.path}"
		)
		assertNoOurDeprecations(manifestResult.output)
		val generatedToml = File(parent, "build/release/text/release-dependencies.toml")
		assertTrue(generatedToml.isFile)
		val tomlText = generatedToml.readText()
		assertTrue(tomlText.contains("[dependencies]\nbase = \"base_jdk27.0.9.0\""), tomlText)
		assertTrue(tomlText.contains("[test-dependencies]\nbenchmark = \"benchmark_jdk27.0.5.0\""), tomlText)

		GitRepo(text).commitFile("release-dependencies.toml", tomlText, "release 1.0.0")
		GitRepo(text).run("tag", "text_jdk27.1.0.0")

		val fromTag = runGradle(
			parent, "viewFromTag",
			"--tag=text_jdk27.1.0.0", "--slug=verify-100", "--views-root=${viewsDir.path}"
		)
		assertNoOurDeprecations(fromTag.output)
		val viewDir = File(viewsDir, "verify-100")
		assertTrue(File(viewDir, "modules/benchmark/build.gradle.kts").isFile)

		val statusRes = runGradle(
			parent, "viewStatus",
			"--view=verify-100", "--views-root=${viewsDir.path}", "--json"
		)
		assertNoOurDeprecations(statusRes.output)
		val jsonStart = statusRes.output.indexOf("{\n")
		val jsonEnd = statusRes.output.lastIndexOf("\n}") + 2
		@Suppress("UNCHECKED_CAST")
		val parsed = JsonSlurper().parseText(statusRes.output.substring(jsonStart, jsonEnd)) as Map<String, Any?>
		@Suppress("UNCHECKED_CAST")
		val byName = (parsed["participants"] as List<Map<String, Any?>>).associateBy { it["name"].toString() }
		assertEquals("owner", byName.getValue("text")["role"])
		assertEquals("text_jdk27.1.0.0", byName.getValue("text")["tag"])
		assertEquals("dependency", byName.getValue("base")["role"])
		assertEquals("base_jdk27.0.9.0", byName.getValue("base")["tag"])
		assertEquals("test-dependency", byName.getValue("benchmark")["role"])
		assertEquals("benchmark_jdk27.0.5.0", byName.getValue("benchmark")["tag"])

		val detachedBuild = runGradle(viewDir, ":text:test", ":text:publishToMavenLocal")
		assertTrue(detachedBuild.output.contains("text (v1.0.0)"), detachedBuild.output)
		assertTrue(detachedBuild.output.contains("base (v0.9.0)"), detachedBuild.output)
		assertNoOurDeprecations(detachedBuild.output)

		val destroy = runGradle(parent, "viewDestroy", "--view=verify-100", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(destroy.output)
		assertFalse(viewDir.exists())
		listOf(parent, base, text, bench).forEach { repo ->
			val wt = GitRepo(repo).run("worktree", "list", "--porcelain")
			assertFalse(wt.contains("verify-100"), "Lingering worktree in ${repo.name}:\n$wt")
		}
	}

	@Test
	fun `releaseManifest blocks qualified tag reuse and unversioned test or production modules`() {
		val repos = setupReactor(includeBenchmark = true, benchmarkGit = false)
		val parent = repos.getValue("parent")

		val unversionedBench = runGradleFail(parent, "releaseManifest", "-Preactor.release.module=text", "-Preactor.release.version=1.0.0")
		assertTrue(unversionedBench.output.contains("unversioned modules"), unversionedBench.output)

		val bench = repos.getValue("benchmark")
		bench.gitInitAndCommit("now versioned", branch = "main").run("tag", "benchmark_jdk21.0.5.0")

		val qualifiedReuse = File(root, "qualified-reuse.properties").apply { writeText("base=base_jdk21.1.0.0-rc.1\n") }
		val qualifiedLeak = runGradleFail(
			parent, "releaseManifest",
			"-Preactor.release.module=text", "-Preactor.release.version=1.0.0",
			"-PtargetJdk=21", "-Preactor.release.tags.file=${qualifiedReuse.path}"
		)
		assertTrue(qualifiedLeak.output.contains("cannot reuse qualified tag"), qualifiedLeak.output)

		val cleanReuse = File(root, "clean-reuse.properties").apply { writeText("base=base_jdk21.0.9.0\n") }
		val validReuse = runGradle(
			parent, "releaseManifest",
			"-Preactor.release.module=text", "-Preactor.release.version=1.0.0",
			"-PtargetJdk=21", "-Preactor.release.tags.file=${cleanReuse.path}"
		)
		assertTrue(validReuse.output.contains("BUILD SUCCESSFUL"))
		assertTrue(File(parent, "build/release/text/release-dependencies.toml").readText().contains("base = \"base_jdk21.0.9.0\""))
	}

	@Test
	fun `viewFromTag rolls back all worktrees when test dependency commit is missing`() {
		val repos = setupReactor()
		val parent = repos.getValue("parent")
		val base = repos.getValue("base")
		val text = repos.getValue("text")
		val parentSha = GitRepo(parent).run("rev-parse", "HEAD")
		val viewsDir = File(root, "views")

		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "1.0.1"
			jdk = 27
			tag = "text_jdk27.1.0.1"
			parent = "$parentSha"

			[dependencies]
			base = "base_jdk27.0.9.0"

			[test-dependencies]
			benchmark = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef"
			""".trimIndent(),
			"missing test dep ref"
		)
		GitRepo(text).run("tag", "text_jdk27.1.0.1")
		runGradleFail(parent, "viewFromTag", "--tag=text_jdk27.1.0.1", "--slug=rollback-test", "--views-root=${viewsDir.path}")
		assertFalse(File(viewsDir, "rollback-test").exists())
		listOf(parent, base, text).forEach { repo ->
			val wt = GitRepo(repo).run("worktree", "list", "--porcelain")
			assertFalse(wt.contains("rollback-test"), "Rollback leaked worktree in ${repo.name}:\n$wt")
		}
	}

	@Test
	fun `qualified version and secrets guards fail cleanly before remote publish`() {
		val proj = File(root, "manifest-gate").apply { mkdirs() }
		File(proj, ".gitignore").writeText("build/\n.gradle/\n")
		File(proj, "settings.gradle.kts").writeText("rootProject.name = \"text\"\n")
		File(proj, "build.gradle.kts").writeText(
			"plugins { id(\"org.jbax.publishing-conventions\") }\ngroup = \"org.jbax\"\nversion = \"1.0.0-rc.1\"\n"
		)
		File(proj, "gradle").mkdirs()
		File(proj, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(proj, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.publish.backport.url=http://127.0.0.1:1/repo
			reactor.publish.backport.allow-insecure=true
			reactor.publish.require-tag=true
			""".trimIndent()
		)
		proj.gitInitAndCommit("prerelease version").run("tag", "text_jdk21.1.0.0-rc.1")

		val qualifierAttempt = runGradleFail(proj, "publishMavenPublicationToBackportRepository", "-PtargetJdk=21")
		assertTrue(qualifierAttempt.output.contains("has a qualifier"), qualifierAttempt.output)

		File(proj, "build.gradle.kts").writeText(
			"plugins { id(\"org.jbax.publishing-conventions\") }\ngroup = \"org.jbax\"\nversion = \"1.0.1\"\n"
		)
		GitRepo(proj).commitAll("release version")
		GitRepo(proj).run("tag", "text_jdk21.1.0.1")

		val blankEnv = runGradleFail(proj, "publishMavenPublicationToBackportRepository", "-PtargetJdk=21", "-Preactor.secrets.file=env:")
		assertTrue(blankEnv.output.contains("names no environment variable"), blankEnv.output)

		val unsetEnv = runGradleFail(proj, "publishMavenPublicationToBackportRepository", "-PtargetJdk=21", "-Preactor.secrets.file=env:JBAX_UNSET_SECRET_PATH_XYZ")
		assertTrue(unsetEnv.output.contains("is not set"), unsetEnv.output)

		val blankCreds = File(root, "blank-creds.properties").apply { writeText("reactor.publish.backport.username=\nreactor.publish.backport.password=\n") }
		val missingCreds = runGradleFail(proj, "publishMavenPublicationToBackportRepository", "-PtargetJdk=21", "-Preactor.secrets.file=${blankCreds.path}")
		assertTrue(missingCreds.output.contains("username/password are not set"), missingCreds.output)
	}

	@Test
	fun `view lifecycle CLI tasks run with zero Gradle 10 or 11 deprecation warnings`() {
		val repos = setupReactor(includeBenchmark = false)
		val parent = repos.getValue("parent")
		val viewsDir = File(root, "views")

		val created = runGradle(parent, "createView", "--module=text", "--view-name=plain-text", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(created.output)

		val cloned = runGradle(parent, "viewClone", "--source-view=plain-text", "--slug=work-text", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(cloned.output)

		val synced = runGradle(parent, "viewSync", "--view=work-text", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(synced.output)

		val mergedDry = runGradle(parent, "viewMerge", "--view=work-text", "--merge-dry-run", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(mergedDry.output)
		assertTrue(mergedDry.output.contains("Nothing to merge"), mergedDry.output)

		val destroyed = runGradle(parent, "viewDestroy", "--view=work-text", "--views-root=${viewsDir.path}")
		assertNoOurDeprecations(destroyed.output)
		assertFalse(File(viewsDir, "work-text").exists())
	}

	@Test
	fun `viewFromTag guards against missing manifest, existing view collision, and missing local repo without scm`() {
		val repos = setupReactor(includeBenchmark = false)
		val parent = repos.getValue("parent")
		val text = repos.getValue("text")
		val parentSha = GitRepo(parent).run("rev-parse", "HEAD")
		val viewsDir = File(root, "views")

		GitRepo(text).run("tag", "text_jdk27.0.1.0")
		val noManifest = runGradleFail(parent, "viewFromTag", "--tag=text_jdk27.0.1.0", "--slug=no-manifest", "--views-root=${viewsDir.path}")
		assertTrue(noManifest.output.contains("has no release-dependencies.toml"), noManifest.output)
		assertFalse(File(viewsDir, "no-manifest").exists())

		val existing = File(viewsDir, "already-here").apply { mkdirs() }
		val sentinel = File(existing, "keep.txt").apply { writeText("do-not-delete\n") }
		val collision = runGradleFail(parent, "viewFromTag", "--tag=text_jdk27.0.1.0", "--slug=already-here", "--views-root=${viewsDir.path}")
		assertTrue(collision.output.contains("View already exists"), collision.output)
		assertTrue(sentinel.isFile)

		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "0.2.0"
			jdk = 27
			tag = "text_jdk27.0.2.0"
			parent = "$parentSha"

			[dependencies]
			ghost = "ghost_jdk27.0.9.0"
			""".trimIndent(),
			"manifest for missing repo"
		)
		GitRepo(text).run("tag", "text_jdk27.0.2.0")

		val noScm = runGradleFail(parent, "viewFromTag", "--tag=text_jdk27.0.2.0", "--slug=missing-ghost", "--views-root=${viewsDir.path}")
		assertTrue(noScm.output.contains("absent locally and reactor.scm.url is unset"), noScm.output)
		assertFalse(File(viewsDir, "missing-ghost").exists())
		assertFalse(GitRepo(parent).run("worktree", "list", "--porcelain").contains("missing-ghost"))
	}
}
