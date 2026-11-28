package org.jbax.view

import groovy.json.*
import org.gradle.testkit.runner.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.time.*

/// Tests `viewList` static state classification, creation/update timestamps,
/// absolute paths, newest-first sorting, and corrupt-manifest resilience.
class ViewListTaskTest {
	@TempDir lateinit var root: File

	private fun writeManifest(
		viewDir: File,
		view: String,
		kind: String,
		createdAt: String,
		branch: String = "",
		participants: List<Map<String, Any?>> = emptyList(),
		retired: List<String> = emptyList()
	) {
		viewDir.mkdirs()
		val data = linkedMapOf<String, Any?>(
			"schema" to 1,
			"kind" to kind,
			"view" to view,
			"targets" to listOf("text"),
			"mode" to "dependencies",
			"branch" to branch,
			"createdAt" to createdAt,
			"participants" to participants,
			"retired" to retired
		)
		File(viewDir, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(data)))
	}

	@Test
	fun `sorts views from most recently updated to oldest and classifies static states without subprocesses`() {
		val reactor = File(root, "reactor").apply { mkdirs() }
		val repoClean = File(reactor, "mod-clean").apply { mkdirs(); File(this, "build.gradle.kts").writeText("// clean\n") }
		repoClean.gitInitAndCommit("init clean", branch = "main")
		val repoFail = File(reactor, "mod-fail").apply { mkdirs(); File(this, "build.gradle.kts").writeText("// fail\n") }
		repoFail.gitInitAndCommit("init fail", branch = "main")
		val repoConflict = File(reactor, "mod-conflict").apply { mkdirs(); File(this, "build.gradle.kts").writeText("// conflict\n") }
		repoConflict.gitInitAndCommit("init conflict", branch = "main")

		val views = File(root, "views").apply { mkdirs() }
		val tOld = Instant.parse("2026-11-20T10:00:00Z")
		val tMid = Instant.parse("2026-11-24T12:00:00Z")
		val tNew = Instant.parse("2026-11-27T14:30:00Z")

		/// 1. Oldest clean shared view.
		val cleanView = File(views, "alpha-clean").apply { mkdirs() }
		writeManifest(
			cleanView, "alpha-clean", "shared", "2026-11-20T09:00:00Z",
			participants = listOf(mapOf("name" to "mod-clean", "kind" to "module", "repo" to repoClean.path))
		)
		setAllMtimes(cleanView, tOld.toEpochMilli())
		setAllMtimes(repoClean, tOld.toEpochMilli())

		/// 2. Middle view with failing cached test XML.
		val failingView = File(views, "beta-failing").apply { mkdirs() }
		val wtFail = File(failingView, "modules/mod-fail")
		GitRepo(repoFail).run("worktree", "add", "-b", "view/261124-beta", wtFail.path, "main")
		val xmlDir = File(wtFail, "build/test-results/test").apply { mkdirs() }
		File(xmlDir, "TEST-org.example.FailTest.xml").writeText(
			"""<?xml version="1.0" encoding="UTF-8"?><testsuite name="FailTest" tests="5" failures="2" errors="1" skipped="0"/>"""
		)
		writeManifest(
			failingView, "beta-failing", "worktree", "2026-11-24T11:00:00Z",
			branch = "view/261124-beta",
			participants = listOf(mapOf("name" to "mod-fail", "kind" to "module", "repo" to repoFail.path, "worktree" to wtFail.path, "base" to "main", "branch" to "view/261124-beta"))
		)
		setAllMtimes(failingView, tMid.toEpochMilli())
		setAllMtimes(repoFail, tMid.toEpochMilli())

		/// 3. Newest view with merge conflict report + branch drift.
		val conflictView = File(views, "gamma-conflict").apply { mkdirs() }
		val wtConflict = File(conflictView, "modules/mod-conflict")
		GitRepo(repoConflict).run("worktree", "add", "-b", "view/261127-gamma", wtConflict.path, "main")
		GitRepo(wtConflict).run("checkout", "-qb", "rogue-branch")
		File(conflictView, ViewEscalationNotifier.FILE_CONFLICT_REPORT).writeText("{}\n")
		writeManifest(
			conflictView, "gamma-conflict", "worktree", "2026-11-27T14:00:00Z",
			branch = "view/261127-gamma",
			participants = listOf(mapOf("name" to "mod-conflict", "kind" to "module", "repo" to repoConflict.path, "worktree" to wtConflict.path, "base" to "main", "branch" to "view/261127-gamma"))
		)
		val srcFile = File(wtConflict, "src/main/java/A.java").apply { parentFile.mkdirs(); writeText("class A {}\n") }
		srcFile.setLastModified(tNew.toEpochMilli())

		/// 4. Corrupt manifest view (oldest).
		val corruptView = File(views, "delta-corrupt").apply { mkdirs() }
		File(corruptView, ".view.json").writeText("{ bad-json")
		setAllMtimes(corruptView, Instant.parse("2026-11-10T08:00:00Z").toEpochMilli())

		val scanned = ViewListTask.scanViews(views)
		assertEquals(listOf("gamma-conflict", "beta-failing", "alpha-clean", "delta-corrupt"), scanned.map { it.name })

		val gamma = scanned[0]
		assertEquals("worktree", gamma.kind)
		assertTrue(gamma.state.contains("merge-conflict"), gamma.state)
		assertTrue(gamma.state.contains("branch-drift"), gamma.state)
		assertEquals(conflictView.canonicalFile.absolutePath, gamma.path)
		assertEquals(Instant.parse("2026-11-27T14:00:00Z"), gamma.createdAt)

		val beta = scanned[1]
		assertEquals("failing-tests(3)", beta.state)

		val alpha = scanned[2]
		assertEquals("clean", alpha.state)

		val delta = scanned[3]
		assertEquals("<corrupt>", delta.kind)
		assertEquals("corrupt-manifest", delta.state)

		/// End-to-end Gradle CLI execution in both text and --json modes.
		val parentDir = File(root, "parent").apply { mkdirs() }
		File(parentDir, "settings.gradle.kts").writeText("rootProject.name = \"parent\"\n")
		File(parentDir, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
		File(parentDir, "gradle").mkdirs()
		File(parentDir, "gradle/reactor.properties").writeText("reactor.views.root=${views.absolutePath}\n")

		val textOut = GradleRunner.create().withProjectDir(parentDir)
			.withArguments("viewList", "--stacktrace").withPluginClasspath().build().output
		val idxGamma = textOut.indexOf("gamma-conflict\tworktree")
		val idxBeta = textOut.indexOf("beta-failing\tworktree\tfailing-tests(3)")
		val idxAlpha = textOut.indexOf("alpha-clean\tshared\tclean")
		val idxDelta = textOut.indexOf("delta-corrupt\t<corrupt>\tcorrupt-manifest")
		assertTrue(idxGamma in 0 until idxBeta && idxBeta < idxAlpha && idxAlpha < idxDelta, textOut)
		assertTrue(textOut.contains(conflictView.canonicalFile.absolutePath), textOut)

		val jsonOut = GradleRunner.create().withProjectDir(parentDir)
			.withArguments("viewList", "--json", "--stacktrace").withPluginClasspath().build().output
		assertTrue(jsonOut.contains("\"state\": \"failing-tests(3)\""), jsonOut)
		assertTrue(jsonOut.contains("\"createdAt\": \"2026-11-27T14:00:00Z\""), jsonOut)
	}

	private fun setAllMtimes(rootDir: File, epochMillis: Long) {
		rootDir.walkBottomUp().forEach { it.setLastModified(epochMillis) }
	}
}
