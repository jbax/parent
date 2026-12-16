package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.concurrent.atomic.*

class ReactorPerformanceTest {
	@TempDir lateinit var tempDir: File

	private fun createModule(name: String, buildContent: String = "plugins { id(\"org.jbax.internal-conventions\") }\n"): File =
		File(tempDir, name).apply {
			mkdirs()
			this.buildFile.writeText(buildContent, Charsets.UTF_8)
		}

	@Test
	fun `resolveAutoViewSeeds scopes module-qualified tasks including --tests options`() {
		val modules = mapOf(
			"base" to createModule("base"),
			"strings" to createModule("strings", "dependencies { api(project(\":base\")) }\n")
		)
		fun seeds(vararg tasks: String, excluded: List<String> = emptyList()) =
			resolveAutoViewSeeds(tasks.toList(), excluded, modules, emptyMap())

		assertEquals(listOf("base"), seeds(":base:test"))
		assertEquals(listOf("base"), seeds(":base:quickcheck", "--tests", "org.jbax.base.FooTest", "--tests", "org.jbax.base.BarTest"))
		assertEquals(listOf("base"), seeds(":base:test", "--tests=org.jbax.base.FooTest"))
		assertEquals(listOf("base", "strings"), seeds(":base:test", "--rerun", ":strings:compileJava"))
		assertEquals(listOf("base"), seeds(":base:test", excluded = listOf("javadoc", ":base:spotbugsMain")))
	}

	@Test
	fun `resolveAutoViewSeeds falls back to full reactor for root, unqualified, unknown, IDE sync, cross-excluded, and aggregator builds`() {
		val modules = mapOf(
			"base" to createModule("base"),
			"strings" to createModule("strings", "// mentions subprojects in comment only\ndependencies { api(project(\":base\")) }\n"),
			"scripts" to createModule("scripts", "gradle.projectsEvaluated { rootProject.subprojects.forEach { } }\n")
		)
		fun seeds(vararg tasks: String) = resolveAutoViewSeeds(tasks.toList(), emptyList(), modules, emptyMap())

		assertTrue(seeds().isEmpty())
		assertTrue(seeds("test").isEmpty())
		assertTrue(seeds(":analyzeCoupling").isEmpty())
		assertTrue(seeds(":base:test", "test").isEmpty())
		assertTrue(seeds(":base:test", "--rerun", "test").isEmpty())
		assertTrue(resolveAutoViewSeeds(listOf(":unknown:test"), emptyList(), modules, emptyMap()).isEmpty())
		assertTrue(resolveAutoViewSeeds(listOf(":base:test"), listOf(":strings:test"), modules, emptyMap()).isEmpty())
		assertTrue(resolveAutoViewSeeds(listOf(":base:test"), listOf(":check"), modules, emptyMap()).isEmpty())
		assertTrue(resolveAutoViewSeeds(listOf(":scripts:test"), emptyList(), modules, emptyMap()).isEmpty())
		assertTrue(
			resolveAutoViewSeeds(
				listOf(":base:ijDownloadSources"),
				emptyList(),
				modules,
				mapOf("idea.sync.active" to "true")
			).isEmpty()
		)
		assertEquals(
			listOf("strings"),
			resolveAutoViewSeeds(
				listOf(":strings:test"),
				emptyList(),
				modules,
				mapOf("idea.active" to "true")
			)
		)
	}

	@Test
	fun `reactorViewModules lazy BFS matches cyclic forward dependency closure`() {
		val modules = mapOf(
			"a" to createModule("a", "dependencies { api(project(\":b\")) }\n"),
			"b" to createModule("b", "dependencies { api(project(\":a\")); api(project(\":c\")) }\n"),
			"c" to createModule("c"),
			"unrelated" to createModule("unrelated")
		)

		assertEquals(listOf("a", "b", "c"), reactorViewModules(modules, listOf("a"), dependents = false))
		assertEquals(listOf("c"), reactorViewModules(modules, listOf("c"), dependents = false))
	}

	@Test
	fun `cachedReactorConfig reuses config within a build and invalidates immediately on file or system property change`() {
		File(tempDir, "gradle").mkdirs()
		val propsFile = File(tempDir, "gradle/reactor.properties")
		propsFile.writeText("reactor.name=first\n", Charsets.UTF_8)

		val project = tempDir.testProject()
		val first = project.getReactorConfig()
		val second = project.getReactorConfig()
		assertSame(first, second)
		assertEquals("first", first.value(ReactorConfig.KEY_NAME, ""))

		propsFile.writeText("reactor.name=second-updated\n", Charsets.UTF_8)
		val third = project.getReactorConfig()
		assertEquals("second-updated", third.value(ReactorConfig.KEY_NAME, ""))

		val sysKey = "reactor.test.cache.probe"
		try {
			System.setProperty(sysKey, "from-sys")
			val fourth = project.getReactorConfig()
			assertEquals("from-sys", fourth.value(sysKey, ""))
		} finally {
			System.clearProperty(sysKey)
		}
	}

