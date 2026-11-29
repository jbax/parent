package org.jbax

import org.gradle.api.*
import org.gradle.testfixtures.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*

class RenderDocsTaskTest {
	@TempDir lateinit var root: File

	private fun setupWorkspace(): Triple<File, File, File> {
		val parent = File(root, "parent").apply { mkdirs() }
		File(parent, "gradle").mkdirs()
		File(parent, "gradle/reactor.properties").writeText("reactor.target.jdk=27\n")
		val modA = File(root, "mod-a").apply { mkdirs() }
		File(modA, "build.gradle.kts").writeText("// mod-a\n")
		val modB = File(root, "mod-b").apply { mkdirs() }
		File(modB, "build.gradle.kts").writeText("// mod-b\n")
		return Triple(parent, modA, modB)
	}

	private fun runRender(parent: File, targetProject: File, props: Map<String, String> = mapOf("reactor.target.jdk" to "27")) {
		val project = ProjectBuilder.builder().withProjectDir(targetProject).build()
		val task = project.tasks.register("render-docs", RenderDocsTask::class.java).get()
		task.projectRootDir.set(targetProject)
		task.reactorRootDir.set(root)
		task.buildRootDir.set(parent)
		task.ignoredDirs.set(reactorIgnoredDirectories)
		task.templatesRelativeDir.set("docs/templates")
		task.outputRelativeDir.set("docs")
		task.docVersion.set("1.2.3")
		task.propertiesMap.set(props)
		task.renderDocs()
	}

	@Test
	fun `renders links snippets classes methods properties and cross-module assets`() {
		val (parent, modA, modB) = setupWorkspace()

		// Java sample in mod-b for cross-module linking & snippet extraction
		val sampleJava = File(modB, "src/main/java/com/example/Demo.java")
		sampleJava.parentFile.mkdirs()
		sampleJava.writeText(
			"""
			package com.example;

			public class Demo {
				public void greet() {
					// ##CODE_START
					String msg = "real"; // ##REWRITE_AS String msg = "hello";
					System.out.println(msg);
					// ##CODE_END
				}
				// ##CLASS_END
			}
			""".trimIndent() + "\n"
		)
		val taggedFile = File(modA, "config/sample.properties")
		taggedFile.parentFile.mkdirs()
		taggedFile.writeText(
			"""
			before=1
			# ##CODE_START:core
			key=value
			# ##CODE_END:core
			after=2
			""".trimIndent() + "\n"
		)
		val img = File(modB, "assets/diagram.png")
		img.parentFile.mkdirs()
		img.writeBytes(byteArrayOf(1, 2, 3, 4))

		val templatesDir = File(modA, "docs/templates").apply { mkdirs() }
		File(templatesDir, "guide.md").writeText("# Guide\n\n## Details, Tips, and `Notes`\n\nSee details.\n")
		File(templatesDir, "README.md").writeText(
			"""
			# Demo Module [version]

			Target JDK: @@PROPERTY(reactor.target.jdk)
			See @@SECTION_LINK(Usage) and @@SECTION_LINK(Views (Worktrees)) and @@SECTION_LINK(guide.md, Details, Tips, and Notes).
			Local link: @@LINK(config/sample.properties, Sample Config)
			Literal syntax: `@@LINK(not-resolved)`
			Cross-module link: @@LINK(mod-b:Demo, Demo Class)

			## Usage

			## Views (Worktrees)

			@@INCLUDE_SNIPPET(config/sample.properties, core)

			@@INCLUDE_METHOD(mod-b:Demo.greet)

			@@INCLUDE_CLASS(mod-b:Demo)

			@@EMBED(mod-b:assets/diagram.png, Architecture)
			""".trimIndent() + "\n"
		)

		runRender(parent, modA)

		val readme = File(modA, "README.md").readText()
		assertTrue(readme.contains("# Demo Module 1.2.3"), readme)
		assertTrue(readme.contains("Target JDK: 27"), readme)
		assertTrue(readme.contains("[Usage](#usage)"), readme)
		assertTrue(readme.contains("[Views (Worktrees)](#views-worktrees)"), readme)
		assertTrue(readme.contains("[Details, Tips, and Notes](docs/guide.md#details-tips-and-notes)"), readme)
		assertTrue(readme.contains("[Sample Config](config/sample.properties)"), readme)
		assertTrue(readme.contains("Literal syntax: `@@LINK(not-resolved)`"), readme)
		assertTrue(readme.contains("[Demo Class](../mod-b/src/main/java/com/example/Demo.java)"), readme)
		assertTrue(readme.contains("```properties\nkey=value\n```"), readme)
		assertTrue(readme.contains("String msg = \"hello\";"), readme)
		assertFalse(readme.contains("real"), readme)
		assertTrue(readme.contains("public class Demo"), readme)
		assertTrue(readme.contains("![Architecture](../mod-b/assets/diagram.png)"), readme)
		assertFalse(File(modA, "docs/resources").exists(), "render-docs must not copy assets into a second folder")
		assertTrue(File(modB, "assets/diagram.png").isFile)
		assertTrue(File(modA, "docs/guide.md").isFile)
	}

