package org.jbax

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import com.github.tomakehurst.wiremock.http.*
import groovy.json.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.gradle.testkit.runner.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.jar.*

/// Catastrophic failure and recovery tests covering partial merge/push recovery,
/// mid-sync rebase conflict resolve/abort, crashed locks, deleted worktrees,
/// mid-rename rollback, corrupt manifests, transient HTTP faults, public export
/// security guards, release audit manifests, shading guards, and CI workflows.
class CatastrophicRecoveryTest {
	@TempDir lateinit var root: File

	private inline fun <reified T : Task> Project.task(name: String): T =
		tasks.register(name, T::class.java).get()

	private fun repo(name: String, parentDir: File = File(root, "reactor")): File {
		val dir = File(parentDir, name).apply { mkdirs() }
		File(dir, "build.gradle.kts").writeText("// $name\n")
		File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
		dir.gitInitAndCommit("init", branch = "main")
		return dir
	}

	private fun setupCloneFixture(): Triple<Project, File, Pair<File, File>> {
		val base = repo("base")
		val text = repo("text")
		GitRepo(text).commitFile("build.gradle.kts", "dependencies { implementation(project(\":base\")) }\n", "depend on base")
		val reactor = File(root, "reactor")
		val views = File(root, "views").apply { mkdirs() }
		val source = File(views, "source").apply { mkdirs() }
		File(source, "settings.gradle.kts").writeText("rootProject.name = \"source\"\n")
		File(source, "build.gradle.kts").writeText("// fixture\n")
		File(source, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(source, "gradle").mkdirs()
		File(source, "build-logic").mkdirs()
		val manifest = linkedMapOf<String, Any?>(
			"schema" to 1, "kind" to "shared", "view" to "source", "targets" to listOf("text"),
			"mode" to "dependencies", "modulesDir" to reactor.path,
			"modules" to listOf("base", "text"), "order" to listOf("base", "text"), "cycles" to emptyList<Any>(),
			"planHash" to "sha256:" + "a".repeat(64),
			"createdAt" to "2026-01-01T00:00:00Z",
			"participants" to listOf(
				mapOf("name" to "base", "kind" to "module", "repo" to base.path, "git" to true),
				mapOf("name" to "text", "kind" to "module", "repo" to text.path, "git" to true)
			)
		)
		File(source, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
		val project = ProjectBuilder.builder().withProjectDir(File(root, "project").apply { mkdirs() }).build()
		return Triple(project, views, base to text)
	}

	private fun createClone(project: Project, views: File, slug: String): File {
		val clone = project.task<ViewCloneTask>("viewClone_$slug")
		clone.sourceView.set(File(views, "source").path)
		clone.slug.set(slug)
		clone.viewsRoot.set(views.path)
		clone.cloneView()
		return File(views, slug)
	}

	@Test
	fun `partial multi-repo merge push failure preserves clone and recovers cleanly after rebase and push`() {
		val (project, views, repos) = setupCloneFixture()
		val (base, text) = repos

		val baseBare = File(root, "base-origin.git")
		val textBare = File(root, "text-origin.git")
		GitRepo(root).run("clone", "--bare", base.path, baseBare.path)
		GitRepo(root).run("clone", "--bare", text.path, textBare.path)
		GitRepo(base).run("remote", "add", "origin", baseBare.path)
		GitRepo(text).run("remote", "add", "origin", textBare.path)
		GitRepo(base).run("push", "-q", "-u", "origin", "main")
		GitRepo(text).run("push", "-q", "-u", "origin", "main")

		val clone = createClone(project, views, "partial-push")
		GitRepo(File(clone, "modules/base")).commitFile("base-feature.txt", "base\n", "base feature")
		GitRepo(File(clone, "modules/text")).commitFile("text-feature.txt", "text\n", "text feature")

		/// Advance origin/text independently so base pushes cleanly while text push fails non-fast-forward.
		val other = File(root, "remote-pusher")
		GitRepo(root).run("clone", textBare.path, other.path)
		GitRepo(other).commitFile("concurrent.txt", "remote\n", "concurrent upstream commit")
		GitRepo(other).run("push", "-q", "origin", "main")

		val merge = project.task<ViewMergeTask>("mergePartialPush")
		merge.view.set(clone.path); merge.viewsRoot.set(views.path); merge.push.set(true); merge.keep.set(false)
		assertThrows(GradleException::class.java) { merge.mergeView() }

		/// Clone must still exist; base was pushed while text remained unpushed.
		assertTrue(clone.isDirectory)
		assertTrue(GitRepo(baseBare).run("log", "--oneline", "main").contains("merge view"))
		assertFalse(GitRepo(textBare).run("log", "--oneline", "main").contains("merge view"))

		/// Recovery: fetch + rebase text onto origin/main, push, then clean up clone.
		val textGit = GitRepo(text)
		textGit.run("fetch", "origin", "main")
		textGit.run("-c", "user.name=test", "-c", "user.email=test@example.com", "rebase", "origin/main")
		textGit.run("push", "-q", "origin", "main")
		assertTrue(GitRepo(textBare).run("log", "--oneline", "main").contains("text feature"))

		val destroy = project.task<ViewDestroyTask>("destroyAfterRecover")
		destroy.view.set(clone.path); destroy.viewsRoot.set(views.path); destroy.force.set(true)
		destroy.destroy()
		assertFalse(clone.exists())
		assertFalse(GitRepo(base).run("worktree", "list").contains("partial-push"))
		assertFalse(GitRepo(text).run("worktree", "list").contains("partial-push"))
	}

	@Test
	fun `mid-sync rebase conflict supports both resolve-and-resume and force-destroy recovery`() {
		val (project, views, repos) = setupCloneFixture()
		val (base, text) = repos

		/// Path A: resolve conflict, continue rebase, rerun viewSync.
		val cloneA = createClone(project, views, "sync-resolve")
		GitRepo(base).commitFile("base-up.txt", "up\n", "base up")
		GitRepo(File(cloneA, "modules/text")).commitFile("shared.txt", "clone-side\n", "clone edit")
		GitRepo(text).commitFile("shared.txt", "base-side\n", "base edit")

		val syncA = project.task<ViewSyncTask>("syncA")
		syncA.view.set(cloneA.path); syncA.viewsRoot.set(views.path)
		assertThrows(GradleException::class.java) { syncA.sync() }
		assertTrue(File(cloneA, "modules/base/base-up.txt").isFile)
		val textWtA = GitRepo(File(cloneA, "modules/text"))
		assertNotNull(textWtA.inProgressOperation())

		File(cloneA, "modules/text/shared.txt").writeText("resolved-both\n")
		textWtA.run("add", "shared.txt")
		textWtA.run("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "core.editor=true", "rebase", "--continue")
		assertNull(textWtA.inProgressOperation())

		val syncARetry = project.task<ViewSyncTask>("syncARetry")
		syncARetry.view.set(cloneA.path); syncARetry.viewsRoot.set(views.path)
		syncARetry.sync()
		assertEquals("resolved-both\n", File(cloneA, "modules/text/shared.txt").readText())

		/// Path B: hit conflict mid-rebase, recover via viewDestroy --force without leaving broken worktrees.
		val cloneB = createClone(project, views, "sync-abort")
		GitRepo(File(cloneB, "modules/text")).commitFile("conflict2.txt", "clone2\n", "clone2")
		GitRepo(text).commitFile("conflict2.txt", "base2\n", "base2")

		val syncB = project.task<ViewSyncTask>("syncB")
		syncB.view.set(cloneB.path); syncB.viewsRoot.set(views.path)
		assertThrows(GradleException::class.java) { syncB.sync() }
		assertNotNull(GitRepo(File(cloneB, "modules/text")).inProgressOperation())

		val forceDestroy = project.task<ViewDestroyTask>("forceDestroyMidRebase")
		forceDestroy.view.set(cloneB.path); forceDestroy.viewsRoot.set(views.path); forceDestroy.force.set(true)
		forceDestroy.destroy()
		assertFalse(cloneB.exists())
		assertFalse(GitRepo(text).run("worktree", "list", "--porcelain").contains("sync-abort"))
	}

	@Test
	fun `stale lock file, deleted worktree directory, mid-rename crash, and corrupt view json all recover safely`() {
		val (project, views, repos) = setupCloneFixture()
		val (base, text) = repos

		/// 1. Stale lock file left on disk by an exited process must never wedge future runs.
		val lockRoot = File(root, "stale-lock-root").apply { mkdirs() }
		File(lockRoot, ReactorConfig.LOCK_MERGE).writeText("stale-pid\n")
		var acquired = false
		ViewSupport.withLock(lockRoot, ReactorConfig.LOCK_MERGE) { acquired = true }
		assertTrue(acquired)

		/// 2. Manually deleted worktree dir is cleaned and branch deleted by viewDestroy --force.
		val deletedWtClone = createClone(project, views, "deleted-wt")
		val deletedBranch = ViewManifest.read(deletedWtClone).branch
		File(deletedWtClone, "modules/text").deleteRecursively()
		val destroyDeleted = project.task<ViewDestroyTask>("destroyDeletedWt")
		destroyDeleted.view.set(deletedWtClone.path); destroyDeleted.viewsRoot.set(views.path); destroyDeleted.force.set(true)
		destroyDeleted.destroy()
		assertFalse(deletedWtClone.exists())
		assertFalse(GitRepo(text).branchExists(deletedBranch))
		assertFalse(GitRepo(text).run("worktree", "list", "--porcelain").contains("deleted-wt"))

		/// 3. Mid-rename failure on participant #2 rolls back participant #1 path and original branch.
		val renameClone = createClone(project, views, "rename-rollback")
		val originalBranch = ViewManifest.read(renameClone).branch
		File(renameClone, "modules/text").deleteRecursively()
		val renameTask = project.task<ViewRenameTask>("renameFailRollback")
		renameTask.view.set(renameClone.path); renameTask.newSlug.set("rename-target"); renameTask.viewsRoot.set(views.path)
		assertThrows(GradleException::class.java) { renameTask.renameView() }
		assertFalse(File(views, "rename-target").exists())
		assertTrue(File(renameClone, "modules/base").isDirectory)
		assertEquals(originalBranch, GitRepo(File(renameClone, "modules/base")).branch())
		assertTrue(GitRepo(base).branchExists(originalBranch))

		/// 4. Corrupt .view.json in one view must not crash viewList for healthy views.
		val corruptView = File(views, "corrupt-view").apply { mkdirs() }
		File(corruptView, ".view.json").writeText("{ truncated-json")
		val listRoot = File(root, "list-root").apply { mkdirs() }
		File(listRoot, "settings.gradle.kts").writeText("rootProject.name = \"list-root\"\n")
		File(listRoot, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(listRoot, "gradle").mkdirs()
		File(listRoot, "gradle/reactor.properties").writeText("reactor.views.root=${views.absolutePath}\n")
		val listResult = GradleRunner.create().withProjectDir(listRoot)
			.withArguments("viewList", "--stacktrace").withPluginClasspath().build()
		assertTrue(listResult.output.contains("corrupt-view\t<corrupt>"), listResult.output)
		assertTrue(listResult.output.contains("source\tshared"), listResult.output)
	}

	@Test
	fun `transient HTTP 503, 429, and connection reset fail cleanly without leaking secrets and succeed on retry`() {
		val server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		try {
			val proj = File(root, "transient-http").apply { mkdirs() }
			val secrets = File(root, "transient.secrets.properties").apply {
				writeText("reactor.publish.backport.username=ci-user\nreactor.publish.backport.password=super-secret-token-99\n")
			}
			File(proj, ".gitignore").writeText("build/\n.gradle/\n")
			File(proj, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
			File(proj, "build.gradle.kts").writeText(
				"plugins { id(\"org.jbax.publishing-conventions\") }\ngroup = \"org.jbax\"\nversion = \"1.0.0\"\n"
			)
			File(proj, "gradle").mkdirs()
			File(proj, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
			File(proj, "gradle/reactor.properties").writeText(
				"""
				reactor.group=org.jbax
				reactor.publish.backport.url=http://127.0.0.1:${server.port()}/repo
				reactor.publish.backport.allow-insecure=true
				reactor.publish.require-tag=true
				reactor.secrets.file=${secrets.absolutePath}
				""".trimIndent()
			)
			proj.gitInitAndCommit().run("tag", "fixture_jdk21.1.0.0")

			val runner = {
				GradleRunner.create().withProjectDir(proj)
					.withArguments("publishMavenPublicationToBackportRepository", "-PtargetJdk=21", "--stacktrace")
					.withPluginClasspath()
			}

			/// 1. Server returns 503 Service Unavailable.
			server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(503)))
			val fail503 = runner().buildAndFail()
			assertFalse(fail503.output.contains("super-secret-token-99"))

			/// 2. Server returns 429 Too Many Requests.
			server.resetAll()
			server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(429)))
			val fail429 = runner().buildAndFail()
			assertFalse(fail429.output.contains("super-secret-token-99"))

			/// 3. Server resets TCP connection mid-upload.
			server.resetAll()
			server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
			val failReset = runner().buildAndFail()
			assertFalse(failReset.output.contains("super-secret-token-99"))

			/// 4. Recovery: server comes back online (201 Created), retry succeeds cleanly.
			server.resetAll()
			server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(201)))
			val recovered = runner().build()
			assertTrue(recovered.output.contains("BUILD SUCCESSFUL"))
		} finally {
			server.stop()
		}
	}

