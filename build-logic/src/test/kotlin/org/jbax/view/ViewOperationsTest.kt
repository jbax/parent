package org.jbax.view

import groovy.json.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.nio.file.*

class ViewOperationsTest {
	@TempDir
	lateinit var root: File

	private fun repo(name: String, parentDir: File = File(root, "reactor")): File {
		val dir = File(parentDir, name).apply { mkdirs() }
		File(dir, "build.gradle.kts").writeText("// $name\n")
		File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
		dir.gitInitAndCommit("init", branch = "main")
		return dir
	}

	private fun parentRepo(reactorProps: String? = null, withWrapper: Boolean = false): Pair<File, String> {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "settings.gradle.kts").writeText("rootProject.name = \"fixture\"\n")
		File(parent, "build.gradle.kts").writeText("// fixture\n")
		if (withWrapper) File(parent, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(parent, "gradle").mkdirs()
		if (reactorProps != null) File(parent, "gradle/reactor.properties").writeText(reactorProps)
		val sha = parent.gitInitAndCommit("parent", branch = "main").run("rev-parse", "HEAD")
		return parent to sha
	}

	private fun fixture(): Triple<ProjectView, File, File> {
		val base = repo("base")
		val text = repo("text")
		GitRepo(text).commitFile("build.gradle.kts", "dependencies { implementation(project(\":base\")) }\n", "depend on base")
		val reactor = File(root, "reactor")
		val views = File(root, "views").apply { mkdirs() }
		val view = File(views, "source").apply { mkdirs() }
		File(view, "settings.gradle.kts").writeText("rootProject.name = \"source\"\n")
		File(view, "build.gradle.kts").writeText("// fixture\n")
		File(view, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(view, "gradle").mkdirs()
		File(view, "build-logic").mkdirs()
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
		File(view, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
		val project = ProjectBuilder.builder().withProjectDir(File(root, "project").apply { mkdirs() }).build()
		return Triple(ProjectView(project, views), base, text)
	}

	private data class ProjectView(val project: Project, val views: File)

	private inline fun <reified T : Task> Project.task(name: String): T =
		tasks.register(name, T::class.java).get()

	private fun clone(pv: ProjectView, slug: String = "clone"): File {
		val task = pv.project.task<ViewCloneTask>("viewClone-$slug")
		task.sourceView.set(File(pv.views, "source").path)
		task.slug.set(slug)
		task.viewsRoot.set(pv.views.path)
		task.cloneView()
		return File(pv.views, slug)
	}

	@Test
	fun `clone creates worktrees and destroy removes them`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		assertTrue(File(clone, ".view.json").isFile)
		assertEquals("worktree", manifest(clone)["kind"])
		assertTrue(File(clone, "modules/text/build.gradle.kts").isFile)
		val destroy = pv.project.task<ViewDestroyTask>("viewDestroy")
		destroy.view.set(clone.path)
		destroy.viewsRoot.set(pv.views.path)
		destroy.destroy()
		assertFalse(clone.exists())
		assertFalse(GitRepo(text).run("worktree", "list").contains("view/"))
	}

	@Test
	fun `clone supports explicit plain branch names`() {
		val (pv, base, text) = fixture()
		val task = pv.project.task<ViewCloneTask>("viewClone-oss")
		task.sourceView.set(File(pv.views, "source").path)
		task.slug.set("wave1-oss")
		task.branch.set("oss")
		task.viewsRoot.set(pv.views.path)
		task.cloneView()
		val clone = File(pv.views, "wave1-oss")
		assertEquals("oss", manifest(clone)["branch"])
		assertEquals("oss", GitRepo(File(clone, "modules/base")).branch())
		assertEquals("oss", GitRepo(File(clone, "modules/text")).branch())
		assertEquals("oss", readPropertiesFile(File(clone, ReactorConfig.FILE_VIEW_PROPS))[ReactorConfig.KEY_VIEW_BRANCH])
		ViewSupport.validateWorktreeTree(clone, ViewManifest.read(clone))
		val bad = pv.project.task<ViewCloneTask>("viewClone-bad-branch")
		bad.sourceView.set(File(pv.views, "source").path)
		bad.slug.set("bad-oss")
		bad.branch.set("bad..branch")
		bad.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { bad.cloneView() }
		assertTrue(GitRepo(base).branchExists("oss"))
		assertTrue(GitRepo(text).branchExists("oss"))
	}

	@Test
	fun `clone attaches pre-existing explicit branch and creates it for new participants`() {
		val (pv, base, text) = fixture()
		val baseGit = GitRepo(base)
		baseGit.run("checkout", "-b", "oss")
		baseGit.commitFile("oss-marker.txt", "wave1\n", "wave1 oss commit")
		val ossSha = baseGit.requireHeadSha()
		baseGit.run("checkout", "main")
		assertFalse(GitRepo(text).branchExists("oss"))

		val task = pv.project.task<ViewCloneTask>("viewClone-reuse-oss")
		task.sourceView.set(File(pv.views, "source").path)
		task.slug.set("wave2-oss")
		task.branch.set("oss")
		task.viewsRoot.set(pv.views.path)
		task.cloneView()

		val clone = File(pv.views, "wave2-oss")
		assertEquals("oss", GitRepo(File(clone, "modules/base")).branch())
		assertEquals(ossSha, GitRepo(File(clone, "modules/base")).requireHeadSha())
		assertTrue(File(clone, "modules/base/oss-marker.txt").isFile)
		assertEquals("oss", GitRepo(File(clone, "modules/text")).branch())
		ViewSupport.validateWorktreeTree(clone, ViewManifest.read(clone))
	}

	@Test
	fun `clone shares one build-logic between the root build and nested build scaffolds`() {
		val base = repo("base")
		val nested = repo("reports")
		GitRepo(nested).commitFile(
			"settings.gradle.kts",
			"rootProject.name = \"reports\"\ninclude(\":reports-api\")\n",
			"nested build"
		)
		File(nested, "reports-api").mkdirs()
		File(nested, "reports-api/build.gradle.kts").writeText("// api\n")
		GitRepo(nested).commitAll("nested subproject")

		val views = File(root, "views").apply { mkdirs() }
		val view = File(views, "source").apply { mkdirs() }
		File(view, "settings.gradle.kts").writeText(
			"pluginManagement { includeBuild(\"build-logic\") }\nrootProject.name = \"source\"\n"
		)
		File(view, "build.gradle.kts").writeText("// fixture\n")
		File(view, "gradlew").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
		File(view, "gradle").mkdirs()
		File(view, "build-logic").mkdirs()
		File(view, "build-logic/settings.gradle.kts").writeText("rootProject.name = \"build-logic\"\n")
		val reactor = File(root, "reactor")
		val manifest = linkedMapOf<String, Any?>(
			"schema" to 1, "kind" to "shared", "view" to "source", "targets" to listOf("reports"),
			"mode" to "dependencies", "modulesDir" to reactor.path,
			"modules" to listOf("base", "reports"), "order" to listOf("base", "reports"), "cycles" to emptyList<Any>(),
			"planHash" to "sha256:" + "b".repeat(64),
			"createdAt" to "2026-01-01T00:00:00Z",
			"participants" to listOf(
				mapOf("name" to "base", "kind" to "module", "repo" to base.path, "git" to true),
				mapOf("name" to "reports", "kind" to "nested-build", "repo" to nested.path, "git" to true)
			)
		)
		File(view, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
		val pv = ProjectView(ProjectBuilder.builder().withProjectDir(File(root, "project").apply { mkdirs() }).build(), views)

		val clone = clone(pv, "nested-clone")
		assertTrue(File(clone, "modules/reports/settings.gradle.kts").isFile)
		assertEquals(File(clone, "parent-scaffold").canonicalFile, File(clone, "modules/parent").canonicalFile)

		val cloneBuildLogic = File(clone, "build-logic")
		val scaffoldBuildLogic = File(clone, "parent-scaffold/build-logic")
		assertTrue(scaffoldBuildLogic.isDirectory)
		assertEquals(cloneBuildLogic.canonicalFile, scaffoldBuildLogic.canonicalFile)
		assertTrue(
			File(clone, "settings.gradle.kts").readText().contains("includeBuild(\"modules/parent/build-logic\")"),
			"the clone must include the scaffold build-logic so nested builds and the root share one included build"
		)

		val rename = pv.project.task<ViewRenameTask>("viewRename")
		rename.view.set(clone.path)
		rename.newSlug.set("renamed-clone")
		rename.viewsRoot.set(pv.views.path)
		rename.renameView()
		val renamed = File(pv.views, "renamed-clone")
		assertTrue(
			Files.isSymbolicLink(File(renamed, "parent-scaffold/build-logic").toPath()),
			"renaming a clone must keep the scaffold build-logic link instead of an empty folder"
		)
		assertTrue(File(renamed, "parent-scaffold/build-logic/settings.gradle.kts").isFile)
	}

	@Test
	fun `scaffold build-logic is detected when the platform copies instead of linking`() {
		val target = File(root, "copied-clone").apply { mkdirs() }
		File(target, "settings.gradle.kts").writeText("pluginManagement { includeBuild(\"build-logic\") }\n")
		File(target, "build-logic").mkdirs()
		File(target, "build-logic/settings.gradle.kts").writeText("rootProject.name = \"build-logic\"\n")
		File(target, "modules/parent/build-logic").mkdirs()
		File(target, "modules/parent/build-logic/settings.gradle.kts").writeText("rootProject.name = \"build-logic\"\n")

		ViewSupport.pointViewAtScaffoldBuildLogic(target, "parent")

		assertTrue(
			File(target, "settings.gradle.kts").readText().contains("includeBuild(\"modules/parent/build-logic\")"),
			"a copied scaffold must be detected without a symbolic link"
		)
	}

	@Test
	fun `copyTree recreates symbolic links instead of empty folders`() {
		val source = File(root, "copy-source").apply { mkdirs() }
		File(source, "real/keep.txt").apply { parentFile.mkdirs(); writeText("keep\n") }
		Files.createSymbolicLink(File(source, "link").toPath(), File("real").toPath())

		val target = File(root, "copy-target")
		ViewSupport.copyTree(source, target)

		assertTrue(Files.isSymbolicLink(File(target, "link").toPath()))
		assertTrue(File(target, "link/keep.txt").isFile)
	}

	@Test
	fun `sync rebases worktrees onto reactor base`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(text).commitFile("base-change.txt", "base\n", "base change")
		val sync = pv.project.task<ViewSyncTask>("viewSync")
		sync.view.set(clone.path)
		sync.viewsRoot.set(pv.views.path)
		sync.sync()
		assertTrue(File(clone, "modules/text/base-change.txt").isFile)
	}

	@Test
	fun `merge dry-run does not mutate and real merge lands changes`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("clone-change.txt", "clone\n", "clone change")
		val merge = pv.project.task<ViewMergeTask>("viewMerge")
		merge.view.set(clone.path)
		merge.viewsRoot.set(pv.views.path)
		merge.dryRun.set(true)
		merge.mergeView()
		assertFalse(File(text, "clone-change.txt").exists())
		val real = pv.project.task<ViewMergeTask>("viewMergeReal")
		real.view.set(clone.path)
		real.viewsRoot.set(pv.views.path)
		real.keep.set(true)
		real.mergeView()
		assertTrue(File(text, "clone-change.txt").isFile)
	}

