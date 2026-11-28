package org.jbax.view

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import groovy.json.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.gradle.testkit.runner.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Tests cloned-tree uniform branch enforcement, multi-clone parallel merge contention,
/// automatic `--auto-sync` recovery, atomic all-or-nothing rollback, `.view-conflict.json`
/// reports, and escalation notifications (inbox and webhook).
class MultiCloneMergeAndBranchGuardTest {
	@TempDir lateinit var root: File

	private inline fun <reified T : Task> Project.task(name: String): T =
		tasks.register(name, T::class.java).get()

	private fun setupReactor(extraProps: String = ""): Triple<File, File, Pair<File, File>> {
		val reactor = File(root, "reactor").apply { mkdirs() }
		val base = File(reactor, "base").apply { mkdirs() }
		File(base, "settings.gradle.kts").writeText("rootProject.name = \"base\"\n")
		File(base, "build.gradle.kts").writeText("plugins { id(\"java\") }\n")
		File(base, "src/main/java").mkdirs()
		File(base, "src/main/java/Base.java").writeText("public class Base {}\n")
		base.gitInitAndCommit("base init", branch = "main")

		val text = File(reactor, "text").apply { mkdirs() }
		File(text, "settings.gradle.kts").writeText("rootProject.name = \"text\"\n")
		File(text, "build.gradle.kts").writeText("plugins { id(\"java\") }\ndependencies { implementation(project(\":base\")) }\n")
		File(text, "src/main/java").mkdirs()
		File(text, "src/main/java/Text.java").writeText("public class Text { Base b; }\n")
		text.gitInitAndCommit("text init", branch = "main")

		val views = File(root, "views").apply { mkdirs() }
		val source = File(views, "source").apply { mkdirs() }
		File(source, "gradlew").apply { writeText("#!/bin/sh\nexit 0\n"); setExecutable(true) }
		File(source, "gradle").mkdirs()
		File(source, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		File(source, "gradle/reactor.properties").writeText("reactor.modules.dir=modules\n$extraProps")
		File(source, "build-logic").mkdirs()
		File(source, "settings.gradle.kts").writeText(
			"""
			import java.io.*
			import java.util.*
			rootProject.name = "source"
			val props = Properties().apply {
				val f = File(rootDir, "gradle.view.properties")
				if (f.isFile) f.reader().use { load(it) }
			}
			val rawDir = props.getProperty("reactor.modules.dir", "modules")
			val modsDir = File(rawDir).let { if (it.isAbsolute) it else File(rootDir, it.path) }.canonicalFile
			modsDir.listFiles()?.filter { it.isDirectory && File(it, "build.gradle.kts").isFile }?.sortedBy { it.name }?.forEach { d ->
				include(":${'$'}{d.name}")
				project(":${'$'}{d.name}").projectDir = d
			}
			""".trimIndent()
		)
		File(source, "build.gradle.kts").writeText("plugins { id(\"org.jbax.reactor-conventions\") }\n")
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

		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.views.root=${views.absolutePath}\n$extraProps")
		return Triple(parent, views, base to text)
	}

	private fun clone(parent: File, views: File, slug: String): File {
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.task<ViewCloneTask>("viewClone_$slug")
		task.sourceView.set(File(views, "source").path)
		task.slug.set(slug)
		task.viewsRoot.set(views.path)
		task.cloneView()
		return File(views, slug)
	}

	@Test
	fun `worktree clone build fails immediately when any single module switches branch or detaches HEAD`() {
		val (parent, views, _) = setupReactor()
		val cloneDir = clone(parent, views, "branch-guard")
		val expectedBranch = ViewManifest.read(cloneDir).branch

		/// 1. Clean uniform tree builds normally.
		val ok = GradleRunner.create().withProjectDir(cloneDir)
			.withArguments(":text:compileJava", "--warning-mode=all", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(ok.output.contains("BUILD SUCCESSFUL"))
		assertFalse(ok.output.contains("Starting an external process at configuration time"), ok.output)

		/// 2. Switching ONE module in the cloned tree to a rogue branch fails the build immediately.
		val textWt = GitRepo(File(cloneDir, "modules/text"))
		textWt.run("checkout", "-qb", "rogue-branch")
		val switchedFail = GradleRunner.create().withProjectDir(cloneDir)
			.withArguments(":text:compileJava", "--stacktrace")
			.withPluginClasspath().buildAndFail()
		assertTrue(switchedFail.output.contains("Worktree branch-uniformity invariant violated"), switchedFail.output)
		assertTrue(switchedFail.output.contains("on 'rogue-branch'"), switchedFail.output)
		assertTrue(switchedFail.output.contains("expected uniform view branch '$expectedBranch'"), switchedFail.output)
		assertTrue(switchedFail.output.contains("checkout $expectedBranch"), switchedFail.output)

		/// 3. Diagnostic viewStatus MUST still run so operators can inspect a broken clone.
		val statusOk = GradleRunner.create().withProjectDir(cloneDir)
			.withArguments("viewStatus", "--json", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(statusOk.output.contains("rogue-branch"), statusOk.output)

		/// 4. Restoring text and detaching HEAD in base also fails the build immediately.
		textWt.run("checkout", "-q", expectedBranch)
		val baseWt = GitRepo(File(cloneDir, "modules/base"))
		baseWt.run("checkout", "-q", "--detach", "HEAD")
		val detachedFail = GradleRunner.create().withProjectDir(cloneDir)
			.withArguments(":text:compileJava", "--stacktrace")
			.withPluginClasspath().buildAndFail()
		assertTrue(detachedFail.output.contains("detached HEAD"), detachedFail.output)
		assertTrue(detachedFail.output.contains("expected uniform view branch '$expectedBranch'"), detachedFail.output)

		/// 5. Restoring uniform branch unblocks the build.
		baseWt.run("checkout", "-q", expectedBranch)
		val restored = GradleRunner.create().withProjectDir(cloneDir)
			.withArguments(":text:compileJava", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(restored.output.contains("BUILD SUCCESSFUL"))
	}

	@Test
	fun `multiple parallel clones without conflicts auto-sync and merge cleanly without human intervention`() {
		val (parent, views, repos) = setupReactor()
		val (base, text) = repos

		val cloneA = clone(parent, views, "parallel-a")
		val cloneB = clone(parent, views, "parallel-b")

		GitRepo(File(cloneA, "modules/base")).commitFile("a-base.txt", "from A\n", "A base")
		GitRepo(File(cloneA, "modules/text")).commitFile("a-text.txt", "from A\n", "A text")
		GitRepo(File(cloneB, "modules/base")).commitFile("b-base.txt", "from B\n", "B base")
		GitRepo(File(cloneB, "modules/text")).commitFile("b-text.txt", "from B\n", "B text")

		/// Clone A lands first into main.
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val mergeA = project.task<ViewMergeTask>("mergeA")
		mergeA.view.set(cloneA.path); mergeA.viewsRoot.set(views.path)
		mergeA.mergeView()
		assertTrue(File(base, "a-base.txt").isFile)
		assertTrue(File(text, "a-text.txt").isFile)

		/// Clone B is now behind main; --verify alone rejects it, while --verify --auto-sync auto-rebases and merges cleanly!
		val mergeBNoAuto = project.task<ViewMergeTask>("mergeBNoAuto")
		mergeBNoAuto.view.set(cloneB.path); mergeBNoAuto.viewsRoot.set(views.path); mergeBNoAuto.verify.set(true)
		val behindErr = assertThrows(GradleException::class.java) { mergeBNoAuto.mergeView() }
		assertTrue(behindErr.message!!.contains("behind main"), behindErr.message)

		val mergeBAuto = project.task<ViewMergeTask>("mergeBAuto")
		mergeBAuto.view.set(cloneB.path); mergeBAuto.viewsRoot.set(views.path)
		mergeBAuto.verify.set(true); mergeBAuto.autoSync.set(true)
		mergeBAuto.mergeView()

		assertFalse(cloneB.exists())
		assertTrue(File(base, "a-base.txt").isFile)
		assertTrue(File(base, "b-base.txt").isFile)
		assertTrue(File(text, "a-text.txt").isFile)
		assertTrue(File(text, "b-text.txt").isFile)
	}

	@Test
	fun `conflicting parallel clones preserve zero split-brain, emit conflict report, fire inbox and webhook, and clear after resolution`() {
		val server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		try {
			server.stubFor(post(urlEqualTo("/webhook")).willReturn(aResponse().withStatus(200)))

			val inboxDir = File(root, "escalation-inbox")
			val notifyProps = """
				reactor.notify.inbox.dir=${inboxDir.absolutePath}
				reactor.notify.webhook.url=http://127.0.0.1:${server.port()}/webhook
				reactor.notify.webhook.allow-insecure=true
			""".trimIndent() + "\n"

			val (parent, views, repos) = setupReactor(notifyProps)
			val (base, text) = repos

			val cloneA = clone(parent, views, "conflict-a")
			val cloneB = clone(parent, views, "conflict-b")

			GitRepo(File(cloneA, "modules/text")).commitFile("shared.txt", "line-from-A\n", "A edit")
			val project = ProjectBuilder.builder().withProjectDir(parent).build()
			val mergeA = project.task<ViewMergeTask>("mergeAConflict")
			mergeA.view.set(cloneA.path); mergeA.viewsRoot.set(views.path)
			mergeA.mergeView()

			/// Clone B edits base cleanly AND edits text/shared.txt conflictingly.
			GitRepo(File(cloneB, "modules/base")).commitFile("clean-base.txt", "from B\n", "B clean base")
			GitRepo(File(cloneB, "modules/text")).commitFile("shared.txt", "line-from-B\n", "B conflicting edit")

			val baseHeadBefore = GitRepo(base).run("rev-parse", "HEAD")
			val textHeadBefore = GitRepo(text).run("rev-parse", "HEAD")

			val mergeB = project.task<ViewMergeTask>("mergeBConflict")
			mergeB.view.set(cloneB.path); mergeB.viewsRoot.set(views.path); mergeB.keep.set(true)
			val err = assertThrows(GradleException::class.java) { mergeB.mergeView() }
			assertTrue(err.message!!.contains("Conflict in text"), err.message)

			/// Atomic zero-split-brain guarantee: NEITHER base nor text was mutated!
			assertEquals(baseHeadBefore, GitRepo(base).run("rev-parse", "HEAD"))
			assertEquals(textHeadBefore, GitRepo(text).run("rev-parse", "HEAD"))
			assertFalse(File(base, "clean-base.txt").exists())

			/// Structured conflict recovery report written atomically inside clone.
			val reportFile = File(cloneB, ViewEscalationNotifier.FILE_CONFLICT_REPORT)
			assertTrue(reportFile.isFile)
			val reportText = reportFile.readText()
			@Suppress("UNCHECKED_CAST")
			val reportJson = JsonSlurper().parseText(reportText) as Map<String, Any?>
			assertEquals(true, reportJson["atomicRollback"])
			@Suppress("UNCHECKED_CAST")
			val conflicts = reportJson["conflicts"] as List<Map<String, Any?>>
			assertEquals(listOf("text"), conflicts.map { it["module"] })
			assertEquals(listOf("shared.txt"), conflicts.single()["conflictingFiles"])
			assertTrue((reportJson["recoverySteps"] as List<*>).isNotEmpty())

			/// Both escalation channels received the alert.
			val inboxFiles = inboxDir.listFiles { f -> f.extension == "json" }.orEmpty()
			assertEquals(1, inboxFiles.size)
			server.verify(1, postRequestedFor(urlEqualTo("/webhook")).withRequestBody(containing("\"shared.txt\"")))

			/// Resolving text/shared.txt inside Clone B and re-running viewMerge lands both base and text atomically.
			val textWtB = GitRepo(File(cloneB, "modules/text"))
			textWtB.runOrNull("merge", "main")
			textWtB.commitFile("shared.txt", "line-from-A\nline-from-B\n", "merge resolution")

			val mergeBResolved = project.task<ViewMergeTask>("mergeBResolved")
			mergeBResolved.view.set(cloneB.path); mergeBResolved.viewsRoot.set(views.path); mergeBResolved.keep.set(true)
			mergeBResolved.mergeView()

			assertTrue(File(base, "clean-base.txt").isFile)
			assertTrue(File(text, "shared.txt").readText().contains("line-from-B"))
			assertFalse(reportFile.exists(), "Stale conflict report should be removed after clean merge")
		} finally {
			server.stop()
		}
	}

	@Test
	fun `auto-sync conflict rolls back earlier rebased worktrees and leaves clone clean with escalation report`() {
		val inboxDir = File(root, "autosync-inbox")
		val (parent, views, repos) = setupReactor("reactor.notify.inbox.dir=${inboxDir.absolutePath}\n")
		val (base, text) = repos

		val cloneA = clone(parent, views, "auto-a")
		val cloneB = clone(parent, views, "auto-b")

		GitRepo(File(cloneA, "modules/base")).commitFile("base-a.txt", "A\n", "A base")
		GitRepo(File(cloneA, "modules/text")).commitFile("shared.txt", "A\n", "A text")
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val mergeA = project.task<ViewMergeTask>("mergeAutoA")
		mergeA.view.set(cloneA.path); mergeA.viewsRoot.set(views.path)
		mergeA.mergeView()

		GitRepo(File(cloneB, "modules/base")).commitFile("base-b.txt", "B\n", "B base")
		GitRepo(File(cloneB, "modules/text")).commitFile("shared.txt", "B\n", "B text")
		val baseCloneHeadBefore = GitRepo(File(cloneB, "modules/base")).run("rev-parse", "HEAD")

		val mergeB = project.task<ViewMergeTask>("mergeAutoB")
		mergeB.view.set(cloneB.path); mergeB.viewsRoot.set(views.path); mergeB.autoSync.set(true)
		val err = assertThrows(GradleException::class.java) { mergeB.mergeView() }
		assertTrue(err.message!!.contains("Auto-sync conflict in text"), err.message)

		/// Earlier auto-rebased base worktree was rolled back, text rebase was aborted, and reactor repos untouched!
		assertEquals(baseCloneHeadBefore, GitRepo(File(cloneB, "modules/base")).run("rev-parse", "HEAD"))
		assertNull(GitRepo(File(cloneB, "modules/text")).inProgressOperation())
		assertTrue(GitRepo(File(cloneB, "modules/text")).isClean())
		assertFalse(File(base, "base-b.txt").exists())
		assertEquals("A\n", File(text, "shared.txt").readText())
		assertEquals(1, inboxDir.listFiles { f -> f.extension == "json" }.orEmpty().size)
	}

	@Test
	fun `phase 2 mid-merge conflict rolls back already-merged repo and survives notification server outage`() {
		val server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		try {
			/// Notification server is completely broken (503) - must NEVER mask the real Git error!
			server.stubFor(post(urlEqualTo("/webhook")).willReturn(aResponse().withStatus(503)))
			val (parent, views, repos) = setupReactor(
				"reactor.notify.webhook.url=http://127.0.0.1:${server.port()}/webhook\nreactor.notify.webhook.allow-insecure=true\n"
			)
			val (base, text) = repos

			val cloneDir = clone(parent, views, "phase2-rollback")
			GitRepo(File(cloneDir, "modules/base")).commitFile("base-phase2.txt", "clone\n", "clone base")
			GitRepo(File(cloneDir, "modules/text")).commitFile("conflict.txt", "clone\n", "clone text")
			GitRepo(text).commitFile("conflict.txt", "main\n", "main text")

			val baseShaBefore = GitRepo(base).run("rev-parse", "HEAD")
			val oldLauncher = ExternalDiff.launcher
			ExternalDiff.launcher = { _, _, _ -> true }
			try {
				val project = ProjectBuilder.builder().withProjectDir(parent).build()
				val merge = project.task<ViewMergeTask>("mergePhase2")
				merge.view.set(cloneDir.path); merge.viewsRoot.set(views.path)
				merge.diffTool.set(true); merge.keep.set(true)
				val err = assertThrows(GradleException::class.java) { merge.mergeView() }
				assertTrue(err.message!!.contains("Conflict in text"), err.message)
				assertTrue(err.message!!.contains("rolled back already merged repos: [base]"), err.message)
			} finally {
				ExternalDiff.launcher = oldLauncher
			}

			/// Phase 2 rollback restored base to its exact pre-merge SHA!
			assertEquals(baseShaBefore, GitRepo(base).run("rev-parse", "HEAD"))
			assertFalse(File(base, "base-phase2.txt").exists())
			assertTrue(File(cloneDir, ViewEscalationNotifier.FILE_CONFLICT_REPORT).isFile)
		} finally {
			server.stop()
		}
	}
}