	@Test
	fun `publicExport blocks commented-out isOss, internal modules, existing output, and strips all secret and test files`() {
		val reactor = File(root, "export-reactor").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(reactor).build()

		fun moduleDir(name: String, buildScript: String): File =
			File(reactor, "modules/$name").apply {
				mkdirs()
				File(this, "build.gradle.kts").writeText(buildScript)
				File(this, "src/main/java").mkdirs()
				File(this, "src/main/java/Api.java").writeText("public class Api {}\n")
			}

		val lineCommented = moduleDir("line-comment", "plugins { id(\"java\") }\n// extra[\"isOss\"] = true\n")
		val blockCommented = moduleDir("block-comment", "plugins { id(\"java\") }\n/* extra[\"isOss\"] = true */\n")
		val explicitFalse = moduleDir("explicit-false", "plugins { id(\"java\") }\nextra[\"isOss\"] = false\n")
		val realOss = moduleDir("real-oss", "plugins { id(\"java\") }\nextra[\"isOss\"] = true\n").apply {
			File(this, ".env").writeText("SECRET=1\n")
			File(this, "prod.secrets.properties").writeText("password=leak\n")
			File(this, ".git").mkdirs(); File(this, ".git/HEAD").writeText("ref: refs/heads/main\n")
			File(this, "src/test/java").mkdirs(); File(this, "src/test/java/SecretTest.java").writeText("class SecretTest {}\n")
			File(this, "build").mkdirs(); File(this, "build/out.txt").writeText("junk\n")
			File(this, ".idea").mkdirs(); File(this, ".idea/workspace.xml").writeText("<xml/>\n")
		}

		fun runExport(name: String, dir: File, out: File) {
			val task = project.task<PublicExportTask>("export_${name}_${out.name}")
			task.module.set(name); task.output.set(out.path); task.rootDir.set(reactor)
			task.reactorModules.from(dir)
			task.export()
		}

		listOf("line-comment" to lineCommented, "block-comment" to blockCommented, "explicit-false" to explicitFalse).forEach { (name, dir) ->
			val out = File(root, "out-$name")
			val err = assertThrows(GradleException::class.java) { runExport(name, dir, out) }
			assertTrue(err.message!!.contains("is not marked isOss=true"), err.message)
			assertFalse(out.exists())
		}

		val cleanOut = File(root, "out-real-oss")
		runExport("real-oss", realOss, cleanOut)
		assertTrue(File(cleanOut, "src/main/java/Api.java").isFile)
		listOf(".env", "prod.secrets.properties", ".git", "src/test", "build", ".idea").forEach { forbidden ->
			assertFalse(File(cleanOut, forbidden).exists(), "Leaked forbidden path: $forbidden")
		}

		/// Re-running into existing directory must fail without clobbering.
		assertThrows(GradleException::class.java) { runExport("real-oss", realOss, cleanOut) }
	}

