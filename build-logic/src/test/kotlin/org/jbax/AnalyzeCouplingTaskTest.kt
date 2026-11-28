package org.jbax

import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class CouplingReportTaskTest {
	@TempDir lateinit var root: File

	@Test
	fun `coupling task writes report and viewer data`() {
		val parent = File(root, "parent").apply { mkdirs() }
		val base = File(root, "base").apply { mkdirs() }
		File(base, "src/main/java").mkdirs()
		File(base, "src/main/java/module-info.java").writeText("open module com.example.base {}\n")
		File(base, "src/main/java/Base.java").writeText("package com.example.base;\npublic class Base {}\n")
		val text = File(root, "text").apply { mkdirs() }
		File(text, "src/main/java").mkdirs()
		File(text, "src/main/java/module-info.java").writeText("open module com.example.text { requires com.example.base; }\n")
		File(text, "src/main/java/Text.java").writeText("package com.example.text;\nimport com.example.base.Base;\npublic class Text { Base b; }\n")
		File(text, "build.gradle.kts").writeText("dependencies { implementation(project(\":base\")) }\n")
		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.tasks.register("analyzeCoupling", CouplingReportTask::class.java).get()
		task.rootDir = parent; task.basePackage = "com.example"
		val report = File(root, "report")
		task.outputValue = report.path
		task.analyze()
		assertTrue(File(report, "coupling_summary.txt").isFile)
		assertTrue(File(report, "coupling_data.js").readText().contains("COUPLING_DATA"))
		val viewerHtml = File(report, "coupling_viewer.html").readText()
		assertTrue(viewerHtml.contains("shortModule(title)"))
	}

	@Test
	fun `wildcard imports normalize to fqn and gradle deps normalize without matching external coords`() {
		val parent = File(root, "parent").apply { mkdirs() }
		val base = File(root, "base").apply { mkdirs() }
		File(base, "src/main/java/com/example/base").mkdirs()
		File(base, "src/main/java/module-info.java").writeText("open module com.example.base {}\n")
		File(base, "src/main/java/com/example/base/Shared.java").writeText("package com.example.base;\npublic class Shared {}\n")

		// Consumer A uses wildcard import; Consumer B uses explicit import -> both reference com.example.base.Shared
		val consumerA = File(root, "alpha").apply { mkdirs() }
		File(consumerA, "src/main/java/com/example/alpha").mkdirs()
		File(consumerA, "src/main/java/module-info.java").writeText("open module com.example.alpha { requires com.example.base; }\n")
		File(consumerA, "src/main/java/com/example/alpha/A1.java").writeText("package com.example.alpha;\nimport com.example.base.*;\npublic class A1 { Shared s; }\n")
		File(consumerA, "src/main/java/com/example/alpha/A2.java").writeText("package com.example.alpha;\nimport com.example.base.Shared;\npublic class A2 { Shared s; }\n")
		File(consumerA, "build.gradle.kts").writeText("dependencies { implementation(project(\":base\")) }\n")

		val consumerB = File(root, "beta").apply { mkdirs() }
		File(consumerB, "src/main/java/com/example/beta").mkdirs()
		File(consumerB, "src/main/java/module-info.java").writeText("open module com.example.beta { requires com.example.base; }\n")
		File(consumerB, "src/main/java/com/example/beta/B.java").writeText("package com.example.beta;\nimport com.example.base.Shared;\npublic class B { Shared s; }\n")
		File(consumerB, "build.gradle.kts").writeText("dependencies { implementation(project(\":base\")) }\n")

		// Consumer C has an unused local project(":alpha") dep and an external Maven dep whose artifact happens to be "base"
		val consumerC = File(root, "gamma").apply { mkdirs() }
		File(consumerC, "src/main/java/com/example/gamma").mkdirs()
		File(consumerC, "src/main/java/module-info.java").writeText("open module com.example.gamma {}\n")
		File(consumerC, "src/main/java/com/example/gamma/G.java").writeText("package com.example.gamma;\npublic class G {}\n")
		File(consumerC, "build.gradle.kts").writeText(
			"""
			dependencies {
				implementation(project(":alpha"))
				implementation("org.thirdparty:base:1.2.3")
			}
			""".trimIndent() + "\n"
		)

		val project = ProjectBuilder.builder().withProjectDir(parent).build()
		val task = project.tasks.register("analyzeCouplingParity", CouplingReportTask::class.java).get()
		task.rootDir = parent
		task.modulesDir = root
		task.basePackage = "com.example"
		val report = File(root, "parity-report")
		task.outputValue = report.path
		task.analyze()

		val summary = File(report, "coupling_summary.txt").readText()
		// Wildcard + explicit import of Shared in alpha must count as 1 type usage, not 2
		assertTrue(summary.contains("[1 TYPE USAGE(S)] com.example.alpha -> com.example.base"), summary)
		// Shared is consumed by both alpha and beta -> must NOT appear under <= 1 consumer base exclusivity
		assertFalse(summary.contains("Migrate out: com.example.base.Shared"), summary)
		// Unused gradle implementation(project(":alpha")) reports gradle: implementation
		assertTrue(summary.contains("REMOVE: com.example.alpha [gradle: implementation]"), summary)
		// External Maven dep "org.thirdparty:base:1.2.3" must NOT be flagged as an unused local module dep
		assertFalse(summary.contains("Module 'com.example.gamma':\n    - REMOVE: com.example.base"), summary)
	}
}
