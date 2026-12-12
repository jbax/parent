package org.jbax.view

import groovy.json.*
import org.gradle.api.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Integration tests verifying the pure, language-agnostic Git worktree session engine,
/// zero-assumption verification, nested subpaths with spaces, `-PviewCallerDir` auto-discovery,
/// multi-repo plain directories, conflict recovery, opt-in lifecycle hooks, and lossless properties escaping.
class GeneralizedViewCloneTest {
	@TempDir
	lateinit var root: File

	private fun parentDir(): File = File(System.getProperty("user.dir")).canonicalFile.parentFile

	private fun hostProject(): Project = root.dir("host").testProject()

	private inline fun <reified T : Task> Project.regTask(name: String, block: T.() -> Unit = {}): T =
		tasks.register(name, T::class.java).get().apply(block)

	private fun captureStdout(block: () -> Unit): String {
		val orig = System.out
		val buf = ByteArrayOutputStream()
		System.setOut(PrintStream(buf, true, Charsets.UTF_8))
		try {
			block()
		} finally {
			System.setOut(orig)
		}
		return buf.toString(Charsets.UTF_8)
	}

	@Test
	fun `pure document repo supports 3 parallel slots, zero-shell verify, viewStatus, viewList, and clean merge`() {
		val repo = root.dir("docs-only")
		repo.writeFile("README.md", "# Project Notes\n")
		repo.writeFile("chapters/intro.md", "Initial intro.\n")
		val repoGit = repo.gitInitAndCommit("init docs repo", branch = "main")
		val baseSha = repoGit.requireHeadSha()

		val views = root.dir("views-docs")
		val proj = hostProject()
		proj.regTask<ViewCloneTask>("viewCloneDocs") {
			target.set(repo.absolutePath)
			session.set("docs-wave")
			count.set("3")
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		val sessionDir = views / "docs-wave"
		val manifest = WorktreeSessionManifest.read(sessionDir)
		assertEquals(repo.canonicalFile, manifest.targetRepo)
		assertEquals("main", manifest.baseBranch)
		assertEquals(baseSha, manifest.baseCommit)
		assertFalse(manifest.multiRepo)
		assertEquals(listOf("batch-1", "batch-2", "batch-3"), manifest.slots.map { it.name })
		manifest.slots.forEach { slot ->
			assertEquals("view/docs-wave/${slot.name}", slot.branch)
			assertEquals(baseSha, GitRepo(slot.path).requireHeadSha())
		}

		// Commit disjoint document edits in all 3 slots (zero build files or configs anywhere).
		GitRepo(manifest.slot("batch-1").path).commitFile("chapters/ch1.md", "Chapter 1\n", "add ch1")
		GitRepo(manifest.slot("batch-2").path).commitFile("chapters/ch2.md", "Chapter 2\n", "add ch2")
		GitRepo(manifest.slot("batch-3").path).commitFile("chapters/ch3.md", "Chapter 3\n", "add ch3")

		// Pure Git verification spawns zero external shell commands.
		proj.regTask<ViewVerifyTask>("viewVerifyDocs") {
			session.set("docs-wave")
			viewsRoot.set(views.absolutePath)
		}.verifyView()

		val verified = WorktreeSessionManifest.read(sessionDir)
		verified.slots.forEach { slot ->
			val head = GitRepo(slot.path).requireHeadSha()
			assertEquals(head, slot.singleVerifiedCommit())
			assertEquals(head, readPropertiesFile(verified.metaFile(slot.name))["verifiedCommit"])
		}

		// Check viewList includes the git-session with VERIFIED status.
		val listEntries = ViewListTask.scanViews(views)
		assertEquals(1, listEntries.size)
		assertEquals("docs-wave", listEntries.single().name)
		assertEquals("git-session", listEntries.single().kind)
		assertTrue(listEntries.single().state.contains("VERIFIED"), listEntries.single().state)

		// Check viewStatus reports VERIFIED for all 3 slots.
		val statusJson1 = captureStdout {
			proj.regTask<ViewStatusTask>("viewStatusDocs1") {
				session.set("docs-wave")
				json.set(true)
				viewsRoot.set(views.absolutePath)
			}.status()
		}
		@Suppress("UNCHECKED_CAST")
		val parsed1 = JsonSlurper().parseText(statusJson1) as Map<String, Any?>
		assertEquals("docs-wave", parsed1["session"])
		assertEquals("git-session", parsed1["kind"])
		@Suppress("UNCHECKED_CAST")
		val slots1 = parsed1["slots"] as List<Map<String, Any?>>
		assertEquals(3, slots1.size)
		slots1.forEach { s ->
			@Suppress("UNCHECKED_CAST")
			val repoState = (s["repos"] as List<Map<String, Any?>>).single()
			assertEquals("VERIFIED", repoState["status"])
			assertEquals(1, repoState["ahead"])
			assertEquals(false, repoState["dirty"])
		}

		// Add an extra commit in batch-2 -> status becomes STALE for batch-2 while batch-1 and batch-3 remain VERIFIED.
		GitRepo(verified.slot("batch-2").path).commitFile("chapters/ch2-addendum.md", "More ch2\n", "addendum")
		val statusOut2 = captureStdout {
			proj.regTask<ViewStatusTask>("viewStatusDocs2") {
				session.set("docs-wave")
				viewsRoot.set(views.absolutePath)
			}.status()
		}
		assertTrue(statusOut2.contains("Slot: batch-1 [VERIFIED]"), statusOut2)
		assertTrue(statusOut2.contains("Slot: batch-2 [STALE]"), statusOut2)
		assertTrue(statusOut2.contains("Slot: batch-3 [VERIFIED]"), statusOut2)

		// Merge with --verify re-verifies stale batch-2, skips already-verified batch-1 & batch-3, merges all 3, and prunes cleanly.
		proj.regTask<ViewMergeTask>("viewMergeDocs") {
			session.set("docs-wave")
			verify.set(true)
			viewsRoot.set(views.absolutePath)
		}.mergeView()

		assertTrue((repo / "chapters/ch1.md").isFile)
		assertTrue((repo / "chapters/ch2.md").isFile)
		assertTrue((repo / "chapters/ch2-addendum.md").isFile)
		assertTrue((repo / "chapters/ch3.md").isFile)
		assertTrue(repoGit.isClean())
		assertFalse(sessionDir.exists())
		listOf("batch-1", "batch-2", "batch-3").forEach { name ->
			assertFalse(repoGit.branchExists("view/docs-wave/$name"))
		}
	}

	@Test
	fun `nested subdirectory with spaces and bin view-clone callerDir auto-discovery work end-to-end`() {
		if (GitViewHookConfig.isWindows()) return
		val cli = parentDir() / "bin/view-clone"
		assertTrue(cli.isFile && cli.canExecute(), "Expected executable POSIX wrapper at ${cli.absolutePath}")
		assertTrue((parentDir() / "bin/view-clone.cmd").isFile, "Expected Windows launcher at bin/view-clone.cmd")

		val spaceParent = root.dir("my space dir")
		val repo = spaceParent.dir("doc repo")
		val nestedDir = repo.dir("docs/guides")
		nestedDir.writeFile("start.md", "Guide v1\n")
		repo.gitInitAndCommit("init nested repo", branch = "main")

		val views = spaceParent.dir("my views root")
		val pwdCapture = spaceParent / "hook pwd capture.txt"

		// Run `view-clone clone` from the nested subdirectory (no --target passed: inferred from $PWD via -PviewCallerDir).
		val cloneOut = runCommandOrFail(
			dir = nestedDir,
			command = listOf(
				cli.absolutePath, "clone",
				"--session", "nested-sess",
				"--batches", "slot-1,slot-2",
				"--views-root", views.absolutePath,
				"--verify-cmd", "printf '%s|%s|%s\n' \"\$PWD\" \"\$GIT_VIEW_SLOT\" \"\$GIT_VIEW_WORKDIR\" > \"${pwdCapture.absolutePath}\"",
				"--offline"
			),
			label = "view-clone clone"
		)
		assertTrue(cloneOut.contains("View session ready"), cloneOut)

		val sessionDir = views / "nested-sess"
		val manifest = WorktreeSessionManifest.read(sessionDir)
		assertEquals(repo.canonicalFile, manifest.targetRepo)
		assertEquals("docs/guides", manifest.subpath)

		val slot1 = manifest.slot("slot-1")
		GitRepo(slot1.path).commitFile("docs/guides/extra.md", "New guide\n", "add guide")

		// Run `view-clone verify` from INSIDE slot-1 without --session or --batch -> auto-detects session AND defaults --batch to slot-1.
		runCommandOrFail(
			dir = slot1.path / "docs/guides",
			command = listOf(cli.absolutePath, "verify", "--views-root", views.absolutePath, "--offline"),
			label = "view-clone verify from slot"
		)
		val expectedWorkDir = (slot1.path / "docs/guides").canonicalPath
		assertEquals("$expectedWorkDir|slot-1|$expectedWorkDir", pwdCapture.readUtf8().trim())
		val afterSlot1Verify = WorktreeSessionManifest.read(sessionDir)
		assertEquals(GitRepo(slot1.path).requireHeadSha(), afterSlot1Verify.slot("slot-1").singleVerifiedCommit())
		assertNull(afterSlot1Verify.slot("slot-2").singleVerifiedCommit(), "Only slot-1 should be verified when invoked inside slot-1")

		// Run `view-clone status` from INSIDE slot-1 -> defaults to slot-1.
		val slotStatusOut = runCommandOrFail(
			dir = slot1.path,
			command = listOf(cli.absolutePath, "status", "--views-root", views.absolutePath, "--offline"),
			label = "view-clone status from slot"
		)
		assertTrue(slotStatusOut.contains("Slot: slot-1 [VERIFIED]"), slotStatusOut)
		assertFalse(slotStatusOut.contains("Slot: slot-2"), slotStatusOut)

		// Run `view-clone merge` from INSIDE targetRepo without --session or --target -> auto-resolves the single active session.
		runCommandOrFail(
			dir = repo,
			command = listOf(cli.absolutePath, "merge", "--views-root", views.absolutePath, "--offline"),
			label = "view-clone merge from repo"
		)
		assertTrue((repo / "docs/guides/extra.md").isFile)
		assertFalse(sessionDir.exists())
	}

	@Test
	fun `multi-repo plain directory creates aligned worktrees, syncs upstream changes, verifies, and merges atomically`() {
		val folder = root.dir("multi-folder")
		val docsRepo = folder.dir("docs-repo").apply { writeFile("guide.md", "v1\n") }
		val assetsRepo = folder.dir("assets-repo").apply { writeFile("palette.txt", "blue\n") }
		val docsGit = docsRepo.gitInitAndCommit("init docs", branch = "main")
		val assetsGit = assetsRepo.gitInitAndCommit("init assets", branch = "main")

		val views = root.dir("views-multi")
		val proj = hostProject()
		proj.regTask<ViewCloneTask>("viewCloneMulti") {
			target.set(folder.absolutePath)
			session.set("multi-sess")
			batches.set("slot-a,slot-b")
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		val sessionDir = views / "multi-sess"
		val manifest = WorktreeSessionManifest.read(sessionDir)
		assertTrue(manifest.multiRepo)
		assertEquals(listOf("assets-repo", "docs-repo"), manifest.repos.map { it.name })

		val slotADocs = manifest.slot("slot-a").path / "docs-repo"
		val slotAAssets = manifest.slot("slot-a").path / "assets-repo"
		val slotBAssets = manifest.slot("slot-b").path / "assets-repo"
		assertTrue(slotADocs.isDirectory && slotAAssets.isDirectory && slotBAssets.isDirectory)

		GitRepo(slotADocs).commitFile("chapter1.md", "Chapter 1\n", "slot-a docs")
		GitRepo(slotAAssets).commitFile("icon1.svg", "<svg/>\n", "slot-a assets")
		GitRepo(slotBAssets).commitFile("icon2.svg", "<svg/>\n", "slot-b assets")

		// Advance upstream base branch on docs-repo and sync all slots.
		docsGit.commitFile("upstream.md", "Upstream note\n", "upstream docs commit")
		proj.regTask<ViewSyncTask>("viewSyncMulti") {
			session.set("multi-sess")
			viewsRoot.set(views.absolutePath)
		}.sync()
		assertTrue((slotADocs / "upstream.md").isFile)
		assertTrue((manifest.slot("slot-b").path / "docs-repo/upstream.md").isFile)

		// Verify all slots across both repos.
		proj.regTask<ViewVerifyTask>("viewVerifyMulti") {
			session.set("multi-sess")
			viewsRoot.set(views.absolutePath)
		}.verifyView()
		val verified = WorktreeSessionManifest.read(sessionDir)
		assertEquals(GitRepo(slotADocs).requireHeadSha(), verified.slot("slot-a").verifiedCommits["docs-repo"])
		assertEquals(GitRepo(slotAAssets).requireHeadSha(), verified.slot("slot-a").verifiedCommits["assets-repo"])

		// Merge both slots atomically back into main across both repos.
		proj.regTask<ViewMergeTask>("viewMergeMulti") {
			session.set("multi-sess")
			viewsRoot.set(views.absolutePath)
		}.mergeView()

		assertTrue((docsRepo / "chapter1.md").isFile)
		assertTrue((assetsRepo / "icon1.svg").isFile)
		assertTrue((assetsRepo / "icon2.svg").isFile)
		assertTrue(docsGit.isClean() && assetsGit.isClean())
		assertFalse(sessionDir.exists())
		assertFalse(docsGit.branchExists("view/multi-sess/slot-a"))
		assertFalse(assetsGit.branchExists("view/multi-sess/slot-b"))
	}

	@Test
	fun `up-front branch validation, dirty-tree guards, and mid-session conflict recovery work cleanly`() {
		val repo = root.dir("guards-repo")
		repo.writeFile("shared.txt", "base\n")
		val repoGit = repo.gitInitAndCommit("init guards repo", branch = "main")
		val initialSha = repoGit.requireHeadSha()
		repoGit.run("tag", "v1.0")

		val views = root.dir("views-guards")
		val proj = hostProject()

		// Non-branch --base (tag and raw SHA) must fail fast at viewClone time.
		val tagErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewCloneTask>("cloneTagBase") {
				target.set(repo.absolutePath)
				session.set("bad-tag")
				base.set("v1.0")
				viewsRoot.set(views.absolutePath)
			}.cloneView()
		}
		assertTrue(tagErr.message!!.contains("refs/heads/v1.0"), tagErr.message)

		val shaErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewCloneTask>("cloneShaBase") {
				target.set(repo.absolutePath)
				session.set("bad-sha")
				base.set(initialSha)
				viewsRoot.set(views.absolutePath)
			}.cloneView()
		}
		assertTrue(shaErr.message!!.contains("not a local branch"), shaErr.message)

		// Detached HEAD without explicit local branch must fail fast at viewClone time.
		repoGit.run("checkout", "--detach", initialSha)
		val detachedErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewCloneTask>("cloneDetached") {
				target.set(repo.absolutePath)
				session.set("bad-detached")
				viewsRoot.set(views.absolutePath)
			}.cloneView()
		}
		assertTrue(detachedErr.message!!.contains("detached HEAD"), detachedErr.message)
		repoGit.run("checkout", "main")

