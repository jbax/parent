package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// End-to-end tests for external reactor extensions (`reactor.extensions.dir` and `reactor.extensions.enabled`).
class ReactorExtensionsTest {
	@TempDir lateinit var root: File

	private fun setupWorkspace(extraReactorProps: String = ""): Pair<File, File> {
		val parent = File(root, "parent").apply { mkdirs() }
		val modA = File(root, "mod-a").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/libs.versions.toml").writeText(
			"[versions]\njava = \"27\"\npmd = \"7.26.0\"\nspotbugs = \"4.9.8\"\njacoco = \"0.8.14\"\n"
		)
		File(parent, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		File(parent, "gradle/reactor.properties").writeText(
			"""
			reactor.name=ext-test
			reactor.base.package=com.example
			reactor.group=org.example
			reactor.test.framework=none
			$extraReactorProps
			""".trimIndent() + "\n"
		)
		File(parent, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "ext-test"
			plugins { id("org.jbax.reactor-view") }
			dependencyResolutionManagement {
				versionCatalogs {
					create("release") { from(files("gradle/release.versions.toml")) }
				}
			}
			""".trimIndent() + "\n"
		)
		File(parent, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(modA, "settings.gradle.kts").writeText("rootProject.name = \"mod-a\"\n")
		File(modA, "build.gradle.kts").writeText("plugins { id(\"org.jbax.internal-conventions\") }\n")
		File(modA, "docs/templates").mkdirs()
		File(modA, "docs/templates/README.md").writeText("# mod-a\n\nhello world\n")
		return parent to modA
	}

	@Test
	fun `top-level, root, and module extension scripts apply to their exact scopes and hook before render-docs`() {
		val extA = File(root, "ext-a").apply { mkdirs() }
		val extB = File(root, "ext-b").apply { mkdirs() }
		File(extA, "root").mkdirs()
		File(extA, "modules").mkdirs()

		File(extA, "shared-check.gradle.kts").writeText(
			"""
			val marker = project.name
			val markerDir = project.projectDir
			tasks.register("documentation-review") {
				doLast {
					println("REVIEW:" + marker)
					if (file(markerDir.resolve("docs/templates/README.md")).takeIf { it.isFile }?.readText()?.contains("FAIL_MARKER") == true) {
						throw org.gradle.api.GradleException("Review rejected " + marker)
					}
				}
			}
			tasks.matching { it.name == "render-docs" }.configureEach {
				dependsOn("documentation-review")
			}
			""".trimIndent() + "\n"
		)
		File(extA, "root/root-only.gradle.kts").writeText(
			"tasks.register(\"rootOnlyExt\") { doLast { println(\"ROOT_ONLY\") } }\n"
		)
		File(extA, "modules/module-only.gradle.kts").writeText(
			"val m = project.name\ntasks.register(\"moduleOnlyExt\") { doLast { println(\"MOD_ONLY:\" + m) } }\n"
		)
		File(extB, "second-dir.gradle.kts").writeText(
			"val m = project.name\ntasks.register(\"secondDirExt\") { doLast { println(\"SECOND:\" + m) } }\n"
		)

		val (parent, modA) = setupWorkspace("reactor.extensions.dir=../ext-a, ../ext-b")

		/// Shared + root + module + second directory all wire cleanly with zero warnings.
		val ok = GradleRunner.create().withProjectDir(parent)
			.withArguments(":rootOnlyExt", ":mod-a:moduleOnlyExt", ":mod-a:secondDirExt", ":mod-a:render-docs", "--warning-mode=all")
			.withPluginClasspath().build()
		assertTrue(ok.output.contains("ROOT_ONLY"), ok.output)
		assertTrue(ok.output.contains("MOD_ONLY:mod-a"), ok.output)
		assertTrue(ok.output.contains("SECOND:mod-a"), ok.output)
		assertTrue(ok.output.contains("REVIEW:mod-a"), ok.output)
		assertTrue(ok.output.indexOf("REVIEW:mod-a") < ok.output.indexOf("render-docs:"), "documentation-review must run before render-docs")
		assertTrue(File(modA, "README.md").isFile)
		assertFalse(ok.output.contains("Invocation of 'Task.project' at execution time"), ok.output)

		/// Scoped tasks must NOT leak across root/module boundary.
		val noRootOnMod = GradleRunner.create().withProjectDir(parent)
			.withArguments(":mod-a:rootOnlyExt").withPluginClasspath().buildAndFail()
		assertTrue(noRootOnMod.output.contains("not found in project ':mod-a'"), noRootOnMod.output)

		val noModOnRoot = GradleRunner.create().withProjectDir(parent)
			.withArguments(":moduleOnlyExt").withPluginClasspath().buildAndFail()
		assertTrue(noModOnRoot.output.contains("not found in root project"), noModOnRoot.output)

		/// Failing documentation-review must block render-docs from overwriting README.md!
		File(modA, "README.md").delete()
		File(modA, "docs/templates/README.md").writeText("# mod-a\n\nFAIL_MARKER\n")
		val blocked = GradleRunner.create().withProjectDir(parent)
			.withArguments(":mod-a:render-docs").withPluginClasspath().buildAndFail()
		assertTrue(blocked.output.contains("Review rejected mod-a"), blocked.output)
		assertFalse(File(modA, "README.md").exists(), "render-docs must not run when documentation-review fails")
	}

	@Test
	fun `missing extensions directory fails loudly and reactor extensions enabled false bypasses loading`() {
		val (parent, _) = setupWorkspace("reactor.extensions.dir=../does-not-exist")
		val missing = GradleRunner.create().withProjectDir(parent)
			.withArguments("help").withPluginClasspath().buildAndFail()
		assertTrue(missing.output.contains("Configured reactor.extensions.dir directory does not exist"), missing.output)

		val disabled = GradleRunner.create().withProjectDir(parent)
			.withArguments("help", "-Preactor.extensions.enabled=false").withPluginClasspath().build()
		assertTrue(disabled.output.contains("BUILD SUCCESSFUL"), disabled.output)
	}

	@Test
	fun `createView persists resolved canonical reactor extensions dir into gradle view properties`() {
		val extDir = File(root, "custom-ext").apply { mkdirs() }
		File(extDir, "ping.gradle.kts").writeText("tasks.register(\"extPing\") { doLast { println(\"PING_OK\") } }\n")
		val (parent, modA) = setupWorkspace("reactor.extensions.dir=../custom-ext")
		File(parent, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(parent, "gradlew.bat").writeText("@echo off\n")
		File(parent, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx2g\n")
		File(parent, "build-logic").mkdirs()
		modA.gitInitAndCommit("init mod-a")

		val viewsRoot = File(root, "views")
		val createRes = GradleRunner.create().withProjectDir(parent)
			.withArguments("createView", "--module=mod-a", "--views-root=${viewsRoot.absolutePath}")
			.withPluginClasspath().build()
		assertTrue(createRes.output.contains("View ready for module: mod-a"), createRes.output)

		val viewDir = File(viewsRoot, "mod-a")
		val viewProps = readPropertiesFile(File(viewDir, ReactorConfig.FILE_VIEW_PROPS))
		assertEquals(extDir.canonicalPath, viewProps[ReactorConfig.KEY_EXTENSIONS_DIR])
	}
}
