package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// End-to-end TestKit tests for `prepareRelease`:
/// - `v`-prefixed semantic tag creation and --minor / --major / --patch / --release-version / --dry-run
/// - Mandatory `render-docs --check` drift & direct-edit gate
/// - Property-driven pre-release gate tasks (`reactor.release.prepare.tasks`)
/// - Clean tree, duplicate tag, invalid flag combination, and view-clone guards
class PrepareReleaseTaskTest {
	@TempDir lateinit var projectDir: File
	@TempDir lateinit var siblingTempDir: File

	private fun setupModule(
		extraProps: String = "",
		extraBuild: String = "",
		withDocs: Boolean = true
	): GitRepo {
		File(projectDir, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "sample-lib"
			dependencyResolutionManagement {
				versionCatalogs {
					create("libs") { version("java", "27") }
					create("release") {
						version("revision", "1.0")
						version("internal-release", "AUTO")
					}
				}
			}
			""".trimIndent() + "\n"
		)
		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.versioning-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			$extraBuild
			""".trimIndent() + "\n"
		)
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.example
			reactor.test.framework=none
			reactor.version.tag-based=true
			reactor.version.initial=1.0.0
			reactor.release.tag.format=v{version}
			reactor.release.prepare.tasks=render-docs,javadoc
			$extraProps
			""".trimIndent() + "\n"
		)
		val src = File(projectDir, "src/main/java/org/example/Greeter.java").apply { parentFile.mkdirs() }
		src.writeText(
			"""
			package org.example;

			/// Sample documented greeter.
			public final class Greeter {
				/// Returns greeting text.
				public String hello() { return "hello"; }
			}
			""".trimIndent() + "\n"
		)
		File(projectDir, ".gitignore").writeText("build/\n.gradle/\n")
		if (withDocs) {
			File(projectDir, "docs/templates").mkdirs()
			File(projectDir, "docs/templates/README.md").writeText("# Sample Lib\n\nSimple library documentation.\n")
			File(projectDir, "README.md").writeText("# Sample Lib\n\nSimple library documentation.\n")
		}
		return projectDir.gitInitAndCommit("initial release candidate", branch = "main")
	}

	private fun runGradle(vararg args: String): BuildResult =
		GradleRunner.create().withProjectDir(projectDir)
			.withArguments(args.toList() + "--stacktrace")
			.withPluginClasspath().build()

	private fun runGradleFail(vararg args: String): BuildResult =
		GradleRunner.create().withProjectDir(projectDir)
			.withArguments(args.toList() + "--stacktrace")
			.withPluginClasspath().buildAndFail()

	@Test
	fun `increments initial, patch, minor, major, explicit versions with v-prefixed annotated tags and aligns tag versioning`() {
		val git = setupModule()

		/// Dry-run computes v1.0.0 without creating any tag.
		val dry = runGradle("prepareRelease", "--release-dry-run")
		assertTrue(dry.output.contains("tag=v1.0.0"), dry.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// First release -> v1.0.0 (initial version).
		val first = runGradle("prepareRelease")
		assertTrue(first.output.contains("Created release tag 'v1.0.0'"), first.output)
		assertTrue(git.tagExists("v1.0.0"))
		assertTrue(git.run("cat-file", "-t", "v1.0.0").contains("tag"), "release tag must be annotated")

		/// Versioning conventions recognize v1.0.0 cleanly when reactor.release.tag.format=v{version}.
		val helpOut = runGradle("help").output
		assertTrue(helpOut.contains("sample-lib (v1.0.0)"), helpOut)

		/// Default next bump -> patch v1.0.1.
		git.commitFile("notes.txt", "fix 1\n", "bug fix")
		runGradle("prepareRelease")
		assertTrue(git.tagExists("v1.0.1"))

		/// --minor -> v1.1.0.
		git.commitFile("notes.txt", "feat 1\n", "new feature")
		runGradle("prepareRelease", "--minor")
		assertTrue(git.tagExists("v1.1.0"))

		/// --major -> v2.0.0.
		git.commitFile("notes.txt", "breaking\n", "breaking change")
		runGradle("prepareRelease", "--major")
		assertTrue(git.tagExists("v2.0.0"))

		/// --patch -> v2.0.1.
		git.commitFile("notes.txt", "patch 2\n", "patch")
		runGradle("prepareRelease", "--patch")
		assertTrue(git.tagExists("v2.0.1"))

		/// --release-version -> v3.4.5.
		git.commitFile("notes.txt", "explicit\n", "explicit version")
		runGradle("prepareRelease", "--release-version=3.4.5")
		assertTrue(git.tagExists("v3.4.5"))

		/// Duplicate tag refused cleanly.
		val dup = runGradleFail("prepareRelease", "--release-version=3.4.5")
		assertTrue(dup.output.contains("already exists"), dup.output)
	}

	@Test
	fun `executes configured property gate tasks before tagging and aborts without tagging when any gate fails`() {
		val marker = File(projectDir, "build/custom-gate.ran")
		val git = setupModule(
			extraProps = "reactor.release.prepare.tasks=javadoc,customQualityGate\n",
			extraBuild = """
				tasks.register("customQualityGate") {
					doLast {
						if (project.findProperty("failGate") == "true") {
							throw GradleException("custom quality gate failed")
						}
						val f = file("build/custom-gate.ran")
						f.parentFile.mkdirs()
						f.writeText("ok")
					}
				}
			""".trimIndent()
		)

		/// Failing custom gate prevents tag creation!
		val failed = runGradleFail("prepareRelease", "-PfailGate=true")
		assertTrue(failed.output.contains("custom quality gate failed"), failed.output)
		assertFalse(git.tagExists("v1.0.0"), "no tag may be created when a configured gate fails")

		/// Passing custom gate runs before tagging and creates v1.0.0!
		val ok = runGradle("prepareRelease")
		assertTrue(ok.output.contains("Created release tag 'v1.0.0'"), ok.output)
		assertTrue(marker.isFile, "customQualityGate must have executed")
		assertTrue(git.tagExists("v1.0.0"))

		/// Missing configured gate task fails loudly before tagging.
		val missing = runGradleFail("prepareRelease", "-Preactor.release.prepare.tasks=javadoc,nonExistentGate")
		assertTrue(missing.output.contains("nonExistentGate"), missing.output)
		assertFalse(git.tagExists("v1.0.1"))
	}

	@Test
	fun `doc drift and direct rendered README edits block prepareRelease without creating a tag`() {
		val git = setupModule()

		/// 1. Template updated without re-rendering README -> prepareRelease fails and creates no tag!
		git.commitFile("docs/templates/README.md", "# Sample Lib\n\nUpdated template prose.\n", "update template only")
		val stale = runGradleFail("prepareRelease")
		assertTrue(stale.output.contains("out of date with template"), stale.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// Render & commit cleanly.
		runGradle("render-docs")
		git.run("add", ".")
		git.run("commit", "-m", "render updated docs")

		/// 2. Direct edit to README.md -> rescues prose to template, fails build, creates NO tag!
		File(projectDir, "README.md").writeText("# Sample Lib\n\nEdited rendered README directly.\n")
		val directEdit = runGradleFail("prepareRelease")
		assertTrue(directEdit.output.contains("Direct edit detected"), directEdit.output)
		assertTrue(File(projectDir, "docs/templates/README.md").readText().contains("Edited rendered README directly."))
		assertFalse(git.tagExists("v1.0.0"))

		/// 3. Re-render, commit rescued template, and prepareRelease succeeds!
		runGradle("render-docs")
		git.run("add", ".")
		git.run("commit", "-m", "commit rescued template")
		runGradle("prepareRelease")
		assertTrue(git.tagExists("v1.0.0"))
	}

	@Test
	fun `refuses dirty working tree, conflicting bump flags, and shared or release-tag views`() {
		val git = setupModule()

		/// Conflicting flags.
		val conflict = runGradleFail("prepareRelease", "--major", "--minor")
		assertTrue(conflict.output.contains("at most one"), conflict.output)

		/// Dirty working tree.
		File(projectDir, "untracked.txt").writeText("dirty\n")
		val dirty = runGradleFail("prepareRelease")
		assertTrue(dirty.output.contains("working tree is not clean"), dirty.output)
		assertFalse(git.tagExists("v1.0.0"))
		File(projectDir, "untracked.txt").delete()

		/// Shared plain view rejected.
		val sharedFail = runGradleFail(
			"prepareRelease",
			"-Preactor.view=sample-lib",
			"-Preactor.view.kind=shared"
		)
		assertTrue(sharedFail.output.contains("Refusing to prepare release from shared view"), sharedFail.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// Release-tag view rejected (already a detached tag checkout).
		val releaseTagFail = runGradleFail(
			"prepareRelease",
			"-Preactor.view=sample-lib",
			"-Preactor.view.kind=release-tag"
		)
		assertTrue(releaseTagFail.output.contains("Refusing to prepare release from release-tag view"), releaseTagFail.output)
		assertFalse(git.tagExists("v1.0.0"))
	}

	@Test
	fun `backport prepareRelease in worktree keeps reactor untouched, blocks worktree and reactor publish, and publishes from release-tag view`() {
		val git = setupModule(
			extraProps = """
				reactor.release.tag.format={module}_jdk{jdk}.{version}
				reactor.publish.require-release-tag-view=true
				reactor.publish.record-manifest=false
			""".trimIndent() + "\n"
		)
		/// Create a worktree clone of this module so main stays untouched on JDK 27.
		val worktreeDir = File(siblingTempDir, "backport-wt-17")
		git.run("worktree", "add", "-b", "view/2611271420-backport-17", worktreeDir.absolutePath, "main")
		val wtGit = GitRepo(worktreeDir)
		val mainShaBefore = git.headSha()

		/// Commit JDK 17 backport change inside the worktree clone only.
		wtGit.commitFile("backport-17.txt", "jdk 17 backport\n", "jdk 17 backport")

		/// 1. prepareRelease succeeds inside the WORKTREE clone and creates sample-lib_jdk17.5.5.0 without touching main!
		val tagged = GradleRunner.create().withProjectDir(worktreeDir)
			.withArguments(
				"prepareRelease",
				"--release-version=5.5.0",
				"-PtargetJdk=17",
				"-Preactor.view=sample-lib",
				"-Preactor.view.kind=worktree",
				"-Preactor.version.qualifier=2611271420",
				"--stacktrace"
			)
			.withPluginClasspath().build()
		assertTrue(tagged.output.contains("Created release tag 'sample-lib_jdk17.5.5.0'"), tagged.output)
		assertTrue(git.tagExists("sample-lib_jdk17.5.5.0"))
		assertEquals(mainShaBefore, git.headSha(), "main reactor branch must remain untouched")
		assertFalse(File(projectDir, "backport-17.txt").exists(), "main reactor working tree must remain untouched")

		/// 2. Tagged worktree suppresses dev timestamp qualifier so version resolves cleanly to 5.5.0.
		val taggedVersion = GradleRunner.create().withProjectDir(worktreeDir)
			.withArguments(
				"help",
				"-PtargetJdk=17",
				"-Preactor.view=sample-lib",
				"-Preactor.view.kind=worktree",
				"-Preactor.version.qualifier=2611271420"
			)
			.withPluginClasspath().build().output
		assertTrue(taggedVersion.contains("sample-lib (v5.5.0)"), taggedVersion)
		assertFalse(taggedVersion.contains("-2611271420"), taggedVersion)

		/// 3. WORKTREE stays strictly non-publishing even when HEAD sits on an exact release tag!
		val worktreePublishFail = GradleRunner.create().withProjectDir(worktreeDir)
			.withArguments(
				"publish",
				"-PtargetJdk=17",
				"-Preactor.view=sample-lib",
				"-Preactor.view.kind=worktree",
				"-Preactor.version.qualifier=2611271420",
				"--stacktrace"
			)
			.withPluginClasspath().buildAndFail()
		assertTrue(worktreePublishFail.output.contains("Refusing to release 'sample-lib' from worktree view"), worktreePublishFail.output)

		/// 4. REACTOR publish is ALSO blocked when reactor.publish.require-release-tag-view=true!
		git.run("tag", "-a", "sample-lib_jdk27.1.0.0", "-m", "Release 1.0.0")
		val reactorPublishFail = runGradleFail("publish", "-PtargetJdk=27")
		assertTrue(reactorPublishFail.output.contains("reactor.publish.require-release-tag-view=true"), reactorPublishFail.output)

		/// 5. Detached viewFromTag (release-tag) view publishes cleanly!
		val releaseTagDir = File(siblingTempDir, "rel-sample-lib-17")
		git.run("worktree", "add", "--detach", releaseTagDir.absolutePath, "sample-lib_jdk17.5.5.0")
		val releasePublishOk = GradleRunner.create().withProjectDir(releaseTagDir)
			.withArguments(
				"publish",
				"-PtargetJdk=17",
				"-Preactor.view=sample-lib",
				"-Preactor.view.kind=release-tag",
				"--stacktrace"
			)
			.withPluginClasspath().build()
		assertTrue(releasePublishOk.output.contains("BUILD SUCCESSFUL"), releasePublishOk.output)
		assertTrue(releasePublishOk.output.contains("sample-lib (v5.5.0)"), releasePublishOk.output)
	}

	@Test
	fun `fails loudly on missing release settings and never forces render-docs when omitted from prepare tasks`() {
		val git = setupModule()

		/// 1. Missing reactor.release.prepare.tasks blows up naming the missing property.
		git.commitFile(
			"gradle/reactor.properties",
			"reactor.group=org.example\nreactor.test.framework=none\nreactor.version.initial=1.0.0\nreactor.release.tag.format=v{version}\n",
			"remove prepare.tasks"
		)
		val missingGates = runGradleFail("prepareRelease")
		assertTrue(missingGates.output.contains("Missing required setting 'reactor.release.prepare.tasks'"), missingGates.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// 2. Missing reactor.release.tag.format blows up naming the missing property.
		git.commitFile(
			"gradle/reactor.properties",
			"reactor.group=org.example\nreactor.test.framework=none\nreactor.version.initial=1.0.0\nreactor.release.prepare.tasks=\n",
			"remove tag.format"
		)
		val missingTagFormat = runGradleFail("prepareRelease")
		assertTrue(missingTagFormat.output.contains("Missing required setting 'reactor.release.tag.format'"), missingTagFormat.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// 3. Missing reactor.version.initial (when no matching tags exist) blows up naming the missing property.
		git.commitFile(
			"gradle/reactor.properties",
			"reactor.group=org.example\nreactor.test.framework=none\nreactor.release.tag.format=v{version}\nreactor.release.prepare.tasks=\n",
			"remove version.initial"
		)
		val missingInitial = runGradleFail("prepareRelease")
		assertTrue(missingInitial.output.contains("Missing required setting 'reactor.version.initial'"), missingInitial.output)
		assertFalse(git.tagExists("v1.0.0"))

		/// 4. Removing render-docs from reactor.release.prepare.tasks does NOT force render-docs even with stale README!
		git.commitFile("docs/templates/README.md", "# Sample Lib\n\nStale template not re-rendered.\n", "make docs stale")
		git.commitFile(
			"gradle/reactor.properties",
			"reactor.group=org.example\nreactor.test.framework=none\nreactor.version.initial=1.0.0\nreactor.release.tag.format=v{version}\nreactor.release.prepare.tasks=javadoc\n",
			"configure prepare.tasks without render-docs"
		)
		val optOut = runGradle("prepareRelease")
		assertFalse(optOut.output.contains(":render-docs"), optOut.output)
		assertTrue(git.tagExists("v1.0.0"))
	}
}
