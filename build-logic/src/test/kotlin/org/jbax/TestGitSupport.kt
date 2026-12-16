package org.jbax

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import org.gradle.api.*
import org.gradle.testfixtures.*
import org.gradle.testkit.runner.*
import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import java.io.*
import java.util.jar.*

/// Shared Git, filesystem, WireMock, view-manifest, and Gradle TestKit helpers for `build-logic` tests.
internal fun parentRepoDir(): File = File(System.getProperty("user.dir")).canonicalFile.parentFile

internal fun File.dir(relativePath: String): File = File(this, relativePath).apply { mkdirs() }

internal fun File.writeFile(relativePath: String, content: String): File =
	File(this, relativePath).apply { parentFile?.mkdirs(); writeText(content) }

internal fun String.trimmedBlock(prefix: String = "", suffix: String = "\n"): String {
	val block = trimIndent().trimEnd('\n')
	return if (block.isBlank()) "" else "$prefix$block$suffix"
}

internal fun File.writeLines(relativePath: String, content: String): File =
	writeFile(relativePath, content.trimIndent() + "\n")

internal fun File.writeStandardGitIgnore(): File = writeFile(".gitignore", "build/\n.gradle/\n")
internal fun File.writeMinimalLibsToml(javaVersion: String = "27"): File = writeFile("gradle/libs.versions.toml", "[versions]\njava = \"$javaVersion\"\n")
internal fun File.writeMinimalReleaseToml(revision: String = "1.0", internalRelease: String = "AUTO"): File =
	writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"$revision\"\ninternal-release = \"$internalRelease\"\n")
internal fun File.writeReactorBuildScript(): File = writeFile("build.gradle.kts", "plugins { id(\"org.jbax.reactor-conventions\") }\n")
internal fun File.writeFixtureSettings(rootName: String = "fixture"): File = writeFile("settings.gradle.kts", "rootProject.name = \"$rootName\"\n")
internal fun File.writeReactorSharedCatalogSettings(): File = writeLines(
	"settings.gradle.kts",
	"""
	plugins {
		id("org.jbax.reactor-view")
		id("org.jbax.shared-catalogs")
	}
	"""
)
internal fun File.writeInlineCatalogSettings(
	rootName: String,
	beforeCatalog: String = "",
	afterCatalog: String = "",
	revision: String = "1.0",
	javaVersion: String = "27",
	includeInternalRelease: Boolean = false
): File {
	val internalLine = if (includeInternalRelease) "\n\t\t\tversion(\"internal-release\", \"AUTO\")" else ""
	val before = beforeCatalog.trimmedBlock(prefix = "\n", suffix = "")
	val after = afterCatalog.trimmedBlock(prefix = "\n", suffix = "")
	return writeFile(
		"settings.gradle.kts",
		"rootProject.name = \"$rootName\"$before\ndependencyResolutionManagement {\n\tversionCatalogs {\n\t\tcreate(\"libs\") { version(\"java\", \"$javaVersion\") }\n\t\tcreate(\"release\") {\n\t\t\tversion(\"revision\", \"$revision\")$internalLine\n\t\t}\n\t}\n}$after\n"
	)
}
internal fun File.writeMinimalParentScaffold(rootName: String, modulesDirProp: String): File = apply {
	writeFakeWrapper("#!/bin/sh\nexit 0\n")
	writeFixtureSettings(rootName)
	writeFile("build.gradle.kts", "// fixture\n")
	writeFile("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
	writeFile("gradle/reactor.properties", "reactor.modules.dir=$modulesDirProp\n")
	dir("build-logic")
}
internal fun File.writeReactorViewSettings(rootName: String): File = writeLines(
	"settings.gradle.kts",
	"""
	rootProject.name = "$rootName"
	plugins { id("org.jbax.reactor-view") }
	dependencyResolutionManagement {
		repositories { mavenCentral() }
		versionCatalogs {
			create("release") { from(files("gradle/release.versions.toml")) }
		}
	}
	"""
)
internal fun File.testProject(): Project = ProjectBuilder.builder().withProjectDir(this).build()

internal fun File.findMainJar(): File = File(this, "build/libs").listFiles()!!.first {
	it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") && !it.name.endsWith("-test-fixtures.jar")
}

internal fun File.readJarManifestText(): String = JarFile(this).use { jar ->
	jar.getInputStream(jar.getEntry("META-INF/MANIFEST.MF")).bufferedReader().readText()
}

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
	writeMinimalReleaseToml()
}

