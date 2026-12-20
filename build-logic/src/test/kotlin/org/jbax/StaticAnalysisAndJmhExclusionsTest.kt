package org.jbax

import org.gradle.testkit.runner.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class StaticAnalysisAndJmhExclusionsTest {
	@TempDir lateinit var root: File

	@Test
	fun `generated class stem discovery and JaCoCo pattern normalization work across formats`() {
		val genDir = root.dir("build/generated/sources/annotationProcessor/java/main")
		genDir.writeFile("com/acme/bench/jmh_generated/MyBench_jmhType.java", "package com.acme.bench.jmh_generated;\npublic class MyBench_jmhType {}\n")
		genDir.writeFile("com/acme/proto/GeneratedMsg.java", "package com.acme.proto;\npublic class GeneratedMsg {}\n")

		val stems = collectGeneratedClassStems(genDir.parentFile.parentFile.parentFile)
		assertEquals(setOf("com/acme/bench/jmh_generated/MyBench_jmhType", "com/acme/proto/GeneratedMsg"), stems)

		assertEquals("com.acme.gen.*", toJacocoAgentExclude("com/acme/gen/**"))
		assertEquals("*.internal.jmh.*Template", toJacocoAgentExclude("**/internal/jmh/*Template.class"))
		assertEquals("com/acme/gen/**", toJacocoReportExclude("com.acme.gen.*"))
		assertEquals("**/internal/jmh/*Template.class", toJacocoReportExclude("**/internal/jmh/*Template.class"))
	}

	@Test
	fun `CPD, SpotBugs, and JaCoCo automatically exclude JMH and generated code and honor per-module reactor properties`() {
		val ws = root.dir("quality-ws")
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
		parentDir.writeMinimalVersionCatalog(framework = "junit")
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile("gradle/reactor.properties", """
			reactor.name=quality-demo
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=..
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/reactor/test.properties", """
			reactor.test.framework=junit
			reactor.test.strict=false
			reactor.test.require-executed=false
		""".trimIndent() + "\n")
		parentDir.writeFile("gradle/reactor/quality.properties", """
			reactor.cpd.enabled=true
			reactor.cpd.min-tokens=15
			reactor.cpd.min-tokens.bench=60
			reactor.cpd.ignore-literals=true
			reactor.cpd.ignore-literals.bench=false
			reactor.cpd.excludes.bench=**/internal/jmh/*Template.java,**/internal/jmh/*Product.java
			reactor.spotbugs.enabled=true
			reactor.spotbugs.excludes.bench=**/internal/jmh/*Template.class
			reactor.jacoco.enabled=true
			reactor.jacoco.enabled.nojac=false
			reactor.jacoco.excludes.bench=com.acme.bench.extra.*
		""".trimIndent() + "\n")

		val benchDir = ws.dir("bench")
		benchDir.writeFile("settings.gradle.kts", "rootProject.name = \"bench\"\n")
		benchDir.writeFile("build.gradle.kts", """
			plugins { id("org.jbax.internal-conventions") }
			val genDir = layout.buildDirectory.dir("generated/sources/custom/java/main")
			sourceSets.named("main") { java.srcDir(genDir) }
			tasks.register("inspectQuality") {
				doLast {
					val cpd = tasks.named("cpdCheck", de.aaschmid.gradle.plugins.cpd.Cpd::class.java).get()
					println("CPD_MIN_TOKENS=" + cpd.minimumTokenCount)
					println("CPD_IGNORE_LITERALS=" + cpd.ignoreLiterals)
					println("CPD_FILES=" + cpd.source.files.map { it.name }.sorted().joinToString(","))
					val testTask = tasks.named("test", Test::class.java).get()
					val jacocoExt = testTask.extensions.findByType(org.gradle.testing.jacoco.plugins.JacocoTaskExtension::class.java)
					println("JACOCO_EXCLUDES=" + jacocoExt?.excludes?.sorted()?.joinToString(","))
					val jacocoReport = tasks.findByName("jacocoTestReport") as? org.gradle.testing.jacoco.tasks.JacocoReport
					println("JACOCO_REPORT_CLASSES=" + jacocoReport?.classDirectories?.asFileTree?.files?.map { it.name }?.sorted()?.joinToString(","))
					val sbMain = tasks.findByName("spotbugsMain") as? com.github.spotbugs.snom.SpotBugsTask
					println("SPOTBUGS_MAIN_CLASSES=" + sbMain?.classes?.asFileTree?.files?.map { it.name }?.sorted()?.joinToString(","))
				}
			}
		""".trimIndent() + "\n")
		benchDir.writeFile("src/main/java/com/acme/bench/KeepMe.java", "package com.acme.bench;\npublic final class KeepMe { public int v() { return 1; } }\n")
		benchDir.writeFile("src/main/java/com/acme/bench/internal/jmh/IntTemplate.java", "package com.acme.bench.internal.jmh;\npublic final class IntTemplate { public int v() { return 2; } }\n")
		benchDir.writeFile("src/main/java/com/acme/bench/jmh_generated/Auto_jmhType.java", "package com.acme.bench.jmh_generated;\npublic final class Auto_jmhType {}\n")
		benchDir.writeFile("src/main/java/com/acme/bench/extra/SkipJacoco.java", "package com.acme.bench.extra;\npublic final class SkipJacoco {}\n")
		benchDir.writeFile("build/generated/sources/custom/java/main/com/acme/bench/GenAuto.java", "package com.acme.bench;\npublic final class GenAuto { public static class Nested {} }\n")
		benchDir.writeFile("src/jmh/java/com/acme/bench/SampleBench.java", "package com.acme.bench;\npublic class SampleBench {}\n")
		benchDir.writeFile("src/test/java/com/acme/bench/KeepMeTest.java", "package com.acme.bench;\nimport org.junit.jupiter.api.Test;\npublic class KeepMeTest { @Test void ok() { new KeepMe().v(); } }\n")

		val noJacDir = ws.dir("nojac")
		noJacDir.writeFile("settings.gradle.kts", "rootProject.name = \"nojac\"\n")
		noJacDir.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		noJacDir.writeFile("src/main/java/com/acme/nojac/App.java", "package com.acme.nojac;\npublic final class App { public int v() { return 1; } }\n")
		noJacDir.writeFile("src/test/java/com/acme/nojac/AppTest.java", "package com.acme.nojac;\nimport org.junit.jupiter.api.Test;\npublic class AppTest { @Test void ok() { new App().v(); } }\n")

		// 1. Verify CPD settings & exclusions, SpotBugs exclusions, and JaCoCo agent/report exclusions on :bench.
		val inspectOut = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":bench:compileJava", ":bench:inspectQuality", "-Preactor.view=bench", "--dry-run")
			.build()
		assertNotNull(inspectOut)

		val runInspect = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":bench:compileJava", ":bench:spotbugsJmh", ":bench:inspectQuality", ":bench:jacocoTestReport", "-Preactor.view=bench")
			.build()
		assertEquals(TaskOutcome.SKIPPED, runInspect.task(":bench:spotbugsJmh")?.outcome, "spotbugsJmh must always be skipped")
		assertTrue(runInspect.output.contains("CPD_MIN_TOKENS=60"), runInspect.output)
		assertTrue(runInspect.output.contains("CPD_IGNORE_LITERALS=false"), runInspect.output)
		assertTrue(runInspect.output.contains("CPD_FILES=KeepMe.java,SkipJacoco.java"), runInspect.output)
		assertTrue(runInspect.output.contains("JACOCO_EXCLUDES=*.jmh_generated.*,*_jmhType*,com.acme.bench.extra.*,org.openjdk.jmh.*"), runInspect.output)
		assertTrue(runInspect.output.contains("JACOCO_REPORT_CLASSES=IntTemplate.class,KeepMe.class"), runInspect.output)
		assertTrue(runInspect.output.contains("SPOTBUGS_MAIN_CLASSES=KeepMe.class,SkipJacoco.class"), runInspect.output)

		// 2. Verify reactor.jacoco.enabled.nojac=false disables JaCoCo on :nojac even when jacocoTestReport is requested.
		val noJacRun = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":nojac:test", ":nojac:jacocoTestReport", "--configuration-cache", "-Preactor.view=nojac")
			.build()
		assertEquals(TaskOutcome.SKIPPED, noJacRun.task(":nojac:jacocoTestReport")?.outcome)
		assertFalse(File(noJacDir, "build/jacoco/test.exec").exists(), "JaCoCo agent must stay disabled when reactor.jacoco.enabled.<mod>=false")

		// 3. Verify Configuration Cache reuse on a second run with JaCoCo + SpotBugs exclusions active.
		val ccRun1 = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":bench:test", ":bench:jacocoTestReport", "--configuration-cache", "-Preactor.view=bench")
			.build()
		assertEquals(TaskOutcome.SUCCESS, ccRun1.task(":bench:jacocoTestReport")?.outcome)
		assertTrue(File(benchDir, "build/jacoco/test.exec").exists())

		val ccRun2 = GradleRunner.create()
			.withProjectDir(parentDir)
			.withPluginClasspath()
			.withArguments(":bench:test", ":bench:jacocoTestReport", "--configuration-cache", "-Preactor.view=bench")
			.build()
		assertTrue(ccRun2.output.contains("Reusing configuration cache."), ccRun2.output)
	}
}