	@Test
	fun `generateManifest and recordReleaseToManifest produce audit trails, stay idempotent, and survive missing prior manifests`() {
		val reactor = File(root, "audit-reactor").apply { mkdirs() }
		File(reactor, ".gitignore").writeText("build/\n.gradle/\nmanifests/\n")
		File(reactor, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "audit-reactor"
			include(":text")
			dependencyResolutionManagement {
				versionCatalogs {
					create("release") { version("revision", "1.0") }
					create("libs") { version("java", "27") }
				}
			}
			""".trimIndent()
		)
		File(reactor, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(reactor, "gradle").mkdirs()
		File(reactor, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(reactor, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.modules.dir=.
			reactor.ignored.dirs=gradle,build,.gradle,.git,manifests
			reactor.version.tag-based=true
			reactor.publish.record-manifest=true
			""".trimIndent()
		)

		val text = File(reactor, "text").apply { mkdirs() }
		File(text, ".gitignore").writeText("build/\n.gradle/\n")
		File(text, "build.gradle.kts").writeText(
			"""
			plugins {
				id("java")
				id("org.jbax.versioning-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			""".trimIndent()
		)
		val textRepo = text.gitInitAndCommit("initial text", branch = "main")
		textRepo.run("tag", "text_jdk27.1.0.0")

		fun runner(vararg args: String) =
			GradleRunner.create().withProjectDir(reactor).withArguments(*args, "--stacktrace").withPluginClasspath().build()

		/// 1. First release without prior manifest -> Initial release.
		runner(":text:recordReleaseToManifest")
		val versionsFile = File(reactor, "manifests/versions/text.properties")
		assertEquals(listOf("1.0.0=none"), versionsFile.readLines())
		assertTrue(File(reactor, "manifests/changelogs/text-1.0.0.txt").readText().contains("Initial release."))

		/// 2. Re-run is idempotent (no duplicate line).
		runner(":text:recordReleaseToManifest")
		assertEquals(listOf("1.0.0=none"), versionsFile.readLines())

		/// 3. Capture reactor manifest, commit new feature, tag 1.0.1 -> records git log since prior manifest.
		runner("generateManifest")
		val manifestFiles = File(reactor, "manifests").listFiles { f -> f.name.startsWith("manifest-") && f.name.endsWith(".toml") }.orEmpty()
		assertEquals(1, manifestFiles.size)
		val manifestStamp = manifestFiles.single().name.removePrefix("manifest-").removeSuffix(".toml")
		versionsFile.writeText("1.0.0=$manifestStamp\n")

		textRepo.commitFile("feature.txt", "feat\n", "add streaming parser")
		textRepo.run("tag", "text_jdk27.1.0.1")
		runner(":text:recordReleaseToManifest")
		val changelog101 = File(reactor, "manifests/changelogs/text-1.0.1.txt").readText()
		assertTrue(changelog101.contains("add streaming parser"), changelog101)

		/// 4. Catastrophe: prior manifest file was deleted -> degrades gracefully instead of crashing post-publish.
		manifestFiles.single().delete()
		textRepo.commitFile("hotfix.txt", "fix\n", "fix null check")
		textRepo.run("tag", "text_jdk27.1.0.2")
		runner(":text:recordReleaseToManifest")
		val changelog102 = File(reactor, "manifests/changelogs/text-1.0.2.txt").readText()
		assertTrue(changelog102.contains("Previous manifest not found."), changelog102)
	}