internal fun File.writeTestReactor(
	reactorName: String,
	framework: String = "junit",
	modulesDir: String? = "modules",
	group: String = "org.example",
	basePackage: String = group,
	jacoco: String = "0.8.16",
	extraProps: String = "",
	profiles: String? = null
): File = apply {
	writeMinimalVersionCatalog(framework = if (framework == "testng") "testng" else "junit", jacoco = jacoco)
	val baseProps = buildList {
		add("reactor.name=$reactorName")
		add("reactor.group=$group")
		add("reactor.base.package=$basePackage")
		if (modulesDir != null) add("reactor.modules.dir=$modulesDir")
		add("reactor.test.framework=$framework")
		if (profiles != null) add("reactor.profiles.file=gradle/profiles.properties")
	}.joinToString("\n")
	writeFile("gradle/reactor.properties", "$baseProps\n${extraProps.trimmedBlock()}")
	if (profiles != null) writeLines("gradle/profiles.properties", profiles)
	writeReactorViewSettings(reactorName)
	writeReactorBuildScript()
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
	File(this, ".view.json").writeUtf8(toJson(manifest))
}

internal fun File.writeSharedViewManifest(modulesDir: File, vararg moduleRepos: Pair<String, File>, targets: List<String> = listOf(moduleRepos.last().first)) {
	writeSharedViewManifest(modulesDir, moduleRepos.map { (name, repo) -> Triple(name, repo, "module") }, targets = targets)
}

internal fun File.gitInitAndCommit(message: String = "fixture", branch: String? = "main"): GitRepo {
	val repo = GitRepo(this)
	if (branch != null) repo.run("init", "-q", "-b", branch) else repo.run("init", "-q")
	repo.commitAll(message)
	return repo
}

