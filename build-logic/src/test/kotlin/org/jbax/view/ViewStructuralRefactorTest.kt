package org.jbax.view

import groovy.json.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Lab tests for structural module refactors across reactor views and worktree clones:
/// 1. Splitting a module (`base` -> `base-core`, `base-io`, `base-text`) and retiring `base` inside a clone.
/// 2. Splitting/deleting a module directly in the reactor while open clones exist (clean sync & dirty salvage).
/// 3. Nuking a module entirely (`util-core`) in a clone or directly in the reactor, plus `viewDestroy` resilience.
/// 4. Atomic mid-merge rollback when a split+retire merge conflicts in another participant.
class ViewStructuralRefactorTest {
	@TempDir lateinit var root: File

	private inline fun <reified T : Task> Project.task(name: String): T =
		tasks.register(name, T::class.java).get()

	private data class Lab(
		val reactor: File,
		val parent: File,
		val views: File,
		val sourceView: File,
		val base: File,
		val app: File,
		val utilCore: File
	)

	private fun createModuleRepo(reactor: File, name: String, deps: List<String> = emptyList(), classBody: String = "public class ${name.replace("-", "_")} {}\n"): File {
		val dir = File(reactor, name).apply { mkdirs() }
		File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
		val depBlock = if (deps.isEmpty()) "" else "dependencies {\n" + deps.joinToString("\n") { "\timplementation(project(\":$it\"))" } + "\n}\n"
		File(dir, "build.gradle.kts").writeText("plugins { id(\"java\") }\n$depBlock")
		File(dir, "src/main/java").mkdirs()
		File(dir, "src/main/java/${name.replace("-", "_")}.java").writeText(classBody)
		dir.gitInitAndCommit("$name init", branch = "main")
		return dir
	}