	@Test
	fun `rename moves worktrees and branch`() {
		val (pv, _, _) = fixture()
		val clone = clone(pv)
		val stamp = manifest(clone)["timestamp"]
		val rename = pv.project.task<ViewRenameTask>("viewRename")
		rename.view.set(clone.path)
		rename.newSlug.set("renamed")
		rename.viewsRoot.set(pv.views.path)
		rename.renameView()
		val target = File(pv.views, "renamed")
		assertTrue(File(target, ".view.json").isFile)
		assertEquals("view/$stamp-renamed", manifest(target)["branch"])
		val renamedProps = readPropertiesFile(File(target, ReactorConfig.FILE_VIEW_PROPS))
		assertEquals("$stamp-renamed", renamedProps[ReactorConfig.KEY_VERSION_QUALIFIER])
	}

	@Test
	fun `same-minute clones get distinct slug-qualified version qualifiers and ignore build-logic noise on refresh`() {
		val (pv, _, _) = fixture()
		val cloneA = clone(pv, "lane-a")
		val cloneB = clone(pv, "lane-b")
		val stampA = manifest(cloneA)["timestamp"]
		val stampB = manifest(cloneB)["timestamp"]
		val propsA = readPropertiesFile(File(cloneA, ReactorConfig.FILE_VIEW_PROPS))
		val propsB = readPropertiesFile(File(cloneB, ReactorConfig.FILE_VIEW_PROPS))
		assertEquals("$stampA-lane-a", propsA[ReactorConfig.KEY_VERSION_QUALIFIER])
		assertEquals("$stampB-lane-b", propsB[ReactorConfig.KEY_VERSION_QUALIFIER])
		assertNotEquals(propsA[ReactorConfig.KEY_VERSION_QUALIFIER], propsB[ReactorConfig.KEY_VERSION_QUALIFIER])

		// Noise files inside build-logic must never be copied into views.
		val bl = File(pv.views, "source/build-logic").apply { mkdirs() }
		File(bl, "src/main/kotlin/Keep.kt").apply { parentFile.mkdirs(); writeText("class Keep\n") }
		File(bl, ".kotlin/sessions/cache.bin").apply { parentFile.mkdirs(); writeText("noise") }
		File(bl, ".DS_Store").writeText("mac-noise")
		File(bl, "latest.log").writeText("log-noise")
		val copied = File(root, "copied-build-logic")
		ViewSupport.copyTree(bl, copied)
		assertTrue(File(copied, "src/main/kotlin/Keep.kt").isFile)
		assertFalse(File(copied, ".kotlin").exists())
		assertFalse(File(copied, ".DS_Store").exists())
		assertFalse(File(copied, "latest.log").exists())
	}

