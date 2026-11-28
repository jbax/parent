package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class TagBasedVersioningTest {
	@TempDir lateinit var projectDir: File

	private fun fixture(
		tagBased: Boolean = true,
		isOss: Boolean = true,
		extraProps: String = "",
		extraBuild: String = ""
	): GitRepo {
		File(projectDir, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "fixture"
			dependencyResolutionManagement {
				versionCatalogs {
					create("release") {
						version("revision", "1.2.3")
						version("internal-release", "AUTO")
					}
					create("libs") { version("java", "27") }
				}
			}
			""".trimIndent()
		)
		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.versioning-conventions") }
			extra["isOss"] = $isOss
			$extraBuild
			""".trimIndent()
		)
		File(projectDir, "gradle").mkdirs()
		File(projectDir, "gradle/reactor.properties").writeText(
			"reactor.version.tag-based=$tagBased\nreactor.version.initial=1.2.3.0\n$extraProps"
		)
		return projectDir.gitInitAndCommit("initial")
	}

	private fun version(vararg extraArgs: String): String = GradleRunner.create().withProjectDir(projectDir)
		.withArguments(listOf("help", "-PtargetJdk=21") + extraArgs).withPluginClasspath().build().output
		.lineSequence().first { it.contains("fixture (v") }

	@Test
	fun `tag based version is initial dot total without tags`() {
		fixture(tagBased = true)
		val v = version()
		assertTrue(v.contains("fixture (v1.2.3.0.1)"), v)
		assertFalse(v.contains("-dev"), v)
	}

	@Test
	fun `tag based version is exact tag at tagged commit`() {
		fixture(tagBased = true).run("tag", "fixture_jdk21.9.9.9.9")
		val v = version()
		assertTrue(v.contains("fixture (v9.9.9.9)"), v)
	}

	@Test
	fun `tag based version appends numeric commit distance after nearest tag`() {
		val repo = fixture(tagBased = true)
		repo.run("tag", "fixture_jdk21.9.9.9.9")
		repo.commitFile("extra.txt", "next\n", "next")
		val v = version()
		assertTrue(v.contains("fixture (v9.9.9.9.1)"), v)
		assertFalse(v.contains("-dev"), v)
	}

	@Test
	fun `commit count mode counts total commits when no tag exists`() {
		fixture(tagBased = false).commitFile("second.txt", "second\n", "second")
		val v = version()
		assertTrue(v.contains("fixture (v1.2.3.2)"), v)
	}

	@Test
	fun `commit count mode counts commits since latest tag`() {
		val repo = fixture(tagBased = false)
		repo.commitFile("before-tag.txt", "before tag\n", "before tag")
		repo.run("tag", "v1.2.3")
		assertTrue(version().contains("fixture (v1.2.3.0)"))
		repo.commitFile("after-1.txt", "after 1\n", "after 1")
		repo.commitFile("after-2.txt", "after 2\n", "after 2")
		val v = version()
		assertTrue(v.contains("fixture (v1.2.3.2)"), v)
	}

	@Test
	fun `custom version formats control tag, untagged, revision, internal, qualified, and module override`() {
		val repo = fixture(
			tagBased = true,
			extraProps = """
				reactor.version.format.tag={tag}-jdk{jdk}
				reactor.version.format.untagged={tag}-SNAPSHOT+{distance}.{sha}
				reactor.version.format.qualified={base}.{qualifier}
			""".trimIndent() + "\n"
		)
		repo.run("tag", "fixture_jdk21.2.0.0")
		val exact = version()
		assertTrue(exact.contains("fixture (v2.0.0-jdk21)"), exact)

		repo.commitFile("next.txt", "next\n", "next")
		val sha = repo.run("rev-parse", "--short", "HEAD")
		val untagged = version()
		assertTrue(untagged.contains("fixture (v2.0.0-SNAPSHOT+1.$sha)"), untagged)

		val qualified = version("-Preactor.version.qualifier=2611251430")
		assertTrue(qualified.contains("fixture (v2.0.0-SNAPSHOT+1.$sha.2611251430)"), qualified)
	}

	@Test
	fun `custom revision format can use total commits and branch while internal format uses custom tokens`() {
		val repo = fixture(
			tagBased = false,
			extraProps = "reactor.version.format.revision={revision}.{commits}-{branch}\n"
		)
		repo.run("checkout", "-qb", "feature/v2")
		repo.commitFile("a.txt", "a\n", "a")
		repo.run("tag", "v1.2.3")
		repo.commitFile("b.txt", "b\n", "b")
		val v = version()
		assertTrue(v.contains("fixture (v1.2.3.3-feature-v2)"), v)
	}

	@Test
	fun `custom internal format and per-module versionFormat override work`() {
		fixture(
			tagBased = false,
			isOss = false,
			extraProps = "reactor.version.format.internal={module}-{date:yyyy}-r{commits}\n"
		)
		val internal = version()
		assertTrue(Regex("fixture \\(vfixture-\\d{4}-r1\\)").containsMatchIn(internal), internal)

		File(projectDir, "build.gradle.kts").writeText(
			"""
			plugins { id("org.jbax.versioning-conventions") }
			extra["isOss"] = true
			extra["versionFormat"] = "{revision}-custom-{jdk}"
			""".trimIndent()
		)
		val overridden = version()
		assertTrue(overridden.contains("fixture (v1.2.3-custom-21)"), overridden)
	}

	@Test
	fun `unknown version format token fails the build`() {
		fixture(tagBased = false, extraProps = "reactor.version.format.revision={revision}.{bogus}\n")
		val failed = GradleRunner.create().withProjectDir(projectDir)
			.withArguments("help", "-PtargetJdk=21").withPluginClasspath().buildAndFail()
		assertTrue(failed.output.contains("Unknown version format token '{bogus}'"), failed.output)
	}
}