	@Test
	fun `reports all validation errors together with available sections, files, modules, and properties`() {
		val (parent, modA, modB) = setupWorkspace()
		val templatesDir = File(modA, "docs/templates").apply { mkdirs() }
		File(modA, "config/sample.properties").apply {
			parentFile.mkdirs()
			writeText("# ##CODE_START:alpha\na=1\n# ##CODE_END:alpha\n")
		}
		File(modB, "src/main/java/com/example/Demo.java").apply {
			parentFile.mkdirs()
			writeText("public class Demo {}\n")
		}
		File(templatesDir, "guide.md").writeText(
			"""
			# Guide Overview

			## Installation Steps

			## Troubleshooting

			See [bad anchor](#missing-local-anchor).
			""".trimIndent() + "\n"
		)
		File(templatesDir, "README.md").writeText(
			"""
			# Demo Title

			## Getting Started

			## Configuration

			Bad file: @@LINK(config/sampl.properties)
			Bad module: @@LINK(nope:Demo)
			Bad same-page section: @@SECTION_LINK(Old Config Title)
			Bad cross-page section: @@SECTION_LINK(guide.md, Old Install Title)
			Bad cross-page file: @@SECTION_LINK(missing-guide.md, Anything)
			Bad property: @@PROPERTY(reactor.target.jdks)
			Bad relative link: [Broken](no/such/file.md)
			Bad relative anchor: [Bad Anchor](docs/guide.md#wrong-slug)
			Bad directive: @@UNKNOWN_DIRECTIVE(foo)

			@@INCLUDE_SNIPPET(config/sample.properties, missing-tag)
			""".trimIndent() + "\n"
		)

		val err = assertThrows(GradleException::class.java) {
			runRender(parent, modA, mapOf("reactor.target.jdk" to "27", "reactor.group" to "com.example"))
		}
		val msg = err.message!!
		assertTrue(msg.contains("render-docs failed with 11 validation error(s):"), msg)
		assertTrue(msg.contains("Could not resolve 'config/sampl.properties'"), msg)
		assertTrue(msg.contains("config/sample.properties"), msg)
		assertTrue(msg.contains("Unknown module 'nope'"), msg)
		assertTrue(msg.contains("Available modules:"), msg)
		assertTrue(msg.contains("mod-b"), msg)
		assertTrue(msg.contains("Section heading 'Old Config Title' not found in README.md"), msg)
		assertTrue(msg.contains("Available sections in README.md:"), msg)
		assertTrue(msg.contains("Getting Started"), msg)
		assertTrue(msg.contains("Configuration"), msg)
		assertTrue(msg.contains("Section heading 'Old Install Title' not found in guide.md"), msg)
		assertTrue(msg.contains("Available sections in guide.md:"), msg)
		assertTrue(msg.contains("Installation Steps"), msg)
		assertTrue(msg.contains("Troubleshooting"), msg)
		assertTrue(msg.contains("Section target file 'missing-guide.md' not found"), msg)
		assertTrue(msg.contains("Available template files:"), msg)
		assertTrue(msg.contains("guide.md"), msg)
		assertTrue(msg.contains("Unknown property 'reactor.target.jdks'"), msg)
		assertTrue(msg.contains("reactor.target.jdk"), msg)
		assertTrue(msg.contains("Broken relative link 'no/such/file.md'"), msg)
		assertTrue(msg.contains("Broken section anchor '#wrong-slug'"), msg)
		assertTrue(msg.contains("#installation-steps (Installation Steps)"), msg)
		assertTrue(msg.contains("Broken section anchor '#missing-local-anchor'"), msg)
		assertTrue(msg.contains("Unknown documentation directive: @@UNKNOWN_DIRECTIVE"), msg)
		assertTrue(msg.contains("Marker '##CODE_START:missing-tag' not found"), msg)
		assertTrue(msg.contains("Available snippet tags:"), msg)
		assertTrue(msg.contains("alpha"), msg)
		assertFalse(File(modA, "README.md").exists(), "failed render-docs must not write partial output")
	}
}