	@Test
	fun `from tag creates a detached release view without a refresh hook`() {
		val (parent, parentSha) = parentRepo(withWrapper = true)
		val base = repo("base", root)
		val text = repo("text", root)
		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "1.0.0"
			jdk = 27
			tag = "text_jdk27.1.0.0"
			parent = "$parentSha"

			[dependencies]
			# note: not = a dependency
			base = "base_jdk27.1.0.0"
			""".trimIndent(),
			"manifest"
		)
		GitRepo(text).run("tag", "text_jdk27.1.0.0")
		GitRepo(base).run("tag", "base_jdk27.1.0.0")
		val views = File(root, "views").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewFromTagTask>("viewFromTag")
		task.tag.set("text_jdk27.1.0.0")
		task.slug.set("release")
		task.viewsRoot.set(views.path)
		task.createFromTag()
		val view = File(views, "release")
		assertTrue(File(view, "modules/text/release-dependencies.toml").isFile)
		assertTrue(File(view, "modules/base/build.gradle.kts").isFile)
		val props = File(view, "gradle.view.properties").readText()
		assertFalse(props.contains("branch="))
		assertTrue(props.contains("reactor.target.jdk=27"))
		assertTrue(props.contains("reactor.version.tag-based=true"))
		assertEquals("release-tag", manifest(view)["kind"])
		val destroy = project.task<ViewDestroyTask>("viewDestroyTag")
		destroy.view.set(view.path)
		destroy.viewsRoot.set(views.path)
		destroy.destroy()
		assertFalse(view.exists())
		val parentWorktrees = GitRepo(parent).run("worktree", "list", "--porcelain")
		assertFalse(parentWorktrees.contains("parent-scaffold"))
		assertFalse(parentWorktrees.contains("prunable"))
	}

	@Test
	fun `dump-over leaves clone changes uncommitted in reactor`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("dump.txt", "dump\n", "dump change")
		val merge = pv.project.task<ViewMergeTask>("viewDump")
		merge.view.set(clone.path)
		merge.viewsRoot.set(pv.views.path)
		merge.dumpOver.set(true)
		merge.mergeView()
		assertTrue(File(text, "dump.txt").isFile)
		assertTrue(GitRepo(text).run("status", "--porcelain").contains("dump.txt"))
	}

	@Test
	fun `destroy refuses dirty clone unless forced`() {
		val (pv, _, _) = fixture()
		val clone = clone(pv)
		File(clone, "modules/text/dirty.txt").writeText("dirty\n")
		val destroy = pv.project.task<ViewDestroyTask>("viewDestroyDirty")
		destroy.view.set(clone.path)
		destroy.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { destroy.destroy() }
		assertTrue(File(clone, "modules/text/dirty.txt").isFile)
		assertTrue(File(clone, "modules/base").isDirectory, "clean participant was partially destroyed: ${File(clone, "modules").list()?.joinToString()}")
		destroy.force.set(true)
		destroy.destroy()
		assertFalse(clone.exists())
	}

	@Test
	fun `merge refuses dirty clone worktree`() {
		val (pv, _, _) = fixture()
		val clone = clone(pv)
		File(clone, "modules/text/dirty-merge.txt").writeText("dirty\n")
		val merge = pv.project.task<ViewMergeTask>("viewMergeDirty")
		merge.view.set(clone.path)
		merge.viewsRoot.set(pv.views.path)
		merge.keep.set(true)
		assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(File(clone, "modules/text/dirty-merge.txt").isFile)
	}

	@Test
	fun `dump-over copies uncommitted-only changes`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		File(clone, "modules/text/uncommitted.txt").writeText("uncommitted\n")
		val dump = pv.project.task<ViewMergeTask>("viewDumpUncommitted")
		dump.view.set(clone.path)
		dump.viewsRoot.set(pv.views.path)
		dump.dumpOver.set(true)
		dump.mergeView()
		assertTrue(File(text, "uncommitted.txt").isFile)
	}

	@Test
	fun `from tag rejects path traversal slug`() {
		val (parent, _) = parentRepo()
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewFromTagTask>("viewFromTagBad")
		task.tag.set("text_jdk27.1.0.0-acme.1"); task.slug.set("../escape"); task.viewsRoot.set(File(root, "views").path)
		assertThrows(GradleException::class.java) { task.createFromTag() }
	}

	@Test
	fun `destroy refuses unmerged clone commits`() {
		val (pv, _, _) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("unmerged.txt", "unmerged\n", "unmerged")
		val destroy = pv.project.task<ViewDestroyTask>("viewDestroyUnmerged")
		destroy.view.set(clone.path)
		destroy.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { destroy.destroy() }
		assertTrue(File(clone, "modules/text/unmerged.txt").isFile)
	}

	@Test
	fun `nested lock acquisition fails as GradleException`() {
		val lockRoot = File(root, "lock-root/locks").apply { mkdirs() }
		val error = assertThrows(GradleException::class.java) {
			ViewSupport.withLock(lockRoot) {
				ViewSupport.withLock(lockRoot) { }
			}
		}
		assertTrue(error.message!!.contains("Another reactor view operation"))
	}

	@Test
	fun `merge conflict launches diff from reactor and aborts cleanly`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("conflict.txt", "clone\n", "clone side")
		GitRepo(text).commitFile("conflict.txt", "base\n", "base side")
		val seen = mutableListOf<Pair<String, String>>()
		val oldLauncher = ExternalDiff.launcher
		ExternalDiff.launcher = { left, right, _ ->
			seen += left.readText() to right.readText()
			true
		}
		try {
			val merge = pv.project.task<ViewMergeTask>("viewMergeConflict")
			merge.view.set(clone.path)
			merge.viewsRoot.set(pv.views.path)
			merge.keep.set(true)
			merge.diffTool.set(true)
			assertThrows(GradleException::class.java) { merge.mergeView() }
		} finally {
			ExternalDiff.launcher = oldLauncher
		}
		assertTrue(seen.isNotEmpty())
		assertTrue(seen.any { it.first.contains("base") || it.second.contains("clone") })
		assertEquals("", GitRepo(text).run("status", "--porcelain"))
	}

	@Test
	fun `clone failure rolls back earlier worktrees and branch`() {
		val (pv, base, text) = fixture()
		assertTrue(File(text, ".git").renameTo(File(text, ".git-hidden")))
		val task = pv.project.task<ViewCloneTask>("viewCloneFail")
		task.sourceView.set(File(pv.views, "source").path)
		task.slug.set("failed")
		task.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { task.cloneView() }
		assertFalse(GitRepo(base).run("worktree", "list").contains("view/"))
		assertFalse(File(pv.views, "failed").exists())
	}

	@Test
	fun `rename refuses an existing target branch before moving anything`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		val stamp = manifest(clone)["timestamp"]
		GitRepo(text).run("branch", "view/$stamp-conflict")
		val rename = pv.project.task<ViewRenameTask>("viewRenameConflict")
		rename.view.set(clone.path)
		rename.newSlug.set("conflict")
		rename.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { rename.renameView() }
		assertTrue(File(clone, "modules/text").isDirectory)
		assertFalse(File(pv.views, "conflict").exists())
	}

	@Test
	fun `cross-process lock contention is a GradleException`() {
		val lockRoot = File(root, "cross-lock").apply { mkdirs() }
		val lock = File(lockRoot, ".reactor-merge.lock")
		val holderSource = File(lockRoot, "LockHolder.java").apply {
			writeText(
				"""
				import java.io.*;
				import java.nio.channels.*;
				public class LockHolder {
					public static void main(String[] args) throws Exception {
						try (RandomAccessFile raf = new RandomAccessFile(args[0], "rw");
							FileLock fl = raf.getChannel().lock()) {
							System.out.println("LOCKED");
							System.out.flush();
							Thread.sleep(30000L);
						}
					}
				}
				""".trimIndent() + "\n"
			)
		}
		val javaBin = File(System.getProperty("java.home"), if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "bin/java.exe" else "bin/java")
		val process = ProcessBuilder(javaBin.absolutePath, holderSource.absolutePath, lock.absolutePath)
			.redirectErrorStream(true)
			.start()
		try {
			val ready = process.inputStream.bufferedReader().readLine()
			assertEquals("LOCKED", ready)
			val error = assertThrows(GradleException::class.java) {
				ViewSupport.withLock(lockRoot, ".reactor-merge.lock") { }
			}
			assertTrue(error.message!!.contains("Another reactor view operation"))
		} finally {
			process.destroyForcibly()
		}
	}

	@Test
	fun `isNestedBuild ignores multi-line pluginManagement includeBuild and comments`() {
		val flat = File(root, "flat-mod").apply { mkdirs() }
		File(flat, "settings.gradle.kts").writeText(
			"""
			pluginManagement {
				includeBuild("../parent/build-logic")
			}
			// include(":commented")
			/*
			include(":block-commented")
			*/
			rootProject.name = "flat-mod"
			""".trimIndent() + "\n"
		)
		assertFalse(flat.isNestedBuild())

		val nested = File(root, "nested-mod").apply { mkdirs() }
		File(nested, "settings.gradle.kts").writeText(
			"""
			pluginManagement {
				includeBuild("../parent/build-logic")
			}
			include(":sub-a")
			""".trimIndent() + "\n"
		)
		assertTrue(nested.isNestedBuild())
	}

	@Test
	fun `availableTags honors custom tag format such as v-prefixed semver`() {
		val reactor = File(root, "tags-reactor").apply { mkdirs() }
		val mod = repo("alpha", reactor)
		GitRepo(mod).run("tag", "v1.2.3")
		GitRepo(mod).run("tag", "not-a-release")
		val tags = ViewSupport.availableTags(reactor, modules = setOf("alpha"), tagFormat = "v{version}")
		assertEquals(listOf("v1.2.3"), tags)
	}

	@Test
	fun `viewStatus emits json with live participant state`() {
		val (pv, _, _) = fixture()
		val clone = clone(pv)
		File(clone, "modules/text/status-dirty.txt").writeText("dirty\n")
		val status = pv.project.task<ViewStatusTask>("viewStatus")
		status.view.set(clone.path)
		status.viewsRoot.set(pv.views.path)
		status.json.set(true)
		val out = captureStdout { status.status() }
		assertTrue(out.contains("\"participants\""))
		assertTrue(out.contains("\"dirty\": true"))
	}

	@Test
	fun `clone includes private test participants under tests`() {
		val (pv, _, _) = fixture()
		val testsRepo = File(root, "reactor/text-tests").apply { mkdirs() }
		File(testsRepo, "src/test/java").mkdirs()
		File(testsRepo, "src/test/java/PrivateTest.java").writeText("public class PrivateTest {}\n")
		testsRepo.gitInitAndCommit("tests", branch = "main")
		val sourceManifest = File(pv.views, "source/.view.json")
		@Suppress("UNCHECKED_CAST")
		val manifest = JsonSlurper().parse(sourceManifest) as MutableMap<String, Any?>
		@Suppress("UNCHECKED_CAST")
		val participants = manifest["participants"] as MutableList<Any?>
		participants += mapOf("name" to "text-tests", "kind" to "private-tests", "repo" to testsRepo.path, "git" to true, "module" to "text")
		sourceManifest.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
		val clone = clone(pv)
		assertTrue(File(clone, "tests/text-tests/src/test/java/PrivateTest.java").isFile)
		assertTrue(File(clone, "gradle.view.properties").readText().contains("reactor.test.private.root=tests"))
		val rename = pv.project.task<ViewRenameTask>("viewRenamePrivate")
		rename.view.set(clone.path); rename.newSlug.set("private-renamed"); rename.viewsRoot.set(pv.views.path)
		rename.renameView()
		val renamed = File(pv.views, "private-renamed")
		assertTrue(File(renamed, "tests/text-tests/src/test/java/PrivateTest.java").isFile)
		assertTrue(File(renamed, "gradle.view.properties").readText().contains("reactor.test.private.root=tests"))
	}

	@Test
	fun `from tag clones a missing dependency from scm`() {
		val (parent, parentSha) = parentRepo(reactorProps = "reactor.scm.url=file://${root.absolutePath}\n")
		val base = repo("base", root)
		GitRepo(base).run("tag", "base_jdk27.1.0.0")
		val bare = File(root, "base.git")
		GitRepo(root).run("clone", "--bare", base.path, bare.path)
		base.deleteRecursively()
		val text = repo("text", root)
		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "1.0.0"
			jdk = 27
			tag = "text_jdk27.1.0.0"
			parent = "$parentSha"

			[dependencies]
			base = "base_jdk27.1.0.0"
			""".trimIndent(),
			"manifest"
		)
		GitRepo(text).run("tag", "text_jdk27.1.0.0")
		val views = File(root, "views").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewFromTagTask>("viewFromTagRemote")
		task.tag.set("text_jdk27.1.0.0"); task.slug.set("remote"); task.viewsRoot.set(views.path)
		task.createFromTag()
		assertTrue(File(views, "remote/modules/base/build.gradle.kts").isFile)
	}

	@Test
	fun `from tag missing dependency tag rolls back parent worktree`() {
		val (parent, sha) = parentRepo()
		repo("base", root)
		val text = repo("text", root)
		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "1.0.0"
			jdk = 27
			tag = "text_jdk27.1.0.0"
			parent = "$sha"

			[dependencies]
			base = "base_jdk27.1.0.0"
			""".trimIndent(),
			"manifest"
		)
		GitRepo(text).run("tag", "text_jdk27.1.0.0")
		val views = File(root, "views").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewFromTagTask>("viewFromTagMissing")
		task.tag.set("text_jdk27.1.0.0"); task.slug.set("missing"); task.viewsRoot.set(views.path)
		assertThrows(GradleException::class.java) { task.createFromTag() }
		assertFalse(File(views, "missing").exists())
		assertFalse(GitRepo(parent).run("worktree", "list", "--porcelain").contains("parent-scaffold"))
	}

	@Test
	fun `clone re-plans instead of trusting stale source module list`() {
		val (pv, _, _) = fixture()
		val file = File(pv.views, "source/.view.json")
		@Suppress("UNCHECKED_CAST")
		val manifest = JsonSlurper().parse(file) as MutableMap<String, Any?>
		manifest["modules"] = listOf("base")
		@Suppress("UNCHECKED_CAST")
		val participants = (manifest["participants"] as MutableList<Any?>).filterIsInstance<Map<String, Any?>>()
			.filter { it["name"] == "base" }.toMutableList()
		manifest["participants"] = participants
		file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
		val clone = clone(pv)
		assertTrue(File(clone, "modules/text/build.gradle.kts").isFile)
	}

	@Test
	fun `viewStatus reads shared plain view participants from repo fallback`() {
		val (pv, _, _) = fixture()
		val status = pv.project.task<ViewStatusTask>("viewStatusShared")
		status.view.set(File(pv.views, "source").path)
		status.viewsRoot.set(pv.views.path)
		status.json.set(true)
		val out = captureStdout { status.status() }
		assertTrue(out.contains("\"name\": \"base\""))
		assertFalse(out.contains("\"branch\": \"?\""))
	}

	@Test
	fun `sync and merge detect an in-progress worktree rebase`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("conflict.txt", "clone\n", "clone side")
		GitRepo(text).commitFile("conflict.txt", "base\n", "base side")
		val sync = pv.project.task<ViewSyncTask>("viewSyncConflict")
		sync.view.set(clone.path); sync.viewsRoot.set(pv.views.path)
		val first = assertThrows(GradleException::class.java) { sync.sync() }
		assertTrue(first.message!!.contains("Conflict in text"))
		val again = pv.project.task<ViewSyncTask>("viewSyncAgain")
		again.view.set(clone.path); again.viewsRoot.set(pv.views.path)
		val second = assertThrows(GradleException::class.java) { again.sync() }
		assertTrue(second.message!!.contains("in-progress Git operation"))
		val merge = pv.project.task<ViewMergeTask>("viewMergeInProgress")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(true)
		val third = assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(third.message!!.contains("in-progress Git operation"))
	}

	@Test
	fun `sync dirty participant aborts before rebasing earlier participants`() {
		val (pv, base, _) = fixture()
		val clone = clone(pv)
		GitRepo(base).commitFile("sync-upstream.txt", "upstream\n", "upstream")
		File(clone, "modules/text/dirty-sync.txt").writeText("dirty\n")
		val baseWorktree = File(clone, "modules/base")
		val before = GitRepo(baseWorktree).run("rev-parse", "HEAD")
		val sync = pv.project.task<ViewSyncTask>("viewSyncDirty")
		sync.view.set(clone.path); sync.viewsRoot.set(pv.views.path)
		val error = assertThrows(GradleException::class.java) { sync.sync() }
		assertTrue(error.message!!.contains("Dirty worktree"))
		assertEquals(before, GitRepo(baseWorktree).run("rev-parse", "HEAD"))
		assertFalse(File(baseWorktree, "sync-upstream.txt").exists())
	}

	@Test
	fun `clone from detached head refuses destroy of unmerged commits`() {
		val (pv, _, text) = fixture()
		GitRepo(text).run("checkout", "--detach", "HEAD")
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("detached-change.txt", "change\n", "detached change")
		val destroy = pv.project.task<ViewDestroyTask>("viewDestroyDetached")
		destroy.view.set(clone.path); destroy.viewsRoot.set(pv.views.path)
		val error = assertThrows(GradleException::class.java) { destroy.destroy() }
		assertTrue(error.message!!.contains("unmerged=true"))
	}

	@Test
	fun `dump-over handles deleted and renamed files`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		val cloneRepo = GitRepo(File(clone, "modules/text"))
		cloneRepo.run("rm", "settings.gradle.kts")
		cloneRepo.run("mv", "build.gradle.kts", "renamed.gradle.kts")
		cloneRepo.run("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-qm", "delete/rename")
		val dump = pv.project.task<ViewMergeTask>("viewDumpRename")
		dump.view.set(clone.path); dump.viewsRoot.set(pv.views.path); dump.dumpOver.set(true)
		dump.mergeView()
		assertFalse(File(text, "settings.gradle.kts").exists())
		assertTrue(File(text, "renamed.gradle.kts").isFile)
	}

	@Test
	fun `merge partial conflict can be resolved and rerun`() {
		val (pv, base, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/base")).commitFile("base-merged.txt", "base\n", "base change")
		GitRepo(File(clone, "modules/text")).commitFile("conflict.txt", "clone\n", "text change")
		GitRepo(text).commitFile("conflict.txt", "base\n", "text base")
		val merge = pv.project.task<ViewMergeTask>("viewMergePartial")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(true)
		val first = assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(first.message!!.contains("Conflict in text"))
		assertFalse(File(base, "base-merged.txt").exists(), "Atomic merge must not leave base half-merged when text conflicts")
		assertEquals("", GitRepo(text).run("status", "--porcelain"))
		val syncWorktree = File(clone, "modules/text")
		val syncRepo = GitRepo(syncWorktree)
		syncRepo.runOrNull("merge", "main")
		syncRepo.commitFile("conflict.txt", "resolved\n", "resolve")
		val rerun = pv.project.task<ViewMergeTask>("viewMergeRerun")
		rerun.view.set(clone.path); rerun.viewsRoot.set(pv.views.path); rerun.keep.set(true)
		rerun.mergeView()
		assertTrue(File(base, "base-merged.txt").isFile)
		assertTrue(File(text, "conflict.txt").readText().contains("resolved"))
	}

	@Test
	fun `merge verify rejects a clone behind reactor base`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("behind.txt", "clone\n", "clone")
		GitRepo(text).commitFile("newer-base.txt", "base\n", "base newer")
		val merge = pv.project.task<ViewMergeTask>("viewMergeBehind")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(true); merge.verify.set(true)
		val error = assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(error.message!!.contains("behind"))
		assertFalse(File(text, "behind.txt").exists())
	}

	@Test
	fun `merge push updates local bare origin`() {
		val (pv, _, text) = fixture()
		val bare = File(root, "text.git")
		GitRepo(root).run("clone", "--bare", text.path, bare.path)
		GitRepo(text).run("remote", "add", "origin", bare.path)
		GitRepo(text).run("push", "-q", "-u", "origin", "main")
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("pushed.txt", "pushed\n", "push me")
		val merge = pv.project.task<ViewMergeTask>("viewMergePush")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(true); merge.push.set(true)
		merge.mergeView()
		assertTrue(GitRepo(bare).run("log", "--oneline", "main").contains("merge view"))
	}

	@Test
	fun `sync merge mode integrates base changes`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(text).commitFile("merge-mode.txt", "base\n", "base merge")
		val sync = pv.project.task<ViewSyncTask>("viewSyncMergeMode")
		sync.view.set(clone.path); sync.viewsRoot.set(pv.views.path); sync.merge.set(true)
		sync.sync()
		assertTrue(File(clone, "modules/text/merge-mode.txt").isFile)
	}

	@Test
	fun `dump-over validates all changed repos before mutating any`() {
		val (pv, base, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/base")).commitFile("dumped.txt", "base\n", "base dump")
		GitRepo(File(clone, "modules/text")).commitFile("dumped.txt", "text\n", "text dump")
		File(text, "dirty-reactor.txt").writeText("dirty\n")
		val dump = pv.project.task<ViewMergeTask>("viewDumpAtomic")
		dump.view.set(clone.path); dump.viewsRoot.set(pv.views.path); dump.dumpOver.set(true)
		assertThrows(GradleException::class.java) { dump.mergeView() }
		assertFalse(File(base, "dumped.txt").exists())
	}

	@Test
	fun `clone rejects dot-dot slug`() {
		val (pv, _, _) = fixture()
		val task = pv.project.task<ViewCloneTask>("viewCloneBadSlug")
		task.sourceView.set(File(pv.views, "source").path); task.slug.set(".."); task.viewsRoot.set(pv.views.path)
		assertThrows(GradleException::class.java) { task.cloneView() }
	}

	@Test
	fun `destroy tolerates manually deleted branch`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		val branch = manifest(clone)["branch"].toString()
		GitRepo(text).run("worktree", "remove", "--force", File(clone, "modules/text").path)
		GitRepo(text).run("branch", "-D", branch)
		val destroy = pv.project.task<ViewDestroyTask>("viewDestroyMissingBranch")
		destroy.view.set(clone.path); destroy.viewsRoot.set(pv.views.path)
		destroy.destroy()
		assertFalse(clone.exists())
	}

	@Test
	fun `merge verify failure does not merge and keeps clone`() {
		val (pv, _, text) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("verify-change.txt", "change\n", "verify change")
		File(clone, "gradlew").apply { writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }
		val merge = pv.project.task<ViewMergeTask>("viewMergeVerifyFail")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(true); merge.verify.set(true)
		assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(clone.isDirectory)
		assertFalse(File(text, "verify-change.txt").exists())
	}

	@Test
	fun `merge push rejects non-fast-forward without destroying clone`() {
		val (pv, _, text) = fixture()
		val bare = File(root, "text-nff.git")
		GitRepo(root).run("clone", "--bare", text.path, bare.path)
		GitRepo(text).run("remote", "add", "origin", bare.path)
		GitRepo(text).run("push", "-q", "-u", "origin", "main")
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("nff.txt", "clone\n", "clone nff")
		val writer = File(root, "remote-writer")
		GitRepo(root).run("clone", bare.path, writer.path)
		GitRepo(writer).commitFile("remote-ahead.txt", "remote\n", "remote ahead")
		GitRepo(writer).run("push", "-q", "origin", "main")
		val merge = pv.project.task<ViewMergeTask>("viewMergeNff")
		merge.view.set(clone.path); merge.viewsRoot.set(pv.views.path); merge.keep.set(false); merge.push.set(true)
		assertThrows(GradleException::class.java) { merge.mergeView() }
		assertTrue(clone.isDirectory)
	}

	@Test
	fun `sync fetch rebases from local bare origin`() {
		val (pv, base, text) = fixture()
		val bare = File(root, "text-fetch.git")
		GitRepo(root).run("clone", "--bare", text.path, bare.path)
		GitRepo(text).run("remote", "add", "origin", bare.path)
		GitRepo(text).run("push", "-q", "-u", "origin", "main")
		val baseBare = File(root, "base-fetch.git")
		GitRepo(base).run("remote", "add", "origin", baseBare.path)
		GitRepo(root).run("clone", "--bare", base.path, baseBare.path)
		GitRepo(base).run("push", "-q", "-u", "origin", "main")
		val clone = clone(pv)
		val writer = File(root, "fetched-writer")
		GitRepo(root).run("clone", bare.path, writer.path)
		GitRepo(writer).commitFile("fetched.txt", "fetched\n", "fetched")
		GitRepo(writer).run("push", "-q", "origin", "main")
		val sync = pv.project.task<ViewSyncTask>("viewSyncFetch")
		sync.view.set(clone.path); sync.viewsRoot.set(pv.views.path); sync.fetch.set(true)
		sync.sync()
		assertTrue(File(clone, "modules/text/fetched.txt").isFile)
	}

	@Test
	fun `dump-over ignores dirty untouched reactor modules`() {
		val (pv, base, _) = fixture()
		val clone = clone(pv)
		GitRepo(File(clone, "modules/text")).commitFile("untouched-dump.txt", "text\n", "text dump")
		File(base, "dirty-untouched.txt").writeText("dirty\n")
		val dump = pv.project.task<ViewMergeTask>("viewDumpUntouchedDirty")
		dump.view.set(clone.path); dump.viewsRoot.set(pv.views.path); dump.dumpOver.set(true)
		dump.mergeView()
		assertTrue(File(File(root, "reactor/text"), "untouched-dump.txt").isFile)
	}

	@Test
	fun `from tag checks out test dependencies with roles and tags even across test cycles`() {
		val (parent, parentSha) = parentRepo()

		val base = repo("base", root)
		GitRepo(base).run("tag", "base_jdk27.1.0.0")

		val helper = repo("helper", root)
		GitRepo(helper).commitFile("build.gradle.kts", "plugins { id(\"java\") }\ndependencies { implementation(project(\":text\")) }\n", "helper")
		val helperSha = GitRepo(helper).run("rev-parse", "HEAD")

		val benchmark = repo("benchmark", root)
		GitRepo(benchmark).commitFile("build.gradle.kts", "plugins { id(\"java\") }\ndependencies { implementation(project(\":text\")); testImplementation(project(\":helper\")) }\n", "bench")
		GitRepo(benchmark).run("tag", "benchmark_jdk27.0.9.0")

		val text = repo("text", root)
		File(text, "build.gradle.kts").writeText("plugins { id(\"java\") }\ndependencies { implementation(project(\":base\")); testImplementation(project(\":benchmark\")) }\n")
		GitRepo(text).commitFile(
			"release-dependencies.toml",
			"""
			[release]
			module = "text"
			version = "1.0.0"
			jdk = 27
			tag = "text_jdk27.1.0.0"
			parent = "$parentSha"

			[dependencies]
			base = "base_jdk27.1.0.0"

			[test-dependencies]
			benchmark = "benchmark_jdk27.0.9.0"
			""".trimIndent(),
			"manifest"
		)
		GitRepo(text).run("tag", "text_jdk27.1.0.0")

		val views = File(root, "views").apply { mkdirs() }
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewFromTagTask>("viewFromTagWithTests")
		task.tag.set("text_jdk27.1.0.0"); task.slug.set("with-tests"); task.viewsRoot.set(views.path)
		task.createFromTag()

		val viewDir = File(views, "with-tests")
		assertTrue(File(viewDir, "modules/base/build.gradle.kts").isFile)
		assertTrue(File(viewDir, "modules/text/build.gradle.kts").isFile)
		assertTrue(File(viewDir, "modules/benchmark/build.gradle.kts").isFile)
		assertTrue(File(viewDir, "modules/helper/build.gradle.kts").isFile)

		val viewManifest = manifest(viewDir)
		@Suppress("UNCHECKED_CAST")
		val participants = (viewManifest["participants"] as List<Map<String, Any?>>).associateBy { it["name"].toString() }
		assertEquals("owner", participants.getValue("text")["role"])
		assertEquals("text_jdk27.1.0.0", participants.getValue("text")["tag"])
		assertEquals("dependency", participants.getValue("base")["role"])
		assertEquals("base_jdk27.1.0.0", participants.getValue("base")["tag"])
		assertEquals("test-dependency", participants.getValue("benchmark")["role"])
		assertEquals("benchmark_jdk27.0.9.0", participants.getValue("benchmark")["tag"])
		assertEquals("test-dependency", participants.getValue("helper")["role"])
		assertEquals(helperSha, participants.getValue("helper")["tag"])

		val destroy = project.task<ViewDestroyTask>("viewDestroyWithTests")
		destroy.view.set(viewDir.path); destroy.viewsRoot.set(views.path)
		destroy.destroy()
		assertFalse(viewDir.exists())
	}

	private fun captureStdout(block: () -> Unit): String {
		val old = System.out
		val buffer = ByteArrayOutputStream()
		System.setOut(PrintStream(buffer))
		try { block() } finally { System.setOut(old) }
		return buffer.toString()
	}

	@Suppress("UNCHECKED_CAST")
	private fun manifest(view: File): Map<String, Any?> =
		JsonSlurper().parse(File(view, ".view.json")) as Map<String, Any?>
}