	private fun setupLab(extraModules: List<Pair<String, List<String>>> = emptyList()): Lab {
		val reactor = File(root, "reactor").apply { mkdirs() }
		val base = createModuleRepo(reactor, "base")
		val utilCore = createModuleRepo(reactor, "util-core")
		val app = createModuleRepo(reactor, "app", listOf("base", "util-core"))
		extraModules.forEach { (name, deps) -> createModuleRepo(reactor, name, deps) }

		val views = File(root, "views").apply { mkdirs() }
		val source = File(views, "source").apply { mkdirs() }
		File(source, "gradlew").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
		File(source, "gradle").mkdirs()
		File(source, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(source, "gradle/reactor.properties").writeText("reactor.modules.dir=modules\n")
		File(source, "build-logic").mkdirs()
		File(source, "settings.gradle.kts").writeText("rootProject.name = \"source\"\n")
		File(source, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		val manifest = linkedMapOf<String, Any?>(
			"schema" to 1, "kind" to "shared", "view" to "source", "targets" to listOf("app"),
			"mode" to "dependencies", "modulesDir" to reactor.path,
			"modules" to listOf("app", "base", "util-core"), "order" to listOf("base", "util-core", "app"),
			"cycles" to emptyList<Any>(),
			"planHash" to "sha256:" + "a".repeat(64),
			"createdAt" to "2026-01-01T00:00:00Z",
			"participants" to listOf(
				mapOf("name" to "base", "kind" to "module", "repo" to base.path, "git" to true),
				mapOf("name" to "util-core", "kind" to "module", "repo" to utilCore.path, "git" to true),
				mapOf("name" to "app", "kind" to "module", "repo" to app.path, "git" to true)
			)
		)
		File(source, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))

		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.views.root=${views.absolutePath}\n")
		return Lab(reactor, parent, views, source, base, app, utilCore)
	}

	private fun clone(lab: Lab, slug: String): File {
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val task = project.task<ViewCloneTask>("viewClone_$slug")
		task.sourceView.set(lab.sourceView.path)
		task.slug.set(slug)
		task.viewsRoot.set(lab.views.path)
		task.cloneView()
		return File(lab.views, slug)
	}

	private fun addModule(lab: Lab, cloneDir: File, moduleName: String) {
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val task = project.task<ViewAddModuleTask>("viewAdd_$moduleName")
		task.view.set(cloneDir.path)
		task.module.set(moduleName)
		task.viewsRoot.set(lab.views.path)
		task.addModule()
	}

	private fun retireModule(lab: Lab, cloneDir: File, moduleName: String, force: Boolean = false) {
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val task = project.task<ViewRetireModuleTask>("viewRetire_$moduleName")
		task.view.set(cloneDir.path)
		task.module.set(moduleName)
		task.force.set(force)
		task.viewsRoot.set(lab.views.path)
		task.retireModule()
	}

	private fun mergeView(
		lab: Lab,
		cloneDir: File,
		allowRetire: Boolean = false,
		purgeRetired: Boolean = false,
		autoSync: Boolean = false
	) {
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val task = project.task<ViewMergeTask>("viewMerge_${cloneDir.name}")
		task.view.set(cloneDir.path)
		task.viewsRoot.set(lab.views.path)
		task.allowRetire.set(allowRetire)
		task.purgeRetired.set(purgeRetired)
		task.autoSync.set(autoSync)
		task.mergeView()
	}

	private fun syncView(
		lab: Lab,
		cloneDir: File,
		pruneRemoved: Boolean = false,
		attachNew: Boolean = false,
		force: Boolean = false
	) {
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val task = project.task<ViewSyncTask>("viewSync_${cloneDir.name}")
		task.view.set(cloneDir.path)
		task.viewsRoot.set(lab.views.path)
		task.pruneRemoved.set(pruneRemoved)
		task.attachNew.set(attachNew)
		task.force.set(force)
		task.sync()
	}

	@Test
	fun `splitting base into 3 new modules and retiring base inside a clone merges atomically with dangling-ref protection`() {
		val lab = setupLab(extraModules = listOf("other" to listOf("base")))
		val cloneDir = clone(lab, "split-base")
		val branch = ViewManifest.read(cloneDir).branch

		/// Add 3 split modules inside the clone (one pre-created dir adopted, two fresh).
		val preCreated = File(cloneDir, "modules/base-core").apply { mkdirs() }
		File(preCreated, "settings.gradle.kts").writeText("rootProject.name = \"base-core\"\n")
		File(preCreated, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		File(preCreated, "src/main/java").mkdirs()
		File(preCreated, "src/main/java/BaseCore.java").writeText("public class BaseCore {}\n")
		addModule(lab, cloneDir, "base-core")
		GitRepo(preCreated).commitFile("README.md", "# base-core\n", "init base-core")

		listOf("base-io", "base-text").forEach { name ->
			addModule(lab, cloneDir, name)
			val dir = File(cloneDir, "modules/$name")
			assertEquals(branch, GitRepo(dir).branch())
			File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
			File(dir, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
			GitRepo(dir).commitFile("src/main/java/${name.replace("-", "_")}.java", "public class ${name.replace("-", "_")} {}\n", "init $name")
		}

		/// Rewire app in clone from :base to :base-core, :base-io, :base-text.
		GitRepo(File(cloneDir, "modules/app")).commitFile(
			"build.gradle.kts",
			"plugins { id(\"java\") }\ndependencies {\n\timplementation(project(\":base-core\"))\n\timplementation(project(\":base-io\"))\n\timplementation(project(\":base-text\"))\n\timplementation(project(\":util-core\"))\n}\n",
			"switch app from base to split modules"
		)

		/// Retire base in clone.
		retireModule(lab, cloneDir, "base")
		assertFalse(File(cloneDir, "modules/base").exists())
		val manifestAfterRetire = ViewManifest.read(cloneDir)
		assertEquals(listOf("base"), manifestAfterRetire.retired)
		assertEquals(setOf("base-core", "base-io", "base-text"), manifestAfterRetire.participants.filter { it.isCloneAdded() }.map { it.name }.toSet())

		/// 1. Refuses merge without --allow-retire.
		val noFlagErr = assertThrows(GradleException::class.java) { mergeView(lab, cloneDir, allowRetire = false) }
		assertTrue(noFlagErr.message!!.contains("--allow-retire"), noFlagErr.message)

		/// 2. Refuses merge even WITH --allow-retire while untouched reactor module `other` still references :base!
		val danglingErr = assertThrows(GradleException::class.java) { mergeView(lab, cloneDir, allowRetire = true) }
		assertTrue(danglingErr.message!!.contains(":other -> :base"), danglingErr.message)
		assertTrue(lab.base.isDirectory, "reactor base must not be touched after refused merge")
		assertFalse(File(lab.reactor, "base-core").exists(), "split module must not be promoted after refused merge")

		/// 3. Update `other` in reactor to drop :base, then merge succeeds atomically.
		GitRepo(File(lab.reactor, "other")).commitFile("build.gradle.kts", "plugins { id(\"java\") }\n", "drop base from other")
		mergeView(lab, cloneDir, allowRetire = true)

		/// Verify 3 new standalone Git repos exist on `main` in reactor.
		listOf("base-core", "base-io", "base-text").forEach { name ->
			val promoted = File(lab.reactor, name)
			assertTrue(promoted.isDirectory, "$name should be promoted into reactor")
			val repo = GitRepo(promoted)
			assertTrue(repo.isGitRepo(), "$name should be a Git repo")
			assertEquals("main", repo.branch(), "$name should be on main")
			assertTrue(repo.isClean(), "$name should be clean")
			assertTrue(repo.totalCommits().toInt() >= 1, "$name should preserve commit history")
		}

		/// Verify `app` in reactor got the new dependencies and `base` was archived under `.retired/`.
		val appBuild = File(lab.app, "build.gradle.kts").readText()
		assertTrue(appBuild.contains("project(\":base-core\")"), appBuild)
		assertFalse(appBuild.contains("project(\":base\")"), appBuild)
		assertFalse(lab.base.exists(), "retired base should be moved out of reactor root")
		val archived = File(lab.reactor, ".retired").listFiles()?.filter { it.name.startsWith("base-") }.orEmpty()
		assertEquals(1, archived.size, "retired base should be archived under .retired/")
	}

	@Test
	fun `splitting and deleting base directly in reactor reports topology drift, blocks dirty clones, and syncs clean clones`() {
		val lab = setupLab()
		val cleanClone = clone(lab, "clean-clone")
		val dirtyClone = clone(lab, "dirty-clone")

		/// Give cleanClone an unrelated commit in `app`, and dirtyClone a local commit on `base`!
		GitRepo(File(cleanClone, "modules/app")).commitFile("AppExtra.txt", "clean feature\n", "app feature in clean clone")
		GitRepo(File(dirtyClone, "modules/base")).commitFile("UnmergedWork.java", "public class UnmergedWork {}\n", "unmerged base work")

		/// Directly in the reactor (outside any view): split `base` into 3 modules, update `app`, and delete `base`.
		createModuleRepo(lab.reactor, "base-core")
		createModuleRepo(lab.reactor, "base-io")
		createModuleRepo(lab.reactor, "base-text")
		GitRepo(lab.app).commitFile(
			"build.gradle.kts",
			"plugins { id(\"java\") }\ndependencies {\n\timplementation(project(\":base-core\"))\n\timplementation(project(\":base-io\"))\n\timplementation(project(\":base-text\"))\n\timplementation(project(\":util-core\"))\n}\n",
			"direct reactor split of base"
		)
		lab.base.deleteRecursively()
		assertFalse(lab.base.exists())

		/// Topology inspection detects removedInReactor=[base] and addedInReactor=[base-core, base-io, base-text].
		val topo = ViewSupport.inspectTopology(cleanClone, ViewManifest.read(cleanClone))
		assertEquals(listOf("base"), topo.removedInReactor.map { it.name })
		assertEquals(listOf("base-core", "base-io", "base-text"), topo.addedInReactor.map { it.name })

		/// Direct deletion removes backing .git metadata, so BOTH dirty and clean clones refuse --prune-removed without --force!
		val syncDirtyErr = assertThrows(GradleException::class.java) { syncView(lab, dirtyClone, pruneRemoved = true) }
		assertTrue(syncDirtyErr.message!!.contains("unverifiable"), syncDirtyErr.message)
		assertTrue(syncDirtyErr.message!!.contains("--prune-removed --force"), syncDirtyErr.message)
		val conflictFile = File(dirtyClone, ".view-conflict.json")
		assertTrue(conflictFile.isFile, "conflict report must be written for deleted backing repo")
		assertTrue(File(dirtyClone, "modules/base/UnmergedWork.java").isFile, "working files in orphaned clone must remain intact for manual salvage")

		val mergeDirtyErr = assertThrows(GradleException::class.java) { mergeView(lab, dirtyClone) }
		assertTrue(mergeDirtyErr.message!!.contains("removed externally"), mergeDirtyErr.message)

		/// Clean clone also refuses --prune-removed without --force (cannot verify without .git), then recovers with --prune-removed --force --attach-new!
		assertThrows(GradleException::class.java) { syncView(lab, cleanClone, pruneRemoved = true, attachNew = true, force = false) }
		syncView(lab, cleanClone, pruneRemoved = true, attachNew = true, force = true)
		val updatedManifest = ViewManifest.read(cleanClone)
		assertFalse(File(cleanClone, "modules/base").exists(), "pruned base worktree should be removed")
		assertTrue(updatedManifest.participants.none { it.name == "base" })
		listOf("base-core", "base-io", "base-text").forEach { name ->
			val wt = File(cleanClone, "modules/$name")
			assertTrue(wt.isDirectory, "$name should be attached into cleanClone")
			assertEquals(updatedManifest.branch, GitRepo(wt).branch(), "$name must sit on uniform view branch")
		}

		/// Clean clone now merges its app commit into reactor cleanly!
		mergeView(lab, cleanClone)
		assertTrue(File(lab.app, "AppExtra.txt").isFile, "clean clone commit must land in reactor app")
	}

	@Test
	fun `retiring base via one clone preserves archived git history for salvage in concurrent dirty clones and clean auto-prune in clean clones`() {
		val lab = setupLab()
		val splitClone = clone(lab, "split-owner")
		val peerClean = clone(lab, "peer-clean")
		val peerDirty = clone(lab, "peer-dirty")

		/// peerDirty commits work on `base`; peerClean edits `app` without touching `base`.
		GitRepo(File(peerDirty, "modules/base")).commitFile("PeerFeature.java", "public class PeerFeature {}\n", "peer work on base")
		GitRepo(File(peerClean, "modules/app")).commitFile("PeerApp.txt", "peer clean app\n", "peer clean app")

		/// splitClone splits `base` -> `base-core` and retires `base` (archiving to reactor/.retired/base-<stamp>).
		addModule(lab, splitClone, "base-core")
		val bc = File(splitClone, "modules/base-core")
		File(bc, "settings.gradle.kts").writeText("rootProject.name = \"base-core\"\n")
		File(bc, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		GitRepo(bc).commitFile("src/main/java/BaseCore.java", "public class BaseCore {}\n", "init base-core")
		GitRepo(File(splitClone, "modules/app")).commitFile(
			"build.gradle.kts",
			"plugins { id(\"java\") }\ndependencies {\n\timplementation(project(\":base-core\"))\n\timplementation(project(\":util-core\"))\n}\n",
			"rewire app to base-core"
		)
		retireModule(lab, splitClone, "base")
		mergeView(lab, splitClone, allowRetire = true)

		/// 1. peerDirty: sync and merge BOTH refuse with exact working `git -C <archive> format-patch` command!
		val dirtyErr = assertThrows(GradleException::class.java) { syncView(lab, peerDirty, pruneRemoved = true) }
		assertTrue(dirtyErr.message!!.contains("format-patch"), dirtyErr.message)
		assertTrue(dirtyErr.message!!.contains(".retired/base-"), dirtyErr.message)
		val archiveDir = File(lab.reactor, ".retired").listFiles()!!.single { it.name.startsWith("base-") }
		val dirtyBranch = ViewManifest.read(peerDirty).branch
		assertEquals(1, GitRepo(archiveDir).commitCount("main..$dirtyBranch"), "archived repo must preserve peerDirty's unmerged commit!")

		/// 2. peerClean: recovers via viewSync --prune-removed --attach-new WITHOUT needing --force, and merges cleanly!
		syncView(lab, peerClean, pruneRemoved = true, attachNew = true, force = false)
		assertFalse(File(peerClean, "modules/base").exists())
		assertTrue(File(peerClean, "modules/base-core").isDirectory)
		mergeView(lab, peerClean)
		assertTrue(File(lab.app, "PeerApp.txt").isFile)
	}

	@Test
	fun `nuking util-core with purge-retired removes it completely and viewDestroy tolerates deleted reactor repos`() {
		val lab = setupLab()
		val cloneNuke = clone(lab, "nuke-util")
		val cloneOrphan = clone(lab, "orphan-clone")

		/// In cloneNuke: drop :util-core from app, retire util-core, merge with --allow-retire --purge-retired.
		GitRepo(File(cloneNuke, "modules/app")).commitFile(
			"build.gradle.kts",
			"plugins { id(\"java\") }\ndependencies {\n\timplementation(project(\":base\"))\n}\n",
			"drop util-core"
		)
		retireModule(lab, cloneNuke, "util-core")
		mergeView(lab, cloneNuke, allowRetire = true, purgeRetired = true)

		assertFalse(lab.utilCore.exists(), "util-core should be permanently purged")
		assertFalse(File(lab.reactor, ".retired").exists(), "--purge-retired should not archive under .retired")

		/// Now destroy orphan-clone even though its backing reactor/util-core repo is already gone!
		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val destroy = project.task<ViewDestroyTask>("viewDestroy_orphan")
		destroy.view.set(cloneOrphan.path)
		destroy.viewsRoot.set(lab.views.path)
		destroy.force.set(true)
		destroy.destroy()
		assertFalse(cloneOrphan.exists(), "viewDestroy must succeed even when backing reactor repo was deleted")
	}

	@Test
	fun `mid-merge conflict rolls back promoted split modules, retired archival, and reactor merges atomically`() {
		val lab = setupLab()
		val cloneDir = clone(lab, "atomic-rollback")

		/// Clone adds base-core, retires base, and edits app/src/main/java/app.java.
		addModule(lab, cloneDir, "base-core")
		val baseCoreDir = File(cloneDir, "modules/base-core")
		File(baseCoreDir, "settings.gradle.kts").writeText("rootProject.name = \"base-core\"\n")
		File(baseCoreDir, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		GitRepo(baseCoreDir).commitFile("src/main/java/BaseCore.java", "public class BaseCore {}\n", "init base-core")

		GitRepo(File(cloneDir, "modules/app")).commitFile("build.gradle.kts", "plugins { id(\"java\") }\ndependencies {\n\timplementation(project(\":base-core\"))\n\timplementation(project(\":util-core\"))\n}\n", "switch app deps")
		GitRepo(File(cloneDir, "modules/app")).commitFile("src/main/java/app.java", "public class app { int v = 1; }\n", "clone edit")
		retireModule(lab, cloneDir, "base")

		/// Reactor makes a conflicting edit to app/src/main/java/app.java!
		GitRepo(lab.app).commitFile("src/main/java/app.java", "public class app { int v = 999; }\n", "reactor conflicting edit")
		val reactorAppShaBefore = GitRepo(lab.app).headSha()
		val reactorBaseShaBefore = GitRepo(lab.base).headSha()

		val err = assertThrows(GradleException::class.java) { mergeView(lab, cloneDir, allowRetire = true) }
		assertTrue(err.message!!.contains("conflict") || err.message!!.contains("behind"), err.message)

		/// Reactor MUST remain 100% untouched!
		assertEquals(reactorAppShaBefore, GitRepo(lab.app).headSha(), "reactor app must stay at pre-merge SHA")
		assertTrue(GitRepo(lab.app).isClean(), "reactor app must stay clean")
		assertTrue(lab.base.isDirectory, "reactor base must NOT be archived on aborted merge")
		assertEquals(reactorBaseShaBefore, GitRepo(lab.base).headSha(), "reactor base SHA must be unchanged")
		assertFalse(File(lab.reactor, "base-core").exists(), "base-core must NOT be promoted on aborted merge")
		assertFalse(File(lab.reactor, ".retired").exists(), ".retired must NOT exist on aborted merge")
	}

	@Test
	fun `viewAddModule and viewRetireModule update reactor view seeds and viewRename handles clone-added participants`() {
		val lab = setupLab()
		val cloneDir = clone(lab, "rename-clone-added")

		addModule(lab, cloneDir, "split-committed")
		val committedDir = File(cloneDir, "modules/split-committed")
		GitRepo(committedDir).commitFile("README.md", "# split\n", "init split")

		addModule(lab, cloneDir, "split-unborn")

		val propsAfterAdd = readPropertiesFile(File(cloneDir, "gradle.view.properties"))
		assertTrue(propsAfterAdd["reactor.view"]!!.split(",").containsAll(listOf("app", "split-committed", "split-unborn")), propsAfterAdd.toString())
		assertTrue(ViewManifest.read(cloneDir).targets.containsAll(listOf("app", "split-committed", "split-unborn")))

		retireModule(lab, cloneDir, "app")
		val propsAfterRetire = readPropertiesFile(File(cloneDir, "gradle.view.properties"))
		val seedsAfterRetire = propsAfterRetire["reactor.view"]!!.split(",")
		assertFalse("app" in seedsAfterRetire, propsAfterRetire.toString())
		assertTrue("split-committed" in seedsAfterRetire, propsAfterRetire.toString())

		val project = ProjectBuilder.builder().withProjectDir(lab.parent).build()
		val rename = project.task<ViewRenameTask>("viewRename_clone_added")
		rename.view.set(cloneDir.path)
		rename.newSlug.set("renamed-split")
		rename.viewsRoot.set(lab.views.path)
		rename.renameView()

		val renamedDir = File(lab.views, "renamed-split")
		assertTrue(renamedDir.isDirectory)
		assertFalse(cloneDir.exists())
		val renamedManifest = ViewManifest.read(renamedDir)
		assertEquals("renamed-split", renamedManifest.view)
		assertEquals(renamedManifest.branch, GitRepo(File(renamedDir, "modules/split-committed")).branch())
		assertEquals(renamedManifest.branch, GitRepo(File(renamedDir, "modules/split-unborn")).branch())
		assertEquals(renamedManifest.branch, GitRepo(File(renamedDir, "modules/base")).branch())
	}
}
