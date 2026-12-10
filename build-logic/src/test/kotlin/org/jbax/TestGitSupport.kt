package org.jbax

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import groovy.json.*
import org.gradle.testkit.runner.*
import org.junit.jupiter.api.Assertions.*
import java.io.*
import java.util.jar.*

/// Shared Git, filesystem, WireMock, view-manifest, and Gradle TestKit helpers for `build-logic` tests.
internal fun File.dir(relativePath: String): File = File(this, relativePath).apply { mkdirs() }

internal fun File.writeFile(relativePath: String, content: String): File =
	File(this, relativePath).apply { parentFile?.mkdirs(); writeText(content) }

internal fun File.writeLines(relativePath: String, content: String): File =
	writeFile(relativePath, content.trimIndent() + "\n")

internal fun File.writeMinimalVersionCatalog(framework: String = "junit", jacoco: String = "0.8.16") {
	val testEntries = if (framework == "testng") {
		"""
		testng = "7.10.2"

		[libraries]
		testng = { module = "org.testng:testng", version.ref = "testng" }
		""".trimIndent()
	} else {
		"""
		junit = "5.11.4"

		[libraries]
		junit-jupiter = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit" }
		junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher", version = "1.11.4" }
		""".trimIndent()
	}
	writeFile(
		"gradle/libs.versions.toml",
		"[versions]\njava = \"27\"\npmd = \"7.26.0\"\nspotbugs = \"4.9.8\"\njacoco = \"$jacoco\"\n$testEntries\n"
	)
	writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
}

internal fun File.writeFakeWrapper(body: String = "#!/bin/sh\n"): File =
	File(this, "gradlew").apply { writeText(body); setExecutable(true) }

internal fun File.writeEmptyJar(entryName: String = "META-INF/MANIFEST.MF", content: ByteArray = "Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8)): File = apply {
	parentFile?.mkdirs()
	JarOutputStream(outputStream()).use { jar ->
		jar.putNextEntry(JarEntry(entryName))
		jar.write(content)
		jar.closeEntry()
	}
}

internal fun File.writeSharedViewManifest(
	modulesDir: File,
	participants: List<Triple<String, File, String>>,
	targets: List<String> = listOf(participants.last().first),
	modules: List<String> = participants.map { it.first },
	order: List<String> = modules,
	viewName: String = name,
	planHashChar: Char = 'a'
) {
	val manifest = linkedMapOf<String, Any?>(
		"schema" to 1,
		"kind" to "shared",
		"view" to viewName,
		"targets" to targets,
		"mode" to "dependencies",
		"modulesDir" to modulesDir.path,
		"modules" to modules,
		"order" to order,
		"cycles" to emptyList<Any>(),
		"planHash" to "sha256:" + planHashChar.toString().repeat(64),
		"createdAt" to "2026-01-01T00:00:00Z",
		"participants" to participants.map { (pName, repo, kind) -> mapOf("name" to pName, "kind" to kind, "repo" to repo.path, "git" to true) }
	)
	File(this, ".view.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(manifest)))
}

internal fun File.writeSharedViewManifest(modulesDir: File, vararg moduleRepos: Pair<String, File>, targets: List<String> = listOf(moduleRepos.last().first)) {
	writeSharedViewManifest(modulesDir, moduleRepos.map { (name, repo) -> Triple(name, repo, "module") }, targets = targets)
}

internal fun File.gitInitAndCommit(message: String = "fixture", branch: String? = null): GitRepo {
	val repo = GitRepo(this)
	if (branch != null) repo.run("init", "-q", "-b", branch) else repo.run("init", "-q")
	repo.commitAll(message)
	return repo
}

internal fun GitRepo.commitAll(message: String) {
	run("add", ".")
	run("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-qm", message)
}

internal fun GitRepo.commitFile(path: String, content: String, message: String = path) {
	dir.writeFile(path, content)
	commitAll(message)
}

internal fun GitRepo.setupBareOrigin(bareDir: File, branch: String = "main") {
	GitRepo(bareDir.parentFile).run("clone", "--bare", dir.path, bareDir.path)
	run("remote", "add", "origin", bareDir.path)
	run("push", "-q", "-u", "origin", branch)
}

internal fun GitRepo.pushOrigin(branch: String = "main"): String = run("push", "-q", "origin", branch)
internal fun GitRepo.worktreeList(): String = run("worktree", "list", "--porcelain")

internal fun startDynamicWireMock(): WireMockServer =
	WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

internal fun startWireMockPutStub(urlPattern: String): WireMockServer = startDynamicWireMock().apply {
	stubFor(put(urlMatching(urlPattern)).willReturn(aResponse().withStatus(201)))
}

internal fun runGradle(projectDir: File, vararg args: String): BuildResult =
	GradleRunner.create().withProjectDir(projectDir).withArguments(*args).withPluginClasspath().build()

internal fun BuildResult.assertSucceeded(vararg taskPaths: String) {
	taskPaths.forEach { path -> assertEquals(TaskOutcome.SUCCESS, task(path)?.outcome, "Expected $path to succeed:\n$output") }
}

internal fun BuildResult.assertFailed(vararg taskPaths: String) {
	taskPaths.forEach { path -> assertEquals(TaskOutcome.FAILED, task(path)?.outcome, "Expected $path to fail:\n$output") }
}

internal fun BuildResult.assertBuildSuccessful() {
	assertTrue(output.contains("BUILD SUCCESSFUL"), "Expected BUILD SUCCESSFUL:\n$output")
}