		// Create 3 slots and check dirty-tree guard on verify + conflict halt/resume on merge.
		proj.regTask<ViewCloneTask>("cloneThree") {
			target.set(repo.absolutePath)
			session.set("conflict-sess")
			count.set("3")
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		val sessionDir = views / "conflict-sess"
		val manifest = WorktreeSessionManifest.read(sessionDir)

		(manifest.slot("batch-1").path / "untracked.tmp").writeUtf8("dirty\n")
		val dirtyErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewVerifyTask>("verifyDirty") {
				session.set("conflict-sess")
				batch.set("batch-1")
				viewsRoot.set(views.absolutePath)
			}.verifyView()
		}
		assertTrue(dirtyErr.message!!.contains("dirty working tree"), dirtyErr.message)
		(manifest.slot("batch-1").path / "untracked.tmp").delete()

		GitRepo(manifest.slot("batch-1").path).commitFile("shared.txt", "from-batch-1\n", "batch-1 edit")
		GitRepo(manifest.slot("batch-2").path).commitFile("shared.txt", "from-batch-2\n", "batch-2 conflict")
		GitRepo(manifest.slot("batch-3").path).commitFile("independent.txt", "from-batch-3\n", "batch-3 edit")

		val mergeErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewMergeTask>("mergeConflict") {
				session.set("conflict-sess")
				viewsRoot.set(views.absolutePath)
			}.mergeView()
		}
		assertTrue(mergeErr.message!!.contains("batch-2"), mergeErr.message)
		assertTrue(mergeErr.message!!.contains("shared.txt"), mergeErr.message)
		assertTrue(mergeErr.message!!.contains("git -C ${manifest.slot("batch-2").path.absolutePath} merge main"), mergeErr.message)

		assertTrue(repoGit.isClean())
		assertEquals("from-batch-1\n", (repo / "shared.txt").readUtf8())
		assertFalse(manifest.slot("batch-1").path.exists())
		assertTrue(manifest.slot("batch-2").path.isDirectory)
		assertTrue(manifest.slot("batch-3").path.isDirectory)

		// Resolve batch-2 and resume merge cleanly.
		val b2Git = GitRepo(manifest.slot("batch-2").path)
		runCatching { b2Git.run("merge", "main") }
		(manifest.slot("batch-2").path / "shared.txt").writeUtf8("merged-1-and-2\n")
		b2Git.run("add", "shared.txt")
		b2Git.run("commit", "--no-edit")

		proj.regTask<ViewMergeTask>("mergeResume") {
			session.set("conflict-sess")
			viewsRoot.set(views.absolutePath)
		}.mergeView()

		assertEquals("merged-1-and-2\n", (repo / "shared.txt").readUtf8())
		assertEquals("from-batch-3\n", (repo / "independent.txt").readUtf8())
		assertFalse(sessionDir.exists())
	}

	@Test
	fun `opt-in hooks run externally, skip re-verifying clean HEAD, reject dirty verify hooks, and support pre-merge staging`() {
		val repo = root.dir("hooks-repo")
		repo.writeFile("canonical.txt", "base-line\n")
		val repoGit = repo.gitInitAndCommit("init hooks repo", branch = "main")
		val verifyCounter = root / "verify-count.log"

		// External pre-merge command demonstrating tool-specific shard folding purely outside `parent`.
		val preMergeScript = (root / "external-fold.sh").apply {
			writeUtf8(
				"""
				#!/bin/sh
				set -eu
				for f in shard-*.txt; do
					[ -f "${'$'}f" ] || continue
					cat "${'$'}f" >> canonical.txt
					git rm -f "${'$'}f" >/dev/null
				done
				sort -u canonical.txt -o canonical.txt
				git add canonical.txt
				""".trimIndent() + "\n"
			)
			setExecutable(true)
		}

		// Configure uncommitted local hook under <gitCommonDir>/gitview.properties (leaves repo tracked tree 100% untouched).
		val commonDir = GitRepo.resolveGitDirs(repo)!!.second
		writeStandardPropertiesFile(
			commonDir / GitViewHookConfig.FILE_LOCAL_HOOKS,
			mapOf("verify.command" to "echo \"\$GIT_VIEW_SLOT\" >> \"${verifyCounter.absolutePath}\"")
		)

		val views = root.dir("views-hooks")
		val proj = hostProject()
		proj.regTask<ViewCloneTask>("cloneHooks") {
			target.set(repo.absolutePath)
			session.set("hook-sess")
			batches.set("s1,s2")
			preMergeCmd.set(preMergeScript.absolutePath)
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		val sessionDir = views / "hook-sess"
		val manifest = WorktreeSessionManifest.read(sessionDir)

		GitRepo(manifest.slot("s1").path).commitFile("shard-1.txt", "zeta\nalpha\n", "s1 shard")
		GitRepo(manifest.slot("s2").path).commitFile("shard-2.txt", "beta\nalpha\n", "s2 shard")

		// A verify hook that creates an untracked file inside the worktree must fail loudly.
		val dirtyHookErr = assertThrows(GradleException::class.java) {
			proj.regTask<ViewVerifyTask>("verifyDirtyHook") {
				session.set("hook-sess")
				batch.set("s1")
				verifyCmd.set("echo junk > leftover.tmp")
				viewsRoot.set(views.absolutePath)
			}.verifyView()
		}
		assertTrue(dirtyHookErr.message!!.contains("dirtied worktree"), dirtyHookErr.message)
		(manifest.slot("s1").path / "leftover.tmp").delete()

		// Clean verify runs the local hook from <gitCommonDir>/gitview.properties for both slots.
		proj.regTask<ViewVerifyTask>("verifyHooksClean") {
			session.set("hook-sess")
			viewsRoot.set(views.absolutePath)
		}.verifyView()
		assertEquals(listOf("s1", "s2"), verifyCounter.readUtf8Lines())

		// viewMerge --verify skips re-running verify hook because both clean slots are already at verifiedCommit,
		// and executes the external pre-merge script to fold shards into canonical.txt inside each merge commit.
		proj.regTask<ViewMergeTask>("mergeHooks") {
			session.set("hook-sess")
			verify.set(true)
			viewsRoot.set(views.absolutePath)
		}.mergeView()

		assertEquals(listOf("s1", "s2"), verifyCounter.readUtf8Lines(), "viewMerge --verify must skip re-verifying clean slots already verified at HEAD")
		assertEquals(listOf("alpha", "base-line", "beta", "zeta"), (repo / "canonical.txt").readUtf8Lines())
		assertFalse((repo / "shard-1.txt").exists())
		assertFalse((repo / "shard-2.txt").exists())
		assertTrue(repoGit.isClean())
		assertFalse(sessionDir.exists())
	}

	@Test
	fun `standard properties writer round-trips Windows paths, colons, spaces, hashes, equals, and Unicode as ASCII`() {
		val propsFile = root / "roundtrip.properties"
		val original = linkedMapOf(
			"targetDir" to """C:\Users\Jane Doe\work:1#tag=val""",
			"leadingSpace" to "  keep leading spaces",
			"verifyCommand" to """cmd.exe /c "echo a=b:c#d && printf 'x\ny'"""",
			"multiline" to "line1\nline2\tindented",
			"unicodePath" to "/tmp/caf\u00e9/\u65e5\u672c\u8a9e/repo"
		)
		writeStandardPropertiesFile(propsFile, original)
		val rawText = propsFile.readUtf8()
		assertTrue(rawText.all { it.code <= 0x7E }, "Serialized session.properties must remain pure ASCII")
		assertTrue(rawText.contains("\\u00e9"), rawText)
		val loaded = readPropertiesFile(propsFile)
		assertEquals(original, loaded)
	}

	@Test
	fun `GitViewLifecycleHook SPI fires lifecycle callbacks in deterministic order`() {
		val repo = root.dir("spi-repo").apply { writeFile("note.txt", "hello\n") }
		repo.gitInitAndCommit("init spi repo", branch = "main")
		val events = mutableListOf<String>()
		val hook = object : GitViewLifecycleHook {
			override fun onSlotCreated(context: GitViewHookContext) { events += "created:${context.slot}" }
			override fun onVerify(context: GitViewHookContext) { events += "verify:${context.slot}" }
			override fun onPreMergeCommit(context: GitViewHookContext) { events += "preMerge:${context.slot}" }
			override fun onSlotMerged(context: GitViewHookContext) { events += "merged:${context.slot}" }
			override fun onDestroyed(context: GitViewHookContext) { events += "destroyed:${context.slot}" }
		}

		val views = root.dir("views-spi")
		val logger = hostProject().logger
		val manifest = WorktreeSessionEngine.createSession(
			SessionCloneRequest(viewsRoot = views, targetDir = repo, sessionName = "spi-sess", slots = listOf("s1"), hook = hook),
			logger
		)
		GitRepo(manifest.slot("s1").path).commitFile("note.txt", "updated\n", "update note")
		WorktreeSessionEngine.verifySession(manifest.sessionDir, "s1", null, logger, customHook = hook)
		WorktreeSessionEngine.mergeSession(manifest.sessionDir, "s1", keep = false, dryRun = false, verifyBeforeMerge = false, push = false, verifyCmdOverride = null, preMergeCmdOverride = null, logger = logger, customHook = hook)

		assertEquals(listOf("created:s1", "verify:s1", "preMerge:s1", "merged:s1"), events)
	}

	@Test
	fun `symlinked bin view-clone on PATH uses GIT_VIEW_ROOT default and resolves parent cleanly`() {
		if (GitViewHookConfig.isWindows()) return
		val binOnPath = root.dir("local-bin")
		val symlink = binOnPath / "view-clone"
		java.nio.file.Files.createSymbolicLink(symlink.toPath(), (parentDir() / "bin/view-clone").toPath())

		val repo = root.dir("path-symlink-repo").apply { writeFile("doc.md", "hello\n") }
		repo.gitInitAndCommit("init", branch = "main")
		val envViewsRoot = root.dir("env-views-root")
		val pathEnv = "${binOnPath.absolutePath}${File.pathSeparator}${System.getenv("PATH").orEmpty()}"
		val env = mapOf("PATH" to pathEnv, "GIT_VIEW_ROOT" to envViewsRoot.absolutePath)

		val cloneOut = runCommandOrFail(
			dir = repo,
			command = listOf("sh", "-c", "view-clone clone --session sym-sess --count 1 --offline"),
			env = env,
			label = "symlinked view-clone clone"
		)
		assertTrue(cloneOut.contains("View session ready"), cloneOut)
		val sessionDir = envViewsRoot / "sym-sess"
		assertTrue(WorktreeSessionManifest.isSessionDir(sessionDir))

		GitRepo(WorktreeSessionManifest.read(sessionDir).slot("batch-1").path).commitFile("added.md", "ok\n", "add doc")
		runCommandOrFail(
			dir = repo,
			command = listOf("sh", "-c", "view-clone merge --verify --offline"),
			env = env,
			label = "symlinked view-clone merge"
		)
		assertTrue((repo / "added.md").isFile)
		assertFalse(sessionDir.exists())
	}

	@Test
	fun `unignored in-repo views-root is rejected at clone time while gitignored in-repo views-root succeeds`() {
		val repo = root.dir("in-repo-views")
		repo.writeFile("note.md", "v1\n")
		val repoGit = repo.gitInitAndCommit("init", branch = "main")
		val proj = hostProject()

		val unignoredViews = repo / ".views"
		val err = assertThrows(GradleException::class.java) {
			proj.regTask<ViewCloneTask>("cloneUnignoredViews") {
				target.set(repo.absolutePath)
				session.set("bad-in-repo")
				viewsRoot.set(unignoredViews.absolutePath)
			}.cloneView()
		}
		assertTrue(err.message!!.contains("not ignored by Git"), err.message)
		assertFalse((unignoredViews / "bad-in-repo").exists())

		repoGit.commitFile(".gitignore", ".views/\n", "ignore .views")
		proj.regTask<ViewCloneTask>("cloneIgnoredViews") {
			target.set(repo.absolutePath)
			session.set("ok-in-repo")
			viewsRoot.set(unignoredViews.absolutePath)
		}.cloneView()

		val sessionDir = unignoredViews / "ok-in-repo"
		val slot = WorktreeSessionManifest.read(sessionDir).slot("batch-1")
		GitRepo(slot.path).commitFile("note.md", "v2\n", "update note")

		proj.regTask<ViewVerifyTask>("verifyIgnoredViews") {
			session.set("ok-in-repo")
			viewsRoot.set(unignoredViews.absolutePath)
		}.verifyView()

		proj.regTask<ViewMergeTask>("mergeIgnoredViews") {
			session.set("ok-in-repo")
			viewsRoot.set(unignoredViews.absolutePath)
		}.mergeView()

		assertEquals("v2\n", (repo / "note.md").readUtf8())
		assertFalse(sessionDir.exists())
	}

	@Test
	fun `unborn HEAD repo fails with clear initial-commit message`() {
		val emptyRepo = root.dir("unborn-repo")
		GitRepo(emptyRepo).run("init", "-q", "-b", "main")
		val views = root.dir("views-unborn")
		val err = assertThrows(GradleException::class.java) {
			hostProject().regTask<ViewCloneTask>("cloneUnborn") {
				target.set(emptyRepo.absolutePath)
				session.set("unborn-sess")
				viewsRoot.set(views.absolutePath)
			}.cloneView()
		}
		assertTrue(err.message!!.contains("has no commits yet"), err.message)
		assertFalse(err.message!!.contains("detached HEAD"), err.message)
	}

	@Test
	fun `subpath gitview properties, verify-cmd none bypass, force destroy branch cleanup, colliding repos, and no-arg viewStatus work`() {
		// 1. Subpath .gitview.properties + --verify-cmd=none bypass + extra GIT_VIEW_* env vars.
		val repo = root.dir("subpath-hook-repo")
		val subDir = repo.dir("docs/spec")
		val hookLog = root / "subpath-hook.log"
		repo.writeFile(".gitview.properties", "verify.command=echo ROOT_HOOK >> \"${hookLog.absolutePath}\"\n")
		subDir.writeFile(
			".gitview.properties",
			"verify.command=printf '%s|%s|%s\\n' \"\$GIT_VIEW_REPO\" \"\$GIT_VIEW_BRANCH\" \"\$GIT_VIEW_BASE_BRANCH\" >> \"${hookLog.absolutePath}\"\n"
		)
		val repoGit = repo.gitInitAndCommit("init subpath hooks", branch = "main")

		val views = root.dir("views-polish")
		val proj = hostProject()
		proj.regTask<ViewCloneTask>("cloneSubpathHooks") {
			target.set(subDir.absolutePath)
			session.set("sub-sess")
			batches.set("s1")
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		// Subpath .gitview.properties overrides root .gitview.properties and exposes GIT_VIEW_REPO/BRANCH/BASE_BRANCH.
		proj.regTask<ViewVerifyTask>("verifySubpathHook") {
			session.set("sub-sess")
			viewsRoot.set(views.absolutePath)
		}.verifyView()
		assertEquals(listOf("subpath-hook-repo|view/sub-sess/s1|main"), hookLog.readUtf8Lines())

		// --verify-cmd=none bypasses the file-configured hook for that run.
		proj.regTask<ViewVerifyTask>("verifyBypassNone") {
			session.set("sub-sess")
			verifyCmd.set("none")
			viewsRoot.set(views.absolutePath)
		}.verifyView()
		assertEquals(1, hookLog.readUtf8Lines().size, "--verify-cmd=none must bypass file-configured hook")

		// No-arg viewStatus picks the newest git-session when zero .view.json reactor views exist.
		val noArgStatus = captureStdout {
			proj.regTask<ViewStatusTask>("statusNoArg") {
				viewsRoot.set(views.absolutePath)
			}.status()
		}
		assertTrue(noArgStatus.contains("Session:     sub-sess"), noArgStatus)
		assertTrue(noArgStatus.contains("Slot: s1 [VERIFIED]"), noArgStatus)

		// Add an unmerged commit and verify viewDestroy --force removes both worktree AND unmerged slot branch.
		GitRepo(WorktreeSessionManifest.read(views / "sub-sess").slot("s1").path).commitFile("unmerged.txt", "wip\n", "wip")
		proj.regTask<ViewDestroyTask>("destroyForce") {
			session.set("sub-sess")
			force.set(true)
			viewsRoot.set(views.absolutePath)
		}.destroy()
		assertFalse((views / "sub-sess").exists())
		assertFalse(repoGit.branchExists("view/sub-sess/s1"), "viewDestroy --force must delete unmerged slot branches")

		// 2. Colliding leaf names under --repos disambiguate to relative-path keys and isolate scratchDir per (slot, repo).
		val multiRoot = root.dir("colliding-repos")
		val svcApi = multiRoot.dir("services/api").apply { writeFile("a.txt", "svc\n") }
		val cliApi = multiRoot.dir("clients/api").apply { writeFile("b.txt", "cli\n") }
		svcApi.gitInitAndCommit("init svc api", branch = "main")
		cliApi.gitInitAndCommit("init cli api", branch = "main")

		val scratchLog = root / "multi-scratch.log"
		val multiViews = root.dir("views-colliding")
		proj.regTask<ViewCloneTask>("cloneColliding") {
			target.set(multiRoot.absolutePath)
			session.set("col-sess")
			repos.set("services/api,clients/api")
			batches.set("b1")
			verifyCmd.set("printf '%s|%s\\n' \"\$GIT_VIEW_REPO\" \"\$GIT_VIEW_SCRATCH_DIR\" >> \"${scratchLog.absolutePath}\"")
			viewsRoot.set(multiViews.absolutePath)
		}.cloneView()

		val colManifest = WorktreeSessionManifest.read(multiViews / "col-sess")
		assertEquals(listOf("clients__api", "services__api"), colManifest.repos.map { it.name })
		proj.regTask<ViewVerifyTask>("verifyColliding") {
			session.set("col-sess")
			viewsRoot.set(multiViews.absolutePath)
		}.verifyView()

		val scratchLines = scratchLog.readUtf8Lines()
		assertEquals(2, scratchLines.size)
		val scratchDirs = scratchLines.map { it.substringAfter('|') }.distinct()
		assertEquals(2, scratchDirs.size, "Each repo in a multi-repo slot must get its own isolated GIT_VIEW_SCRATCH_DIR")
		assertTrue(scratchLines.any { it.startsWith("clients__api|") && it.endsWith("/b1/clients__api") }, scratchLines.toString())
		assertTrue(scratchLines.any { it.startsWith("services__api|") && it.endsWith("/b1/services__api") }, scratchLines.toString())
	}

	@Test
	fun `viewDestroy --force cleanly abandons a partially merged session after a conflict`() {
		val repo = root.dir("partial-abandon-repo").apply { writeFile("shared.txt", "base\n") }
		val repoGit = repo.gitInitAndCommit("init", branch = "main")
		val views = root.dir("views-abandon")
		val proj = hostProject()

		proj.regTask<ViewCloneTask>("cloneAbandon") {
			target.set(repo.absolutePath)
			session.set("abandon-sess")
			count.set("3")
			viewsRoot.set(views.absolutePath)
		}.cloneView()

		val sessionDir = views / "abandon-sess"
		val manifest = WorktreeSessionManifest.read(sessionDir)
		GitRepo(manifest.slot("batch-1").path).commitFile("shared.txt", "from-b1\n", "b1 edit")
		GitRepo(manifest.slot("batch-2").path).commitFile("shared.txt", "from-b2\n", "b2 conflict")
		GitRepo(manifest.slot("batch-3").path).commitFile("extra.txt", "from-b3\n", "b3 edit")

		// Partial merge: batch-1 merges and its branch is pruned; batch-2 conflicts and stops merge.
		assertThrows(GradleException::class.java) {
			proj.regTask<ViewMergeTask>("mergeAbandonConflict") {
				session.set("abandon-sess")
				viewsRoot.set(views.absolutePath)
			}.mergeView()
		}
		assertFalse(repoGit.branchExists("view/abandon-sess/batch-1"), "batch-1 branch was already deleted on merge")
		assertTrue(repoGit.branchExists("view/abandon-sess/batch-2"))
		assertTrue(repoGit.branchExists("view/abandon-sess/batch-3"))

		// Abandoning the rest with --force must skip batch-1's deleted branch and remove batch-2, batch-3, and sessionDir.
		proj.regTask<ViewDestroyTask>("destroyAbandonForce") {
			session.set("abandon-sess")
			force.set(true)
			viewsRoot.set(views.absolutePath)
		}.destroy()

		assertFalse(sessionDir.exists())
		assertFalse(repoGit.branchExists("view/abandon-sess/batch-1"))
		assertFalse(repoGit.branchExists("view/abandon-sess/batch-2"))
		assertFalse(repoGit.branchExists("view/abandon-sess/batch-3"))
		assertEquals("from-b1\n", (repo / "shared.txt").readUtf8())
	}
}