	@Test
	fun `git version cache eliminates repeat forks and invalidates on commit, amend, tag, force-tag, branch, and worktree changes`() {
		GitRepo.clearVersionCache()
		val repoDir = tempDir.dir("repo")
		File(repoDir, "a.txt").writeText("v1\n", Charsets.UTF_8)
		val setup = repoDir.gitInitAndCommit("initial")

		val forks = AtomicInteger(0)
		val delegate = GitRepo(repoDir)
		fun countingRepo(targetDir: File = repoDir): GitRepo = GitRepo(
			dir = targetDir,
			execRunner = { workDir, cmd ->
				forks.incrementAndGet()
				val proc = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true).start()
				val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText().trim()
				proc.waitFor() to out
			},
			useVersionCache = true
		)

		val cached = countingRepo()
		assertEquals("1", cached.commitDistance())
		assertEquals("main", cached.branch())
		val afterFirst = forks.get()
		assertTrue(afterFirst > 0)

		// Repeat queries on unchanged repo must hit cache with 0 git forks.
		assertEquals("1", cached.commitDistance())
		assertEquals("main", cached.branch())
		assertEquals(afterFirst, forks.get(), "Unchanged repo should not fork git")

		// New commit must invalidate immediately.
		setup.commitFile("b.txt", "v2\n", "second")
		assertEquals("2", cached.commitDistance())
		assertTrue(forks.get() > afterFirst)

		// Same-second commit --amend changes HEAD SHA and must invalidate shortSha.
		val shaBeforeAmend = cached.shortSha()
		File(repoDir, "b.txt").writeText("v2-amended\n", Charsets.UTF_8)
		setup.run("add", ".")
		setup.run("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-q", "--amend", "-m", "second amended")
		val shaAfterAmend = cached.shortSha()
		assertNotEquals(shaBeforeAmend, shaAfterAmend)

		// Creating a tag must invalidate commitDistance and releaseInfo.
		setup.run("tag", "v1.0.0")
		assertEquals("0", cached.commitDistance())
		assertEquals("v1.0.0", cached.releaseInfo("repo", 27, "v{version}").exactTag)

		// Force-moving a tag to parent commit within the same second must invalidate via tag content hash.
		setup.run("tag", "-f", "v1.0.0", "HEAD~1")
		assertEquals("1", cached.commitDistance())
		val infoAfterMove = cached.releaseInfo("repo", 27, "v{version}")
		assertNull(infoAfterMove.exactTag)
		assertEquals(1, infoAfterMove.commitsSinceNearestTag)

		// Packing refs and deleting the tag must invalidate via packed-refs content hash.
		setup.run("pack-refs", "--all")
		setup.run("tag", "-d", "v1.0.0")
		assertEquals("2", cached.commitDistance())

		// Branch switch must invalidate branch().
		setup.run("checkout", "-q", "-b", "feature-x")
		assertEquals("feature-x", cached.branch())

		// Worktree (.git file pointing to gitdir + commondir) must cache and invalidate cleanly.
		val wtDir = File(tempDir, "wt")
		setup.run("worktree", "add", "-q", "-b", "wt-branch", wtDir.absolutePath, "HEAD")
		val wtCached = countingRepo(wtDir)
		assertEquals("wt-branch", wtCached.branch())
		assertEquals("2", wtCached.commitDistance())
		val beforeWtHit = forks.get()
		assertEquals("wt-branch", wtCached.branch())
		assertEquals("2", wtCached.commitDistance())
		assertEquals(beforeWtHit, forks.get(), "Unchanged worktree should hit version cache")

		GitRepo(wtDir).commitFile("c.txt", "v3\n", "wt commit")
		assertEquals("3", wtCached.commitDistance())
		assertTrue(forks.get() > beforeWtHit)
		assertNotNull(delegate.headSha())
	}

	@Test
	fun `isRootOnlyAutoViewInvocation matches root-only infra tasks and root-qualified docs or release tasks only`() {
		assertTrue(isRootOnlyAutoViewInvocation(listOf("checkReactorHealth", "auditBuildSystem"), emptyList(), emptyMap()))
		assertTrue(isRootOnlyAutoViewInvocation(listOf(":render-docs", "--check", "checkReactorHealth"), emptyList(), emptyMap()))
		assertTrue(isRootOnlyAutoViewInvocation(listOf(":prepareRelease", "--patch", "--release-dry-run"), emptyList(), emptyMap()))
		assertTrue(isRootOnlyAutoViewInvocation(listOf("viewClone", "--slug", "demo", "--target", "/tmp/repo", "--verify-cmd", "make test"), emptyList(), emptyMap()))
		assertTrue(isRootOnlyAutoViewInvocation(listOf(":viewList", "--json"), emptyList(), emptyMap()))

		assertFalse(isRootOnlyAutoViewInvocation(emptyList(), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("render-docs", "--check"), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("prepareRelease", "--patch"), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf(":render-docs", "--check", ":app:test"), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("releaseManifest"), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("publicExport", "--module", "base"), emptyList(), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("checkReactorHealth"), listOf(":app:test"), emptyMap()))
		assertFalse(isRootOnlyAutoViewInvocation(listOf("ijDownloadSources"), emptyList(), mapOf("idea.sync.active" to "true")))
	}
}