	@Test
	fun `shading conventions enforce missing mainClass guard, own-package relocation guard, empty-jar guard, and backport suffixing`() {
		fun setupShadeProject(dir: File, buildExtra: String) {
			dir.mkdirs()
			File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\n")
			File(dir, "gradle").mkdirs()
			File(dir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
			File(dir, "gradle/reactor.properties").writeText("reactor.base.package=org.jbax\nreactor.test.framework=none\n")
			File(dir, "build.gradle.kts").writeText(
				"""
				plugins {
					id("org.jbax.java-conventions")
					id("org.jbax.shading-conventions")
				}
				$buildExtra
				""".trimIndent()
			)
			File(dir, "src/main/java/org/jbax/sample").mkdirs()
			File(dir, "src/main/java/org/jbax/sample/App.java").writeText("package org.jbax.sample;\npublic class App {}\n")
		}

		/// 1. Missing mainClass fails fast before producing broken shaded JAR.
		val missingMain = File(root, "shade-missing-main")
		setupShadeProject(missingMain, "extra[\"shade\"] = true\nextra[\"mainClass\"] = \"org.jbax.sample.DoesNotExist\"\n")
		val missingFail = GradleRunner.create().withProjectDir(missingMain)
			.withArguments("postShadeJar", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(missingFail.output.contains("Shading target class [org.jbax.sample.DoesNotExist] not found"), missingFail.output)

		/// 2. Backport shaded JAR carries -jdk21 suffix to avoid clobbering latest-JDK shaded JAR.
		val backportShade = File(root, "shade-backport")
		setupShadeProject(backportShade, "extra[\"shade\"] = true\nextra[\"mainClass\"] = \"org.jbax.sample.App\"\n")
		val okBackport = GradleRunner.create().withProjectDir(backportShade)
			.withArguments("postShadeJar", "-PtargetJdk=21", "--stacktrace").withPluginClasspath().build()
		assertTrue(okBackport.output.contains("BUILD SUCCESSFUL"))
		assertTrue(File(backportShade, "build/libs/sample-jdk21-shaded.jar").isFile)

		/// 3. shadeEmbed refuses to relocate packages inside reactorBasePackage and refuses empty JARs.
		val ownPkgJar = File(root, "own-pkg.jar").also { jar ->
			JarOutputStream(jar.outputStream()).use { jos ->
				jos.putNextEntry(JarEntry("org/jbax/bad/Evil.class"))
				jos.write(byteArrayOf(0))
				jos.closeEntry()
			}
		}
		val ownPkgProj = File(root, "shade-own-pkg")
		setupShadeProject(ownPkgProj, "dependencies { shadeEmbed(files(\"${ownPkgJar.invariantSeparatorsPath}\")) }\n")
		val ownFail = GradleRunner.create().withProjectDir(ownPkgProj)
			.withArguments("help", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(ownFail.output.contains("refusing to relocate"), ownFail.output)

		val emptyJar = File(root, "empty.jar").also { jar ->
			JarOutputStream(jar.outputStream()).use { jos ->
				jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
				jos.write("Manifest-Version: 1.0\n".toByteArray())
				jos.closeEntry()
			}
		}
		val emptyProj = File(root, "shade-empty")
		setupShadeProject(emptyProj, "dependencies { shadeEmbed(files(\"${emptyJar.invariantSeparatorsPath}\")) }\n")
		val emptyFail = GradleRunner.create().withProjectDir(emptyProj)
			.withArguments("help", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(emptyFail.output.contains("no packages found"), emptyFail.output)
	}

	@Test
	fun `GitHub publish workflow escaping round-trips multiline keys and special passwords and standalone CI layout publishes`() {
		/// 1. Verify exact escape_property + JDK-resolver shell logic from templates/github/publish.yml.
		val ciWork = File(root, "ci-shell").apply { mkdirs() }
		val runnerTemp = File(root, "runner-temp").apply { mkdirs() }
		val parentStub = File(ciWork, "parent").apply { mkdirs() }
		File(parentStub, "gradle").mkdirs()
		File(parentStub, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(parentStub, "gradle/reactor.common.properties").writeText("reactor.target.jdk=25\n")
		File(parentStub, "gradle/reactor.properties").writeText("reactor.target.jdk=26\n")

		val d = "$"
		val awkCheck = ProcessBuilder(
			"bash", "-c",
			"""
			JAVA_VER="${d}(awk -F= '/^[[:space:]]*reactor\.target\.jdk[[:space:]]*=/{gsub(/[[:space:]]/,"",${d}2); print ${d}2; exit}' parent/gradle/reactor.properties parent/gradle/reactor.common.properties 2>/dev/null || true)"
			if [ -z "${d}JAVA_VER" ]; then
				JAVA_VER="${d}(awk -F'"' '/^[[:space:]]*java[[:space:]]*=/{print ${d}2; exit}' parent/gradle/libs.versions.toml)"
			fi
			printf '%s' "${d}JAVA_VER"
			""".trimIndent()
		).directory(ciWork).redirectErrorStream(true).start()
		val resolvedJdk = awkCheck.inputStream.bufferedReader().readText().trim()
		assertEquals(0, awkCheck.waitFor())
		assertEquals("26", resolvedJdk)

		val armoredKey = "-----BEGIN PGP PRIVATE KEY BLOCK-----\nLine1\\with\\slash\n=eq:colon#hash\n-----END PGP PRIVATE KEY BLOCK-----"
		val specialPass = "p\\a#s=s:w!d"
		val secretsOut = File(runnerTemp, "reactor-secrets.properties")
		val escapeProc = ProcessBuilder(
			"bash", "-c",
			"""
			escape_property() {
				printf '%s' "${d}1" | awk '{ gsub(/\\/, "\\\\"); if (NR > 1) printf "\\n"; printf "%s", ${d}0 }'
			}
			{
				printf 'signing.key=%s\n' "${d}(escape_property "${d}SIGNING_KEY")"
				printf 'signing.password=%s\n' "${d}(escape_property "${d}SIGNING_PASSWORD")"
			} > "${d}SECRETS_OUT"
			""".trimIndent()
		).apply {
			directory(ciWork)
			environment()["SIGNING_KEY"] = armoredKey
			environment()["SIGNING_PASSWORD"] = specialPass
			environment()["SECRETS_OUT"] = secretsOut.absolutePath
			redirectErrorStream(true)
		}.start()
		val escapeLog = escapeProc.inputStream.bufferedReader().readText()
		assertEquals(0, escapeProc.waitFor(), escapeLog)

		val secretsProj = File(root, "secrets-loader").apply { mkdirs() }
		File(secretsProj, "gradle").mkdirs()
		File(secretsProj, "gradle/reactor.properties").writeText("reactor.secrets.file=${secretsOut.absolutePath}\n")
		val loaded = ProjectBuilder.builder().withProjectDir(secretsProj).build().getReactorSecrets()
		assertEquals(armoredKey, loaded.required("signing.key"))
		assertEquals(specialPass, loaded.required("signing.password"))

		/// 2. Verify standalone CI checkout layout (module/ + parent/ side-by-side) publishing to WireMock.
		val server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		try {
			server.stubFor(put(urlMatching("/repo/.*")).willReturn(aResponse().withStatus(201)))
			val ciLayout = File(root, "ci-standalone").apply { mkdirs() }
			val ciParent = File(ciLayout, "parent").apply { mkdirs() }
			File(ciParent, "gradle").mkdirs()
			File(ciParent, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
			File(ciParent, "gradle/release.versions.toml").writeText("[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
			File(ciParent, "gradle/reactor.properties").writeText(
				"""
				reactor.group=org.jbax
				reactor.version.tag-based=true
				reactor.publish.backport.allow-insecure=true
				reactor.publish.require-tag=true
				reactor.test.framework=none
				""".trimIndent()
			)
			val ciModule = File(ciLayout, "module").apply { mkdirs() }
			File(ciModule, ".gitignore").writeText("build/\n.gradle/\n")
			File(ciModule, "gradle").mkdirs()
			File(ciParent, "gradle/reactor.properties").copyTo(File(ciModule, "gradle/reactor.properties"))
			File(ciModule, "settings.gradle.kts").writeText(
				"""
				rootProject.name = "standalone-lib"
				dependencyResolutionManagement {
					versionCatalogs {
						create("libs") { from(files("../parent/gradle/libs.versions.toml")) }
						create("release") { from(files("../parent/gradle/release.versions.toml")) }
					}
				}
				""".trimIndent()
			)
			File(ciModule, "build.gradle.kts").writeText(
				"""
				plugins {
					id("org.jbax.java-conventions")
					id("org.jbax.versioning-conventions")
					id("org.jbax.publishing-conventions")
				}
				extra["isOss"] = true
				""".trimIndent()
			)
			File(ciModule, "src/main/java/org/jbax/standalone").mkdirs()
			File(ciModule, "src/main/java/org/jbax/standalone/Hello.java").writeText(
				"package org.jbax.standalone;\npublic class Hello {}\n"
			)
			ciModule.gitInitAndCommit("standalone 2.1.0").run("tag", "standalone-lib_jdk21.2.1.0")

			val ciSecrets = File(runnerTemp, "ci-backport.properties").apply {
				writeText("reactor.publish.backport.username=ci-bot\nreactor.publish.backport.password=ci-token-123\n")
			}
			val published = GradleRunner.create().withProjectDir(ciModule)
				.withArguments(
					"publishMavenPublicationToBackportRepository",
					"-PtargetJdk=21",
					"-Preactor.publish.backport.url=http://127.0.0.1:${server.port()}/repo",
					"-Preactor.secrets.file=${ciSecrets.absolutePath}",
					"--stacktrace"
				).withPluginClasspath().build()
			assertTrue(published.output.contains("BUILD SUCCESSFUL"))
			val pom = server.allServeEvents.map { it.request }.first { it.url.endsWith(".pom") }
			assertTrue(pom.url.endsWith("standalone-lib-jdk21-2.1.0.pom"), pom.url)
		} finally {
			server.stop()
		}
	}
}
