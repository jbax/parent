package org.jbax

import org.gradle.api.*
import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.time.*

class ComposableAndSplitConfigTest {
	@TempDir lateinit var root: File

	private fun workspace(name: String = "workspace"): File =
		root.dir("$name/parent").also { File(it, "gradle").mkdirs() }

	@Test
	fun `profile properties compose transitively across keys and layers`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.name=demo\n")
		parent.writeFile("gradle/reactor/test.properties", "reactor.test.timeout=45s\n")
		parent.writeFile(
			"gradle/profiles.properties",
			"""
			default.reject=clean, build
			quickcheck.run=compile
			quickcheck.reject=clean, javadoc
			""".trimIndent() + "\n"
		)
		parent.writeFile(
			"gradle/profiles.local.properties",
			"""
			default.reject=${'$'}(default.reject), check
			quickcheck.reject=${'$'}(default.reject), other
			cleanup.run=compile
			cleanup.reject=${'$'}(quickcheck.reject),another
			cleanup.reactor.test.timeout=${'$'}(reactor.test.timeout)
			""".trimIndent() + "\n"
		)

		val config = parent.testProject().getReactorConfig()
		val profiles = loadReactorProfiles(parent, config.allValues(), emptyMap(), applyCli = false)

		assertEquals(listOf("clean", "build", "check"), profiles["default"]!!.reject)
		assertEquals(listOf("clean", "build", "check", "other"), profiles["quickcheck"]!!.reject)
		assertEquals(listOf("clean", "build", "check", "other", "another"), profiles["cleanup"]!!.reject)
		assertEquals("45s", profiles["cleanup"]!!.propertyOverrides["reactor.test.timeout"])
	}

	@Test
	fun `self-referencing key across file layers extends the lower layer`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.name=demo\n")
		parent.writeFile("gradle/reactor/test.properties", "reactor.test.jvm-args=-Xmx512m\n")
		parent.writeFile("gradle/reactor/test.local.properties", "reactor.test.jvm-args=${'$'}(reactor.test.jvm-args) -XX:+UseSerialGC\n")
		parent.writeFile("gradle/reactor.local.properties", "reactor.test.jvm-args=${'$'}(reactor.test.jvm-args) -Dlocal=true\n")

		val config = parent.testProject().getReactorConfig()

		assertEquals(listOf("-Xmx512m", "-XX:+UseSerialGC", "-Dlocal=true"), config.resolveTestJvmArgs("mod", "test"))
	}

	@Test
	fun `split reactor category files load, compose, preserve other placeholders, and support defaults and escapes`() {
		val parent = workspace()
		parent.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=demo
			reactor.vendor.url=https://github.com/acme
			reactor.scm.url=${'$'}(reactor.vendor.url)
			reactor.scm.connection=scm:git:${'$'}(reactor.scm.url)
			""".trimIndent() + "\n"
		)
		parent.writeFile(
			"gradle/reactor/version.properties",
			"""
			reactor.version.format.tag={tag}
			reactor.version.initial=${'$'}(reactor.custom.initial:-2.0.0)
			""".trimIndent() + "\n"
		)
		parent.writeFile(
			"gradle/reactor/publish.properties",
			"""
			reactor.secrets.file=~/.acme/${'$'}{ENV}/secrets.properties
			reactor.description.prefix=${'$'}${'$'}(literal)
			""".trimIndent() + "\n"
		)
		parent.writeFile("gradle/reactor/api-catalog.properties", "reactor.api-catalog.dir=docs/api\n")

		val config = parent.testProject().getReactorConfig()

		assertEquals("https://github.com/acme", config["reactor.scm.url"])
		assertEquals("scm:git:https://github.com/acme", config["reactor.scm.connection"])
		assertEquals("{tag}", config["reactor.version.format.tag"])
		assertEquals("2.0.0", config["reactor.version.initial"])
		assertEquals("~/.acme/\${ENV}/secrets.properties", config["reactor.secrets.file"])
		assertEquals("\$(literal)", config["reactor.description.prefix"])
		assertEquals("docs/api", config["reactor.api-catalog.dir"])
	}

	@Test
	fun `unknown property reference and circular references fail fast`() {
		val missing = workspace("missing")
		missing.writeFile("gradle/reactor.properties", "reactor.scm.url=${'$'}(reactor.does.not.exist)\n")
		val missingErr = assertThrows<GradleException> { missing.testProject().getReactorConfig() }
		assertTrue(missingErr.message.orEmpty().contains("Unknown property reference"), missingErr.message)
		assertTrue(missingErr.message.orEmpty().contains("reactor.scm.url"), missingErr.message)

		val selfCycle = workspace("self-cycle")
		selfCycle.writeFile("gradle/reactor.properties", "reactor.name=${'$'}(reactor.name)\n")
		val selfErr = assertThrows<GradleException> { selfCycle.testProject().getReactorConfig() }
		assertTrue(selfErr.message.orEmpty().contains("Circular property reference"), selfErr.message)

		val mutualCycle = workspace("mutual-cycle")
		mutualCycle.writeFile(
			"gradle/profiles.properties",
			"""
			a.reject=${'$'}(b.reject)
			b.reject=${'$'}(a.reject)
			""".trimIndent() + "\n"
		)
		val mutualErr = assertThrows<GradleException> { loadReactorProfiles(mutualCycle) }
		assertTrue(mutualErr.message.orEmpty().contains("Circular property reference"), mutualErr.message)
	}

	@Test
	fun `locked profile forbids CLI tampering on transitively referenced keys`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.name=demo\n")
		parent.writeFile("gradle/reactor/test.properties", "reactor.test.timeout=20s\n")
		parent.writeFile(
			"gradle/profiles.properties",
			"""
			default.reject=clean, build
			quickcheck.run=compile
			quickcheck.reject=${'$'}(default.reject), javadoc
			quickcheck.reactor.test.timeout=${'$'}(reactor.test.timeout)
			quickcheck.lock=true
			""".trimIndent() + "\n"
		)

		val config = parent.testProject().getReactorConfig()
		val profileErr = assertThrows<GradleException> {
			loadReactorProfiles(parent, config.allValues(), mapOf("default.reject" to ""))
		}
		assertTrue(profileErr.message.orEmpty().startsWith(PROFILE_LOCKED_PREFIX), profileErr.message)

		val project = parent.testProject()
		project.gradle.startParameter.setTaskNames(listOf("quickcheck"))
		project.gradle.startParameter.projectProperties = mapOf("reactor.test.timeout" to "99m")
		val reactorErr = assertThrows<GradleException> { project.getReactorConfig() }
		assertTrue(reactorErr.message.orEmpty().startsWith(PROFILE_LOCKED_PREFIX), reactorErr.message)
	}

	@Test
	fun `duplicate key across sibling tracked reactor category files fails fast`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.test.timeout=5m\n")
		parent.writeFile("gradle/reactor/test.properties", "reactor.test.timeout=10m\n")

		val err = assertThrows<GradleException> { parent.testProject().getReactorConfig() }
		val msg = err.message.orEmpty()
		assertTrue(msg.contains("Duplicate reactor property 'reactor.test.timeout'"), msg)
		assertTrue(msg.contains("reactor.properties"), msg)
		assertTrue(msg.contains("test.properties"), msg)
	}

	@Test
	fun `nested build inherits parent gradle reactor category files and can override them`() {
		val parent = root.dir("ws/parent")
		File(parent, "build-logic").mkdirs()
		parent.writeFile("gradle/reactor.properties", "reactor.name=root\nreactor.group=com.acme\n")
		parent.writeFile("gradle/reactor/test.properties", "reactor.test.timeout=5m\nreactor.test.strict=true\n")

		val nested = root.dir("ws/nested")
		nested.writeFile("gradle/reactor/test.properties", "reactor.test.timeout=2m\n")

		val config = nested.testProject().getReactorConfig()
		assertEquals("com.acme", config["reactor.group"])
		assertEquals(Duration.ofMinutes(2), config.resolveTestTimeout("sub", "test"))
		assertTrue(config.boolean(ReactorConfig.KEY_TEST_STRICT))
	}

	@Test
	fun `adding a new file in gradle reactor directory invalidates cached reactor config`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.name=demo\n")
		val project = parent.testProject()
		assertNull(project.getReactorConfig()["reactor.api-catalog.dir"])

		parent.writeFile("gradle/reactor/api-catalog.properties", "reactor.api-catalog.dir=docs/api\n")
		assertEquals("docs/api", project.getReactorConfig()["reactor.api-catalog.dir"])
	}

	@Test
	fun `TestKit build enforces composed profile reject chain and split category files`() {
		val ws = root.dir("testkit-ws")
		val parentDir = ws.dir("parent")
		parentDir.writeFile("settings.gradle.kts", """
			pluginManagement {
				repositories { gradlePluginPortal(); mavenCentral() }
			}
			plugins {
				id("org.jbax.shared-catalogs")
				id("org.jbax.reactor-view")
			}
		""".trimIndent() + "\n")
		parentDir.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.reactor-conventions\") }\n")
		parentDir.writeFile("gradle/libs.versions.toml", "[versions]\njava = \"27\"\n")
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile("gradle/reactor.properties", """
			reactor.name=demo
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=..
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/reactor/test.properties", """
			reactor.test.framework=none
			reactor.test.timeout=30s
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/profiles.properties", """
			default.reject=clean
			quickcheck.run=compile
			quickcheck.reject=${'$'}(default.reject), javadoc
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/profiles.local.properties", """
			cleanup.run=compile
			cleanup.reject=${'$'}(quickcheck.reject), jar
		""".trimIndent() + "\n")

		val modDir = ws.dir("mod")
		modDir.writeFile("settings.gradle.kts", "rootProject.name = \"mod\"\n")
		modDir.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		modDir.writeFile("src/main/java/com/acme/mod/Demo.java", "package com.acme.mod;\npublic final class Demo {}\n")

		val ok = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":mod:cleanup")
			.build()
		assertEquals(TaskOutcome.SUCCESS, ok.task(":mod:cleanup")?.outcome)

		val rejected = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":mod:cleanup", ":mod:javadoc")
			.buildAndFail()
		assertTrue(rejected.output.contains("javadoc"), rejected.output)

		val rejectedJar = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":mod:cleanup", ":mod:jar")
			.buildAndFail()
		assertTrue(rejectedJar.output.contains("jar"), rejectedJar.output)
	}

	@Test
	fun `profile CSV negation removes inherited items after composition`() {
		val parent = workspace()
		parent.writeFile("gradle/reactor.properties", "reactor.name=demo\n")
		parent.writeFile(
			"gradle/profiles.properties",
			"""
			default.reject=clean, build, --exclude-task
			cleanup.run=compile
			cleanup.reject=${'$'}(default.reject), jar
			overhaul.run=compile
			overhaul.reject=${'$'}(cleanup.reject), overhaulStyleGate, !--exclude-task
			""".trimIndent() + "\n"
		)

		val profiles = loadReactorProfiles(parent, emptyMap(), emptyMap(), applyCli = false)

		assertEquals(listOf("clean", "build", "--exclude-task", "jar"), profiles["cleanup"]!!.reject)
		assertEquals(listOf("clean", "build", "jar", "overhaulStyleGate"), profiles["overhaul"]!!.reject)
	}

	@Test
	fun `IntelliJ test and main runs are exempted from locked default profile while CLI runs stay enforced`() {
		val ijInit = File(root, "ijInit1.gradle").apply {
			writeText("// Copyright 2000-2026 JetBrains s.r.o.\n// com.intellij.gradle.toolingExtension\n")
		}
		val fakeInit = File(root, "custom.gradle").apply {
			writeText("// not an intellij script\n")
		}

		assertTrue(isIdeRunOrTestInvocation(listOf(":mod:test", "--tests", "com.acme.FooTest"), listOf(ijInit)))
		assertTrue(isIdeRunOrTestInvocation(listOf(":mod:cleanTest", ":mod:test", "--tests", "com.acme.FooTest"), listOf(ijInit)))
		assertTrue(isIdeRunOrTestInvocation(listOf(":mod:com.acme.Main.main()"), listOf(ijInit)))
		assertFalse(isIdeRunOrTestInvocation(listOf(":mod:test", "--tests", "com.acme.FooTest"), emptyList()))
		assertFalse(isIdeRunOrTestInvocation(listOf(":mod:test", "--tests", "com.acme.FooTest"), listOf(fakeInit)))
		assertFalse(isIdeRunOrTestInvocation(listOf(":mod:build"), listOf(ijInit)))

		val ws = root.dir("ide-test-ws")
		val parentDir = ws.dir("parent")
		parentDir.writeFile("settings.gradle.kts", """
			pluginManagement {
				repositories { gradlePluginPortal(); mavenCentral() }
			}
			plugins {
				id("org.jbax.shared-catalogs")
				id("org.jbax.reactor-view")
			}
		""".trimIndent() + "\n")
		parentDir.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.reactor-conventions\") }\n")
		parentDir.writeFile("gradle/libs.versions.toml", "[versions]\njava = \"27\"\n")
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile("gradle/reactor.properties", """
			reactor.name=demo
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=..
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/reactor/test.properties", "reactor.test.framework=none\n")
		parentDir.writeFile("gradle/profiles.properties", """
			default.reject=cleanTest, test, --tests, build
			default.lock=true
		""".trimIndent() + "\n")

		val modDir = ws.dir("mod")
		modDir.writeFile("settings.gradle.kts", "rootProject.name = \"mod\"\n")
		modDir.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		modDir.writeFile("src/main/java/com/acme/mod/Demo.java", "package com.acme.mod;\npublic final class Demo {}\n")

		val cliRejected = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":mod:cleanTest", ":mod:test")
			.buildAndFail()
		assertTrue(cliRejected.output.contains("rejects task"), cliRejected.output)

		val ideTestOk = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments("--init-script", ijInit.absolutePath, ":mod:cleanTest", ":mod:test")
			.build()
		assertEquals(TaskOutcome.NO_SOURCE, ideTestOk.task(":mod:test")?.outcome)

		val ideBuildRejected = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments("--init-script", ijInit.absolutePath, ":mod:build")
			.buildAndFail()
		assertTrue(ideBuildRejected.output.contains("rejects task"), ideBuildRejected.output)
	}
}