internal fun File.initInternalModule(name: String, extraBuild: String = ""): File =
	dir("modules/$name").apply { writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n$extraBuild") }

internal fun captureStdout(block: () -> Unit): String {
	val orig = System.out
	val buf = ByteArrayOutputStream()
	System.setOut(PrintStream(buf, true, Charsets.UTF_8))
	try { block() } finally { System.setOut(orig) }
	return buf.toString(Charsets.UTF_8)
}

internal fun File.initModuleRepo(name: String, parentDir: File = File(this, "reactor")): File {
	val dir = parentDir.dir(name)
	File(dir, "build.gradle.kts").writeText("// $name\n")
	File(dir, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
	dir.gitInitAndCommit("init")
	return dir
}

internal data class TwoModuleCloneFixture(val project: Project, val views: File, val base: File, val text: File)

internal fun File.createTwoModuleCloneFixture(): TwoModuleCloneFixture {
	val base = initModuleRepo("base")
	val text = initModuleRepo("text")
	GitRepo(text).commitFile("build.gradle.kts", "dependencies { implementation(project(\":base\")) }\n", "depend on base")
	val reactor = File(this, "reactor")
	val views = dir("views")
	val source = views.dir("source")
	File(source, "settings.gradle.kts").writeText("rootProject.name = \"source\"\n")
	File(source, "build.gradle.kts").writeText("// fixture\n")
	source.writeFakeWrapper()
	File(source, "gradle").mkdirs()
	File(source, "build-logic").mkdirs()
	source.writeSharedViewManifest(reactor, "base" to base, "text" to text)
	return TwoModuleCloneFixture(dir("project").testProject(), views, base, text)
}

internal fun File.runRenderDocs(
	parent: File,
	targetProject: File,
	props: Map<String, String> = mapOf("reactor.target.jdk" to "27"),
	checkOnly: Boolean = false
) {
	val task = targetProject.testProject().registerTestTask<RenderDocsTask>("render-docs")
	task.projectRootDir.set(targetProject)
	task.reactorRootDir.set(this)
	task.buildRootDir.set(parent)
	task.ignoredDirs.set(reactorIgnoredDirectories)
	task.templatesRelativeDir.set("docs/templates")
	task.outputRelativeDir.set("docs")
	task.docVersion.set("1.2.3")
	task.propertiesMap.set(props)
	task.checkOnly.set(checkOnly)
	task.renderDocs()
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
internal fun File.moduleGit(name: String): GitRepo = GitRepo(File(this, "modules/$name"))
internal fun File.viewBranch(): String = ViewManifest.read(this).branch

internal fun startDynamicWireMock(): WireMockServer =
	WireMockServer(WireMockConfiguration.options().dynamicPort()).apply { start() }

internal inline fun withDynamicWireMock(block: (WireMockServer) -> Unit) {
	val server = startDynamicWireMock()
	try {
		block(server)
	} finally {
		server.stop()
	}
}

internal fun WireMockServer.stubPutStatus(urlPattern: String, status: Int = 201) {
	stubFor(put(urlMatching(urlPattern)).willReturn(aResponse().withStatus(status)))
}

internal fun startWireMockPutStub(urlPattern: String): WireMockServer = startDynamicWireMock().apply {
	stubPutStatus(urlPattern)
}

abstract class WireMockPublishingTest(private val putStubPattern: String = "/repo/.*") {
	protected lateinit var server: WireMockServer

	@BeforeEach
	fun startWireMock() { server = startWireMockPutStub(putStubPattern) }

	@AfterEach
	fun stopWireMock() = server.stop()
}

internal inline fun <reified T : Task> Project.registerTestTask(name: String, block: T.() -> Unit = {}): T =
	tasks.register(name, T::class.java).get().apply(block)

internal inline fun <reified T : TargetViewTask> Project.targetViewTask(name: String, viewDir: File, viewsRoot: File, block: T.() -> Unit = {}): T =
	registerTestTask<T>(name).apply { view.set(viewDir.path); this.viewsRoot.set(viewsRoot.path); block() }

internal fun Project.cloneView(viewsRoot: File, slug: String, sourceView: File = File(viewsRoot, "source"), taskName: String = "viewClone_$slug", block: ViewCloneTask.() -> Unit = {}): File {
	registerTestTask<ViewCloneTask>(taskName).apply {
		this.sourceView.set(sourceView.path)
		this.slug.set(slug)
		this.viewsRoot.set(viewsRoot.path)
		block()
	}.cloneView()
	return File(viewsRoot, slug)
}

internal fun File.gradleRunner(vararg args: String, stacktrace: Boolean = true): GradleRunner {
	val finalArgs = if (stacktrace && "--stacktrace" !in args) arrayOf(*args, "--stacktrace") else arrayOf(*args)
	return GradleRunner.create().withProjectDir(this).withPluginClasspath().withArguments(*finalArgs)
}

internal fun runGradle(projectDir: File, vararg args: String): GradleRunner = projectDir.gradleRunner(*args)

internal fun File.runGradleResult(vararg args: String, expectFailure: Boolean = false, stacktrace: Boolean = true): BuildResult =
	gradleRunner(*args, stacktrace = stacktrace).let { if (expectFailure) it.buildAndFail() else it.build() }

internal fun expectGradleFailure(vararg expectedSubstrings: String, action: () -> Unit): GradleException {
	val err = assertThrows(GradleException::class.java) { action() }
	val msg = err.message.orEmpty()
	expectedSubstrings.forEach { expected -> assertTrue(msg.contains(expected), "Expected '$expected' in:\n$msg") }
	return err
}

internal fun GradleRunner.buildOk(): BuildResult = build().apply { assertBuildSuccessful() }

internal fun BuildResult.assertSucceeded(vararg taskPaths: String) = assertTaskOutcome(TaskOutcome.SUCCESS, "succeed", taskPaths)

internal fun BuildResult.assertFailed(vararg taskPaths: String) = assertTaskOutcome(TaskOutcome.FAILED, "fail", taskPaths)

internal fun BuildResult.assertOutcome(taskPath: String, expected: TaskOutcome) {
	assertEquals(expected, task(taskPath)?.outcome, "Expected $taskPath to be $expected:\n$output")
}

internal fun BuildResult.assertOutputContains(expected: String, message: String = output) {
	assertTrue(output.contains(expected), message)
}

private fun BuildResult.assertTaskOutcome(expected: TaskOutcome, verb: String, taskPaths: Array<out String>) {
	taskPaths.forEach { path -> assertEquals(expected, task(path)?.outcome, "Expected $path to $verb:\n$output") }
}

internal fun BuildResult.assertBuildSuccessful() = assertOutputContains("BUILD SUCCESSFUL", "Expected BUILD SUCCESSFUL:\n$output")
