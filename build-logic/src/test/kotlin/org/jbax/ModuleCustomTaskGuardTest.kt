package org.jbax

import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

/// Tests `reactor.module.forbid-custom-tasks` and per-module `reactor.module.allow-custom-tasks.<module>` enforcement.
class ModuleCustomTaskGuardTest {
	@TempDir lateinit var tempDir: File

	@Test
	fun `scanner detects all custom task registration styles and ignores comments, strings, and task configuration`() {
		val dir = tempDir.dir("scan")
		dir.writeLines(
			"extra.gradle.kts",
			"""
			tasks.register("fromAppliedScript") { doLast {} }
			"""
		)
		val eagerApi = "tasks" + ".create"
		val buildFile = dir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			apply(plugin = "java")
			// tasks.register("commentedLine") {}
			/*
			 * $eagerApi("commentedBlock") {}
			 * /* nested tasks.register("nestedComment") {} */
			 */
			val sample = "tasks.register(\"inString\") https://example.com"
			val raw = ${"\"\"\""}$eagerApi("inTripleString")${"\"\"\""}
			tasks.named("jar") { doLast { println(sample) } }
			tasks.withType<Test>().configureEach { maxParallelForks = 2 }
			tasks.register("directReg") {}
			tasks.register<Copy>("typedReg") {}
			$eagerApi("eagerCreate") {}
			tasks.maybeCreate("maybeTask")
			tasks.replace("replacedTask")
			val delegatedReg by tasks.registering(Copy::class) {}
			val typedDelegate: org.gradle.api.tasks.TaskProvider<Copy> by tasks.creating(Copy::class) {}
			task("legacyTask") {}
			tasks {
				named("test") { doLast { println("ok") } }
				register("insideTasksBlock") {}
				val blockDelegate by registering {}
			}
			val dynName = "computed"
			tasks.register(dynName) {}
			apply(from = "extra.gradle.kts")
			"""
		)
		val found = findDeclaredCustomTasks(buildFile)
		assertEquals(
			listOf(
				"directReg",
				"typedReg",
				"eagerCreate",
				"maybeTask",
				"replacedTask",
				"delegatedReg",
				"typedDelegate",
				"legacyTask",
				"insideTasksBlock",
				"blockDelegate",
				"<dynamic>",
				"fromAppliedScript"
			),
			found
		)
	}

	@Test
	fun `ReactorConfig parses per-module allow-custom-tasks overrides`() {
		val config = ReactorConfig(
			values = mapOf(
				ReactorConfig.KEY_MODULE_FORBID_CUSTOM_TASKS to "true",
				"${ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX}bench" to "goldenScreenshots, extra",
				"${ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX}tools" to "true",
				"${ReactorConfig.KEY_MODULE_ALLOW_CUSTOM_TASKS_PREFIX}strict" to "false"
			)
		)
		assertEquals(emptySet<String>(), config.allowedCustomTasks("plain"))
		assertEquals(setOf("goldenScreenshots", "extra"), config.allowedCustomTasks("bench"))
		assertNull(config.allowedCustomTasks("tools"))
		assertEquals(emptySet<String>(), config.allowedCustomTasks("strict"))
	}

	private fun createGuardReactor(name: String, extraProps: String = ""): File {
		val root = tempDir.dir(name)
		root.writeMinimalVersionCatalog()
		root.writeLines(
			"gradle/reactor.properties",
			"""
			reactor.name=guard-lab
			reactor.group=org.example
			reactor.base.package=org.example
			reactor.modules.dir=modules
			reactor.test.framework=none
			reactor.profiles.file=gradle/profiles.properties
			$extraProps
			"""
		)
		root.writeLines(
			"gradle/profiles.properties",
			"""
			default.reject=clean
			default.lock=true
			"""
		)
		root.writeReactorViewSettings("guard-lab")
		root.writeReactorBuildScript()
		return root
	}

	@Test
	fun `custom task guard defaults off, fails forbidden module tasks when on, honors per-module allowlist, and respects locked profiles`() {
		val offRoot = createGuardReactor("guard-off")
		offRoot.dir("modules/app").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.register("customOne") { doLast {} }
			"""
		)
		runGradle(offRoot, ":app:help").build().assertBuildSuccessful()

		val onRoot = createGuardReactor(
			"guard-on",
			extraProps = """
				reactor.module.forbid-custom-tasks=true
				reactor.module.allow-custom-tasks.allowed=approvedTask
				reactor.module.allow-custom-tasks.tooling=true
			""".trimIndent()
		)
		onRoot.dir("modules/clean").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.named("jar") {}
			"""
		)
		onRoot.dir("modules/allowed").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.register("approvedTask") { doLast {} }
			"""
		)
		onRoot.dir("modules/tooling").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			val dyn = "anything"
			tasks.register(dyn) { doLast {} }
			"""
		)
		val bad = onRoot.dir("modules/bad")
		bad.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.register("sneakyTask") { doLast {} }
			"""
		)
		val badBom = onRoot.dir("modules/bad-bom")
		badBom.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.bom-conventions") }
			tasks.register("bomHack") { doLast {} }
			"""
		)

		runGradle(onRoot, ":clean:help").build().assertBuildSuccessful()
		runGradle(onRoot, ":allowed:help").build().assertBuildSuccessful()
		runGradle(onRoot, ":tooling:help").build().assertBuildSuccessful()

		runGradle(onRoot, ":bad:help").buildAndFail().apply {
			assertOutputContains("Forbidden custom task(s) sneakyTask in :bad")
			assertOutputContains("reactor.module.allow-custom-tasks.bad=sneakyTask")
		}
		runGradle(onRoot, ":bad-bom:help").buildAndFail().assertOutputContains("Forbidden custom task(s) bomHack in :bad-bom")

		// Locked default profile prevents CLI tampering with the guard or allowlist.
		runGradle(onRoot, ":bad:help", "-Preactor.module.forbid-custom-tasks=false").buildAndFail().assertOutputContains(PROFILE_LOCKED_PREFIX)
		runGradle(onRoot, ":bad:help", "-Preactor.module.allow-custom-tasks.bad=true").buildAndFail().assertOutputContains(PROFILE_LOCKED_PREFIX)

		// Adding a second unapproved task to a partially allowed module still fails naming only the unapproved task.
		onRoot.dir("modules/allowed").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			tasks.register("approvedTask") { doLast {} }
			tasks.register("unapprovedExtra") { doLast {} }
			"""
		)
		runGradle(onRoot, ":allowed:help").buildAndFail().apply {
			assertOutputContains("Forbidden custom task(s) unapprovedExtra in :allowed")
			assertFalse(output.contains("Forbidden custom task(s) approvedTask"))
		}
	}
}
