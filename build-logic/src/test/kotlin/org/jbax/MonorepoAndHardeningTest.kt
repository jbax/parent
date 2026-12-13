package org.jbax

import org.jbax.view.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.util.zip.*

/// Tests for `reactor.baseline.jdk`, `reactor.scm.monorepo`, `<modulesDir>/gradle/libs.versions.toml`,
/// BOM backport rewriting, non-JPMS same-package `CouplingReportTask`, and monorepo `createView` -> `viewClone` -> `viewVerify` -> `viewMerge`.
class MonorepoAndHardeningTest {
	@TempDir lateinit var root: File

	@Test
	fun `baseline jdk, monorepo POM metadata, license bundling, javadoc strictness, and modulesDir catalog work together`() {
		val workspace = root.dir("ws")
		val parentDir = workspace.dir("parent")
		val monoDir = workspace.dir("mono")

		monoDir.writeStandardGitIgnore()
		monoDir.writeFile("LICENSE.txt", "Apache-2.0 License\n")
		monoDir.writeFile(
			"gradle/libs.versions.toml",
			"""
			[libraries]
			junit-bom = { module = "org.junit:junit-bom", version = "6.0.3" }
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }
			""".trimIndent() + "\n"
		)

		val coreDir = monoDir.dir("demo-core")
		coreDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			automaticModuleName("com.example.demo.core")
			"""
		)
		coreDir.writeFile(
			"src/main/java/com/example/core/Core.java",
			"""
			package com.example.core;
			/// Broken link [NonExistent] to exercise reactor.javadoc.strict=false.
			public final class Core {
				public static String hi() { return "hi"; }
			}
			""".trimIndent() + "\n"
		)

		val bomDir = monoDir.dir("demo-bom")
		bomDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.bom-conventions") }
			dependencies {
				constraints {
					api(project(":demo-core"))
				}
			}
			"""
		)
		monoDir.gitInitAndCommit("init monorepo", branch = "main")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"2.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=demo
			reactor.group=com.example.demo
			reactor.base.package=com.example.demo
			reactor.modules.dir=../mono
			reactor.target.jdk=21
			reactor.test.framework=none
			reactor.javadoc.strict=false
			reactor.vendor.url=https://demo.example.com
			reactor.scm.url=https://github.com/example/demo
			reactor.scm.connection=scm:git:https://github.com/example/demo.git
			reactor.scm.developer.connection=scm:git:ssh://git@github.com/example/demo.git
			""".trimIndent() + "\n"
		)

		// Default build (targetJdk == baselineJdk == 21): unsuffixed coordinates, monorepo POM URLs, bundled LICENSE.txt, non-strict javadoc
		parentDir.gradleRunner(":demo-core:jar", ":demo-core:javadocJar", ":demo-core:generatePomFileForMavenPublication", ":demo-bom:generatePomFileForMavenPublication").buildOk()

		val corePom = File(coreDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(corePom.contains("<artifactId>demo-core</artifactId>"), corePom)
		assertFalse(corePom.contains("demo-core-jdk21"), corePom)
		assertTrue(corePom.contains("<url>https://demo.example.com</url>"), corePom)
		assertTrue(corePom.contains("<url>https://github.com/example/demo</url>"), corePom)
		assertTrue(corePom.contains("<connection>scm:git:https://github.com/example/demo.git</connection>"), corePom)
		assertFalse(corePom.contains("demo/demo-core"), corePom)

		val bomPom = File(bomDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(bomPom.contains("<artifactId>demo-bom</artifactId>"), bomPom)
		assertTrue(bomPom.contains("<artifactId>demo-core</artifactId>"), bomPom)
		assertFalse(bomPom.contains("-jdk21"), bomPom)

		val jarFile = File(coreDir, "build/libs").listFiles()!!.first { it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") }
		ZipFile(jarFile).use { zip ->
			assertNotNull(zip.getEntry("LICENSE.txt"), "Expected LICENSE.txt bundled from monorepo root")
			val manifest = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).bufferedReader().readText()
			assertTrue(manifest.contains("Automatic-Module-Name: com.example.demo.core"), manifest)
		}

		// Explicit backport build (-PtargetJdk=17 < baseline 21): suffixed coordinates including BOM dependencyManagement
		parentDir.gradleRunner(":demo-core:generatePomFileForMavenPublication", ":demo-bom:generatePomFileForMavenPublication", "-PtargetJdk=17").buildOk()
		val backportBomPom = File(bomDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(backportBomPom.contains("<artifactId>demo-bom-jdk17</artifactId>"), backportBomPom)
		assertTrue(backportBomPom.contains("<artifactId>demo-core-jdk17</artifactId>"), backportBomPom)
	}

	@Test
	fun `coupling report detects non-JPMS same-package references and wildcard static imports`() {
		val reactor = root.dir("reactor")
		val core = reactor.dir("mod-core")
		core.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		core.writeFile(
			"src/main/java/com/acme/shared/Helper.java",
			"""
			package com.acme.shared;
			public final class Helper {
				public static int magic() { return 42; }
			}
			""".trimIndent() + "\n"
		)
		core.writeFile(
			"src/main/java/com/acme/shared/Constants.java",
			"""
			package com.acme.shared;
			public final class Constants {
				public static final String FLAG = "ok";
			}
			""".trimIndent() + "\n"
		)

		val consumer = reactor.dir("mod-consumer")
		consumer.writeFile(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			dependencies { implementation(project(":mod-core")) }
			""".trimIndent() + "\n"
		)
		consumer.writeFile(
			"src/main/java/com/acme/shared/SamePkgUser.java",
			"""
			package com.acme.shared;
			public final class SamePkgUser {
				public int call() { return Helper.magic(); }
			}
			""".trimIndent() + "\n"
		)
		consumer.writeFile(
			"src/main/java/com/acme/other/StaticWildcardUser.java",
			"""
			package com.acme.other;
			import static com.acme.shared.Constants.*;
			public final class StaticWildcardUser {
				public String flag() { return FLAG; }
			}
			""".trimIndent() + "\n"
		)

		val reportDir = root.dir("report")
		val task = root.dir("proj").testProject().registerTestTask<CouplingReportTask>("analyzeCoupling")
		task.rootDir = root
		task.modulesDir = reactor
		task.ignoredDirs = reactorIgnoredDirectories
		task.basePackage = "com.acme"
		task.outputValue = reportDir.absolutePath
		task.analyze()

		val summary = File(reportDir, "coupling_summary.txt").readText()
		assertTrue(summary.contains("Total Discovered Modules:    2"), summary)
		assertTrue(summary.contains("com.acme.shared.Helper"), summary)
		assertTrue(summary.contains("com.acme.shared.Constants"), summary)
		assertFalse(summary.contains("REMOVE: mod-core"), "Expected mod-core to be detected as used:\n$summary")
	}

	@Test
	fun `monorepo createView, viewClone, viewVerify, and viewMerge manage a single worktree cleanly`() {
		val workspace = root.dir("mono-view-ws")
		val mono = workspace.dir("mono")
		mono.writeStandardGitIgnore()

		val modA = mono.dir("mod-a")
		modA.writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		modA.writeFile("src/main/java/A.java", "public class A { public static int v() { return 1; } }\n")

		val modB = mono.dir("mod-b")
		modB.writeFile("build.gradle.kts", "plugins { id(\"java\") }\ndependencies { implementation(project(\":mod-a\")) }\n")
		modB.writeFile("src/main/java/B.java", "public class B { public static int v() { return A.v(); } }\n")

		val modC = mono.dir("mod-c")
		modC.writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		modC.writeFile("src/main/java/C.java", "public class C {}\n")

		val monoGit = mono.gitInitAndCommit("initial monorepo", branch = "main")

		val views = workspace.dir("views")
		val parentDir = workspace.dir("parent")
		parentDir.writeFakeWrapper("#!/bin/sh\nexit 0\n")
		parentDir.writeFile("settings.gradle.kts", "rootProject.name = \"mono-parent\"\n")
		parentDir.writeFile("build.gradle.kts", "// fixture\n")
		parentDir.writeFile("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
		parentDir.writeFile("gradle/reactor.properties", "reactor.modules.dir=../mono\n")
		parentDir.dir("build-logic")

		val project = parentDir.testProject()
		project.registerTestTask<CreateViewTask>("createView").apply {
			module.set("mod-a,mod-b")
			viewName.set("ab-slice")
			viewsRoot.set(views.path)
		}.createView()

		val sharedView = File(views, "ab-slice")
		val sharedManifest = ViewManifest.read(sharedView)
		assertEquals(listOf("mod-a", "mod-b"), sharedManifest.targets)
		assertEquals(listOf("mod-a", "mod-b"), sharedManifest.modules)

		val cloneDir = project.cloneView(views, "ab-clone", sourceView = sharedView)
		val cloneManifest = ViewManifest.read(cloneDir)
		assertTrue(cloneManifest.isMonorepo(), "Expected monorepo participant in clone manifest")
		assertEquals(1, cloneManifest.participants.size)
		assertEquals(listOf("mod-a", "mod-b"), cloneManifest.targets)
		assertEquals(listOf("mod-a", "mod-b"), cloneManifest.modules)
		assertEquals(File(cloneDir, "modules").canonicalPath, cloneManifest.participants.single().worktree?.canonicalPath)
		assertTrue(File(cloneDir, "modules/mod-a/build.gradle.kts").isFile)

		val cloneProps = readPropertiesFile(File(cloneDir, "gradle.view.properties"))
		assertEquals("mod-a,mod-b", cloneProps[ReactorConfig.KEY_VIEW])

		// Commit a change inside the monorepo worktree
		val wtGit = GitRepo(File(cloneDir, "modules"))
		wtGit.commitFile("mod-a/src/main/java/A.java", "public class A { public static int v() { return 2; } }\n", "update A in clone")

		// Verify clone using opt-in command
		project.targetViewTask<ViewVerifyTask>("viewVerify", cloneDir, views) {
			verifyCmd.set("test -f modules/mod-a/src/main/java/A.java")
		}.verifyView()
		assertTrue(File(cloneDir, ".view-verify.properties").isFile)

		// Merge back cleanly into monorepo main branch and auto-destroy worktree
		project.targetViewTask<ViewMergeTask>("viewMerge", cloneDir, views).mergeView()

		assertFalse(cloneDir.exists(), "Expected clone dir removed after merge")
		assertTrue(File(modA, "src/main/java/A.java").readText().contains("return 2;"))
		assertFalse(monoGit.branchExists(cloneManifest.branch), "Expected temporary view branch deleted after merge")
	}

	@Test
	fun `test-fixtures POM hygiene, auto BOM, optionalImplementation, bomPlatform, OSGi, auto module name, common deps, developers, and internal-local work end-to-end`() {
		val workspace = root.dir("oss-ws")
		val parentDir = workspace.dir("parent")
		val monoDir = workspace.dir("mono")
		val m2Dir = workspace.dir("m2")

		monoDir.writeStandardGitIgnore()
		monoDir.writeFile("LICENSE.txt", "Apache-2.0\n")
		monoDir.writeFile(
			"gradle/libs.versions.toml",
			"""
			[libraries]
			slf4j = { module = "org.slf4j:slf4j-api", version = "2.0.16" }
			jsr305 = { module = "com.google.code.findbugs:jsr305", version = "3.0.2" }
			junit-bom = { module = "org.junit:junit-bom", version = "5.10.2" }
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }

			[bundles]
			common-test = ["slf4j"]
			""".trimIndent() + "\n"
		)

		val coreDir = monoDir.dir("acme-core")
		coreDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			"""
		)
		coreDir.writeFile(
			"src/main/java/com/acme/core/CoreApi.java",
			"""
			package com.acme.core;
			import org.slf4j.*;
			public final class CoreApi {
				private static final Logger LOG = LoggerFactory.getLogger(CoreApi.class);
				public static String ping() { LOG.debug("ping"); return "ok"; }
			}
			""".trimIndent() + "\n"
		)
		coreDir.writeFile(
			"src/testFixtures/java/com/acme/core/CoreFixture.java",
			"""
			package com.acme.core;
			import org.junit.jupiter.api.*;
			public final class CoreFixture {
				public static void assertPing() { Assertions.assertEquals("ok", CoreApi.ping()); }
			}
			""".trimIndent() + "\n"
		)

		val extDir = monoDir.dir("acme-extra")
		extDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			dependencies {
				bomPlatform(libs.junit.bom)
				optionalImplementation(project(":acme-core"))
				optionalApi(libs.jsr305)
				testImplementation(testFixtures(project(":acme-core")))
			}
			"""
		)
		extDir.writeFile(
			"src/main/java/com/acme/extra/ExtraApi.java",
			"""
			package com.acme.extra;
			import com.acme.core.*;
			import javax.annotation.*;
			public final class ExtraApi {
				@Nullable public static String run() { return CoreApi.ping(); }
			}
			""".trimIndent() + "\n"
		)
		extDir.writeFile(
			"src/test/java/com/acme/extra/ExtraApiTest.java",
			"""
			package com.acme.extra;
			import com.acme.core.*;
			import org.junit.jupiter.api.*;
			class ExtraApiTest {
				@Test void verifiesFixtureAndOptionalDep() {
					CoreFixture.assertPing();
					Assertions.assertEquals("ok", ExtraApi.run());
				}
			}
			""".trimIndent() + "\n"
		)

		val excludedDir = monoDir.dir("acme-skip")
		excludedDir.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		excludedDir.writeFile("src/main/java/com/acme/skip/Skip.java", "package com.acme.skip;\npublic final class Skip {}\n")

		val helperDir = monoDir.dir("acme-test-helper")
		helperDir.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		helperDir.writeFile("src/main/java/com/acme/helper/Helper.java", "package com.acme.helper;\npublic final class Helper {}\n")

		val bomDir = monoDir.dir("acme-bom")
		bomDir.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.bom-conventions") }
			bomExcludes("acme-skip")
			"""
		)
		monoDir.gitInitAndCommit("init oss monorepo", branch = "main")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=acme
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=../mono
			reactor.target.jdk=21
			reactor.test.framework=junit
			reactor.java.automatic-module-name=auto
			reactor.osgi.enabled=true
			reactor.osgi.import=!javax.annotation,*
			reactor.publish.test-fixtures=false
			reactor.publish.internal-local=false
			reactor.bom.auto-include=true
			reactor.dependencies.implementation=slf4j
			reactor.dependencies.compile-only=jsr305
			reactor.dependencies.test-implementation=bundle:common-test
			reactor.developers=alice:Alice Smith:alice@example.com; bob:Bob Jones
			reactor.scm.url=https://github.com/acme/acme
			""".trimIndent() + "\n"
		)

		parentDir.gradleRunner(
			"test",
			"publishToMavenLocal",
			"-Dmaven.repo.local=${m2Dir.absolutePath}"
		).buildOk()

		// 1. test-fixtures POM cleanliness: ZERO junit or testFixtures jars published
		val corePom = File(coreDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(corePom.contains("<artifactId>slf4j-api</artifactId>"), corePom)
		assertFalse(corePom.contains("junit"), "Expected zero junit test-fixtures dependencies in POM:\n$corePom")
		assertFalse(corePom.contains("testFixtures"), corePom)
		assertTrue(corePom.contains("<id>alice</id>") && corePom.contains("<name>Alice Smith</name>") && corePom.contains("<email>alice@example.com</email>"), corePom)
		assertTrue(corePom.contains("<id>bob</id>") && corePom.contains("<name>Bob Jones</name>"), corePom)
		val publishedCoreFiles = File(m2Dir, "com/acme/acme-core").walkTopDown().filter { it.isFile }.map { it.name }.toList()
		assertTrue(publishedCoreFiles.none { it.contains("test-fixtures") }, "Expected no test-fixtures jar in m2: $publishedCoreFiles")

		// 2. internal-conventions excluded from mavenLocal when reactor.publish.internal-local=false
		assertFalse(File(m2Dir, "com/acme/acme-test-helper").exists(), "Expected internal helper not published to mavenLocal")

		// 3. Auto-populated BOM includes acme-core and acme-extra, excludes acme-skip and acme-test-helper
		val bomPom = File(bomDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(bomPom.contains("<artifactId>acme-core</artifactId>"), bomPom)
		assertTrue(bomPom.contains("<artifactId>acme-extra</artifactId>"), bomPom)
		assertFalse(bomPom.contains("<artifactId>acme-skip</artifactId>"), bomPom)
		assertFalse(bomPom.contains("<artifactId>acme-test-helper</artifactId>"), bomPom)

		// 4. OSGi + Automatic-Module-Name + reproducible timestamps
		val coreJar = File(coreDir, "build/libs").listFiles()!!.first { it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") && !it.name.endsWith("-test-fixtures.jar") }
		ZipFile(coreJar).use { zip ->
			val manifest = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).bufferedReader().readText()
			assertTrue(manifest.contains("Automatic-Module-Name: com.acme.core"), manifest)
			assertTrue(manifest.contains("Bundle-SymbolicName: com.acme.acme-core"), manifest)
			assertTrue(manifest.contains("Bundle-Name: acme-core"), manifest)
			assertTrue(manifest.contains("Export-Package: com.acme.core"), manifest)
		}

		// 5. Partial-view safety for auto-populated BOM (only :acme-bom included in settings)
		parentDir.gradleRunner(":acme-bom:generatePomFileForMavenPublication", "-Preactor.view=acme-bom").buildOk()
		val partialBomPom = File(bomDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(partialBomPom.contains("<artifactId>acme-core</artifactId>"), partialBomPom)
		assertTrue(partialBomPom.contains("<artifactId>acme-extra</artifactId>"), partialBomPom)
		assertFalse(partialBomPom.contains("<artifactId>acme-skip</artifactId>"), partialBomPom)

		// 6. Optional POM dependencies when reactor.publish.pom-optional=true
		val defaultExtraPom = File(extDir, "build/publications/maven/pom-default.xml").readText()
		assertFalse(defaultExtraPom.contains("<artifactId>acme-core</artifactId>"), "Default compileOnly optionalImplementation should stay omitted:\n$defaultExtraPom")

		parentDir.gradleRunner(":acme-extra:generatePomFileForMavenPublication", "-Preactor.publish.pom-optional=true").buildOk()
		val optExtraPom = File(extDir, "build/publications/maven/pom-default.xml").readText()
		assertTrue(optExtraPom.contains("<artifactId>acme-core</artifactId>"), optExtraPom)
		assertTrue(optExtraPom.contains("<optional>true</optional>"), optExtraPom)
	}

	@Test
	fun `latestJdk floor respects configured targetJdk and nested monorepo viewRename preserves worktree path`() {
		// 1. latestJdk floor when configured reactor.target.jdk exceeds running JVM
		val jdkProjDir = root.dir("jdk-floor")
		jdkProjDir.writeFile("gradle/reactor.properties", "reactor.target.jdk=99\n")
		val jdkProject = jdkProjDir.testProject()
		assertEquals(99, jdkProject.latestJdk())
		assertEquals(99, jdkProject.targetJdk())
		assertEquals(99, jdkProject.baselineJdk())

		// 2. CouplingReportTask parses optionalImplementation and testFixtures edges
		val couplingRoot = root.dir("coupling-opt")
		val cCore = couplingRoot.dir("c-core")
		cCore.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		cCore.writeFile("src/main/java/com/acme/c/Api.java", "package com.acme.c;\npublic final class Api { public static int v() { return 1; } }\n")
		val cApp = couplingRoot.dir("c-app")
		cApp.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\ndependencies { optionalImplementation(project(\":c-core\")) }\n")
		cApp.writeFile("src/main/java/com/acme/app/App.java", "package com.acme.app;\nimport com.acme.c.*;\npublic final class App { int x() { return Api.v(); } }\n")
		val reportDir = root.dir("coupling-opt-report")
		val task = root.dir("coupling-runner").testProject().registerTestTask<CouplingReportTask>("analyzeCouplingOpt")
		task.rootDir = root
		task.modulesDir = couplingRoot
		task.ignoredDirs = reactorIgnoredDirectories
		task.basePackage = "com.acme"
		task.outputValue = reportDir.absolutePath
		task.analyze()
		val couplingData = File(reportDir, "coupling_data.js").readText()
		assertTrue(couplingData.contains("\"c-app\":[\"c-core\"]"), couplingData)

		// 3. Nested monorepo subpath viewClone + viewRename keeps worktree under repo/ and preserves subpath
		val ws = root.dir("nested-mono-ws")
		val repo = ws.dir("big-repo")
		repo.writeStandardGitIgnore()
		val subMods = repo.dir("java/modules")
		subMods.dir("m-a").apply {
			writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
			writeFile("src/main/java/A.java", "public class A {}\n")
		}
		repo.gitInitAndCommit("init nested monorepo", branch = "main")
		val views = ws.dir("views")
		val parentDir = ws.dir("parent")
		parentDir.writeFakeWrapper("#!/bin/sh\nexit 0\n")
		parentDir.writeFile("settings.gradle.kts", "rootProject.name = \"nested-parent\"\n")
		parentDir.writeFile("build.gradle.kts", "// fixture\n")
		parentDir.writeFile("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
		parentDir.writeFile("gradle/reactor.properties", "reactor.modules.dir=../big-repo/java/modules\n")
		parentDir.dir("build-logic")

		val p = parentDir.testProject()
		p.registerTestTask<CreateViewTask>("createView").apply {
			module.set("m-a")
			viewName.set("nested-slice")
			viewsRoot.set(views.path)
		}.createView()
		val cloneDir = p.cloneView(views, "nested-old", sourceView = File(views, "nested-slice"))
		val oldManifest = ViewManifest.read(cloneDir)
		assertEquals(File(cloneDir, "repo").canonicalPath, oldManifest.participants.single().worktree?.canonicalPath)
		assertEquals(File(cloneDir, "repo").canonicalPath, oldManifest.participants.single().worktreeUnder(cloneDir).canonicalPath)

		p.targetViewTask<ViewRenameTask>("viewRename", cloneDir, views) {
			newSlug.set("nested-new")
		}.renameView()
		val renamedDir = File(views, "nested-new")
		val renamedManifest = ViewManifest.read(renamedDir)
		assertEquals(File(renamedDir, "repo").canonicalPath, renamedManifest.participants.single().worktree?.canonicalPath)
		assertEquals(File(renamedDir, "repo/java/modules").canonicalPath, renamedManifest.modulesDir?.canonicalPath)
		assertTrue(File(renamedDir, "repo/java/modules/m-a/build.gradle.kts").isFile)
		p.targetViewTask<ViewDestroyTask>("viewDestroy", renamedDir, views).destroy()
		assertFalse(renamedDir.exists())
	}

	@Test
	fun `multi-repo partial-view BOM resolves independent sibling Git versions`() {
		val ws = root.dir("multi-bom-ws")
		val parentDir = ws.dir("parent")

		val modA = ws.dir("mod-a")
		modA.writeStandardGitIgnore()
		modA.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		val gitA = modA.gitInitAndCommit("c1", branch = "main")
		gitA.commitFile("src/main/java/com/acme/a/A1.java", "package com.acme.a;\npublic final class A1 {}\n", "c2")
		gitA.commitFile("src/main/java/com/acme/a/A2.java", "package com.acme.a;\npublic final class A2 {}\n", "c3")

		val modB = ws.dir("mod-b")
		modB.writeStandardGitIgnore()
		modB.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\next[\"isOss\"] = true\n")
		modB.writeFile("src/main/java/com/acme/b/B.java", "package com.acme.b;\npublic final class B {}\n")
		modB.gitInitAndCommit("b1", branch = "main")

		val bom = ws.dir("bom")
		bom.writeStandardGitIgnore()
		bom.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.bom-conventions\") }\n")
		bom.gitInitAndCommit("bom1", branch = "main")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeMinimalLibsToml()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=multi
			reactor.group=com.acme.multi
			reactor.base.package=com.acme.multi
			reactor.modules.dir=..
			reactor.target.jdk=21
			reactor.test.framework=none
			reactor.version.tag-based=false
			""".trimIndent() + "\n"
		)

		parentDir.gradleRunner(":bom:generatePomFileForMavenPublication", "-Preactor.view=bom").buildOk()
		val pom = File(bom, "build/publications/maven/pom-default.xml").readText()
		assertTrue(Regex("""<artifactId>mod-a</artifactId>\s*<version>1\.0\.3</version>""").containsMatchIn(pom), pom)
		assertTrue(Regex("""<artifactId>mod-b</artifactId>\s*<version>1\.0\.1</version>""").containsMatchIn(pom), pom)
		assertFalse(Regex("""<artifactId>mod-a</artifactId>\s*<version>1\.0\.1</version>""").containsMatchIn(pom), pom)
	}

	@Test
	fun `internal-conventions and publishing-conventions compose idempotently in either order`() {
		val ws = root.dir("compose-ws")
		val parentDir = ws.dir("parent")

		val intFirst = ws.dir("int-first")
		intFirst.writeLines(
			"build.gradle.kts",
			"""
			plugins {
				id("org.jbax.internal-conventions")
				id("org.jbax.publishing-conventions")
			}
			tasks.register("printOss") {
				val flag = project.extra.has("isOss") && project.extra["isOss"] == true
				doLast { println("INT_FIRST_OSS=${'$'}flag") }
			}
			"""
		)

		val pubFirst = ws.dir("pub-first")
		pubFirst.writeLines(
			"build.gradle.kts",
			"""
			plugins {
				id("org.jbax.publishing-conventions")
				id("org.jbax.internal-conventions")
			}
			tasks.register("printOss") {
				val flag = project.extra.has("isOss") && project.extra["isOss"] == true
				doLast { println("PUB_FIRST_OSS=${'$'}flag") }
			}
			"""
		)

		val explicitFalse = ws.dir("explicit-false")
		explicitFalse.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.internal-conventions") }
			extra["isOss"] = false
			apply(plugin = "org.jbax.publishing-conventions")
			tasks.register("printOss") {
				val flag = project.extra.has("isOss") && project.extra["isOss"] == true
				doLast { println("EXPLICIT_FALSE_OSS=${'$'}flag") }
			}
			"""
		)

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeMinimalLibsToml()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=compose
			reactor.group=com.acme.compose
			reactor.modules.dir=..
			reactor.target.jdk=21
			reactor.test.framework=none
			""".trimIndent() + "\n"
		)

		val result = parentDir.gradleRunner(
			":int-first:printOss",
			":int-first:generatePomFileForMavenPublication",
			":pub-first:printOss",
			":pub-first:generatePomFileForMavenPublication",
			":explicit-false:printOss"
		).buildOk()

		assertTrue(result.output.contains("INT_FIRST_OSS=true"), result.output)
		assertTrue(result.output.contains("PUB_FIRST_OSS=true"), result.output)
		assertTrue(result.output.contains("EXPLICIT_FALSE_OSS=false"), result.output)
	}

	@Test
	fun `createView includes optionalImplementation, optionalApi, and testFixtures project dependencies`() {
		val ws = root.dir("closure-ws")
		val mods = ws.dir("mods")
		mods.dir("dep-opt-impl").writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		mods.dir("dep-opt-api").writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		mods.dir("dep-fixtures").writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		mods.dir("dep-unused").writeFile("build.gradle.kts", "plugins { id(\"java\") }\n")
		mods.dir("consumer").writeLines(
			"build.gradle.kts",
			"""
			plugins { id("java") }
			dependencies {
				optionalImplementation(project(":dep-opt-impl"))
				optionalApi(project(":dep-opt-api"))
				testImplementation(testFixtures(project(":dep-fixtures")))
			}
			"""
		)

		val views = ws.dir("views")
		val parentDir = ws.dir("parent")
		parentDir.writeFakeWrapper("#!/bin/sh\nexit 0\n")
		parentDir.writeFile("settings.gradle.kts", "rootProject.name = \"closure-parent\"\n")
		parentDir.writeFile("build.gradle.kts", "// fixture\n")
		parentDir.writeFile("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
		parentDir.writeFile("gradle/reactor.properties", "reactor.modules.dir=../mods\n")
		parentDir.dir("build-logic")

		val p = parentDir.testProject()
		p.registerTestTask<CreateViewTask>("createView").apply {
			module.set("consumer")
			viewName.set("consumer-slice")
			viewsRoot.set(views.path)
		}.createView()

		val manifest = ViewManifest.read(File(views, "consumer-slice"))
		assertEquals(listOf("consumer", "dep-fixtures", "dep-opt-api", "dep-opt-impl"), manifest.modules)
	}

	@Test
	fun `automatic module name sanitizes digits and keywords, default OSGi excludes internal packages, and coupling ignores Javadoc comments`() {
		// 1. Valid Java module identifier sanitization
		val cfg = ReactorConfig(mapOf(ReactorConfig.KEY_NAME to "acme", ReactorConfig.KEY_BASE_PACKAGE to "com.acme"))
		assertEquals("com.acme._2fa", deriveAutomaticModuleName(cfg, "acme-2fa"))
		assertEquals("com.acme.native_", deriveAutomaticModuleName(cfg, "acme-native"))
		assertEquals("com.acme.core.int_", deriveAutomaticModuleName(cfg, "acme-core.int"))
		assertEquals("com.acme.circuitbreaker", deriveAutomaticModuleName(cfg, "acme-circuitbreaker"))

		// 2. Default OSGi export filter excludes com.acme.core.internal without explicit reactor.osgi.export
		val ws = root.dir("osgi-default-ws")
		val parentDir = ws.dir("parent")
		val modDir = ws.dir("acme-core")
		modDir.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		modDir.writeFile("src/main/java/com/acme/core/PublicApi.java", "package com.acme.core;\npublic final class PublicApi {}\n")
		modDir.writeFile("src/main/java/com/acme/core/internal/Hidden.java", "package com.acme.core.internal;\npublic final class Hidden {}\n")
		modDir.writeFile("src/main/java/com/acme/core/internal/deep/DeepHidden.java", "package com.acme.core.internal.deep;\npublic final class DeepHidden {}\n")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeMinimalLibsToml()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=acme
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=..
			reactor.target.jdk=21
			reactor.test.framework=none
			reactor.osgi.enabled=true
			""".trimIndent() + "\n"
		)

		parentDir.gradleRunner(":acme-core:jar").buildOk()
		val jar = File(modDir, "build/libs").listFiles()!!.first { it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") }
		ZipFile(jar).use { zip ->
			val mf = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).bufferedReader().readText().replace("\r\n ", "").replace("\n ", "")
			val exportLine = mf.lineSequence().firstOrNull { it.startsWith("Export-Package:") }.orEmpty()
			assertTrue(exportLine.contains("com.acme.core;"), mf)
			assertFalse(exportLine.contains("com.acme.core.internal"), "Expected internal packages excluded from Export-Package:\n$mf")
		}

		// 3. CouplingReportTask ignores Javadoc comment mentions and parses compileOnly deps
		val couplingDir = root.dir("coupling-javadoc")
		val cCore = couplingDir.dir("c-core")
		cCore.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		cCore.writeFile("src/main/java/com/acme/shared/Secret.java", "package com.acme.shared;\npublic final class Secret {}\n")
		val cApp = couplingDir.dir("c-app")
		cApp.writeFile("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\ndependencies { compileOnly(project(\":c-core\")) }\n")
		cApp.writeFile(
			"src/main/java/com/acme/shared/DocOnlyUser.java",
			"""
			package com.acme.shared;
			/// Mentions Secret only inside a comment, never in executable code.
			public final class DocOnlyUser {}
			""".trimIndent() + "\n"
		)
		val reportDir = root.dir("coupling-javadoc-report")
		val task = root.dir("coupling-javadoc-runner").testProject().registerTestTask<CouplingReportTask>("analyzeCouplingJavadoc")
		task.rootDir = root
		task.modulesDir = couplingDir
		task.ignoredDirs = reactorIgnoredDirectories
		task.basePackage = "com.acme"
		task.outputValue = reportDir.absolutePath
		task.analyze()
		val summary = File(reportDir, "coupling_summary.txt").readText()
		assertTrue(summary.contains("REMOVE: c-core"), "Expected comment-only reference not to count as type usage:\n$summary")
	}

	@Test
	fun `sibling module DSL, variadic optionalImplementation, CreateViewTask, and CouplingReportTask share deterministic module resolution`() {
		val ws = root.dir("mod-dsl-ws")
		val mods = ws.dir("mods")
		val parentDir = ws.dir("parent")

		val core = mods.dir("acme-core")
		core.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		core.writeFile("src/main/java/com/acme/core/CoreVal.java", "package com.acme.core;\npublic final class CoreVal { public static int v() { return 1; } }\n")
		core.writeFile("src/testFixtures/java/com/acme/core/CoreFix.java", "package com.acme.core;\npublic final class CoreFix { public static int f() { return CoreVal.v(); } }\n")

		val exact = mods.dir("shared")
		exact.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		exact.writeFile("src/main/java/com/acme/shared/SharedVal.java", "package com.acme.shared;\npublic final class SharedVal { public static int s() { return 2; } }\n")

		val opt = mods.dir("acme-opt")
		opt.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		opt.writeFile("src/main/java/com/acme/opt/OptVal.java", "package com.acme.opt;\npublic final class OptVal { public static int o() { return 3; } }\n")

		val helper = mods.dir("acme-helper")
		helper.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.internal-conventions\") }\n")
		helper.writeFile("src/main/java/com/acme/helper/HelpVal.java", "package com.acme.helper;\npublic final class HelpVal { public static int h() { return 4; } }\n")

		val unused = mods.dir("acme-unused")
		unused.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		unused.writeFile("src/main/java/com/acme/unused/Unused.java", "package com.acme.unused;\npublic final class Unused {}\n")

		val app = mods.dir("acme-app")
		app.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			dependencies {
				apiModules("core")
				implementationModules("shared")
				optionalModules("opt")
				optionalImplementation(libs.slf4j, libs.jsr305)
				testModules("helper")
				testFixturesModules("core")
			}
			"""
		)
		app.writeFile(
			"src/main/java/com/acme/app/App.java",
			"""
			package com.acme.app;
			import com.acme.core.*;
			import com.acme.shared.*;
			import com.acme.opt.*;
			import javax.annotation.*;
			import org.slf4j.*;
			public final class App {
				private static final Logger LOG = LoggerFactory.getLogger(App.class);
				@Nullable public static int sum() { LOG.debug("sum"); return CoreVal.v() + SharedVal.s() + OptVal.o(); }
			}
			""".trimIndent() + "\n"
		)
		app.writeFile(
			"src/test/java/com/acme/app/AppTest.java",
			"""
			package com.acme.app;
			import com.acme.core.*;
			import com.acme.helper.*;
			import org.junit.jupiter.api.*;
			class AppTest {
				@Test void works() { Assertions.assertEquals(10, App.sum() + CoreFix.f() + HelpVal.h() - 1); }
			}
			""".trimIndent() + "\n"
		)

		parentDir.writeFakeWrapper("#!/bin/sh\nexit 0\n")
		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeFile(
			"gradle/libs.versions.toml",
			"""
			[libraries]
			slf4j = { module = "org.slf4j:slf4j-api", version = "2.0.16" }
			jsr305 = { module = "com.google.code.findbugs:jsr305", version = "3.0.2" }
			junit-bom = { module = "org.junit:junit-bom", version = "5.10.2" }
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }
			""".trimIndent() + "\n"
		)
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=acme
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=../mods
			reactor.target.jdk=21
			reactor.test.framework=junit
			""".trimIndent() + "\n"
		)

		// 1. Gradle build + tests pass using *Modules(...) and variadic optionalImplementation(...)
		parentDir.gradleRunner(":acme-app:test", "analyzeCoupling").buildOk()

		// 2. CouplingReportTask sees apiModules, implementationModules, and optionalModules edges
		val couplingData = File(parentDir, "build/reports/coupling/coupling_data.js").readText()
		assertTrue(couplingData.contains("\"acme-app\":[\"acme-core\",\"acme-opt\",\"shared\"]"), couplingData)

		// 3. CreateViewTask traces all *Modules(...) dependencies accurately
		val views = ws.dir("views")
		parentDir.dir("build-logic")
		parentDir.testProject().registerTestTask<CreateViewTask>("createView").apply {
			module.set("acme-app")
			viewName.set("app-slice")
			viewsRoot.set(views.path)
		}.createView()
		val manifest = ViewManifest.read(File(views, "app-slice"))
		assertEquals(listOf("acme-app", "acme-core", "acme-helper", "acme-opt", "shared"), manifest.modules)

		// 4. Inside a generated view (where gradle.view.properties overrides reactor.name=app-slice-view),
		//    *Modules(...) and Automatic-Module-Name still resolve against the base reactor name ("acme").
		File(views, "app-slice").gradleRunner(":acme-app:test").buildOk()
	}

	@Test
	fun `zero-config src jmh, auto groovy, annotationProcessor processResources ordering, and testMaxHeap work end-to-end`() {
		val ws = root.dir("auto-features-ws")
		val mods = ws.dir("mods")
		val parentDir = ws.dir("parent")

		val benchMod = mods.dir("bench-mod")
		benchMod.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			testMaxHeap("1536m")
			tasks.register("printHeap") {
				val heap = tasks.named<Test>("test").get().maxHeapSize
				doLast { println("BENCH_HEAP=${'$'}heap") }
			}
			"""
		)
		benchMod.writeFile("src/main/java/com/acme/bench/Work.java", "package com.acme.bench;\npublic final class Work { public static int calc(int x) { return x * 2; } }\n")
		benchMod.writeFile(
			"src/jmh/java/com/acme/bench/WorkBenchmark.java",
			"""
			package com.acme.bench;
			import org.openjdk.jmh.annotations.*;
			public class WorkBenchmark {
				@Benchmark public int run() { return Work.calc(21); }
			}
			""".trimIndent() + "\n"
		)
		benchMod.writeFile("src/main/resources/bench.txt", "ok\n")

		val groovyMod = mods.dir("groovy-mod")
		groovyMod.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			dependencies {
				testImplementation("org.apache.groovy:groovy:4.0.22")
			}
			tasks.register("printHeap") {
				val heap = tasks.named<Test>("test").get().maxHeapSize
				doLast { println("GROOVY_HEAP=${'$'}heap") }
			}
			"""
		)
		groovyMod.writeFile("src/main/java/com/acme/grv/Greeter.java", "package com.acme.grv;\npublic final class Greeter { public static String hi() { return \"hi\"; } }\n")
		groovyMod.writeFile(
			"src/test/groovy/com/acme/grv/GreeterSpec.groovy",
			"""
			package com.acme.grv
			import org.junit.jupiter.api.*
			class GreeterSpec {
				@Test void greets() { Assertions.assertEquals("hi", Greeter.hi()) }
			}
			""".trimIndent() + "\n"
		)

		val apMod = mods.dir("ap-mod")
		apMod.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.publishing-conventions") }
			dependencies {
				annotationProcessor(libs.jsr305)
			}
			"""
		)
		apMod.writeFile("src/main/java/com/acme/ap/ApClass.java", "package com.acme.ap;\npublic final class ApClass {}\n")
		apMod.writeFile("src/main/resources/META-INF/extra.properties", "k=v\n")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeFile(
			"gradle/libs.versions.toml",
			"""
			[libraries]
			jsr305 = { module = "com.google.code.findbugs:jsr305", version = "3.0.2" }
			junit-bom = { module = "org.junit:junit-bom", version = "5.10.2" }
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }
			""".trimIndent() + "\n"
		)
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=feat
			reactor.group=com.acme.feat
			reactor.base.package=com.acme
			reactor.modules.dir=../mods
			reactor.target.jdk=21
			reactor.test.framework=junit
			reactor.test.max-heap=768m
			""".trimIndent() + "\n"
		)

		// 1. JMH compiles with annotation processing, Groovy test compiles & passes without explicit plugin, heap overrides work
		val mainRun = parentDir.gradleRunner(
			":bench-mod:compileJmhJava",
			":bench-mod:printHeap",
			":groovy-mod:test",
			":groovy-mod:printHeap"
		).buildOk()
		assertTrue(mainRun.output.contains("BENCH_HEAP=1536m"), mainRun.output)
		assertTrue(mainRun.output.contains("GROOVY_HEAP=768m"), mainRun.output)
		assertTrue(File(benchMod, "build/classes/java/jmh/META-INF/BenchmarkList").isFile, "Expected JMH annotation processor to generate BenchmarkList")

		// 2. compileJava forces processResources ONLY when annotationProcessor has dependencies
		val apDry = parentDir.gradleRunner(":ap-mod:compileJava", "--dry-run").buildOk()
		assertTrue(apDry.output.contains(":ap-mod:processResources"), apDry.output)

		val plainDry = parentDir.gradleRunner(":bench-mod:compileJava", "--dry-run").buildOk()
		assertFalse(plainDry.output.contains(":bench-mod:processResources"), plainDry.output)
	}

	@Test
	fun `plugin order independence, ProviderConvertible catalog accessors, disabled JMH safety, and short-name bomExcludes work cleanly`() {
		val ws = root.dir("guards-ws")
		val mono = ws.dir("mono")
		val parentDir = ws.dir("parent")

		mono.writeStandardGitIgnore()
		mono.writeFile(
			"gradle/libs.versions.toml",
			"""
			[libraries]
			foo = { module = "org.slf4j:slf4j-api", version = "2.0.16" }
			foo-bar = { module = "com.google.code.findbugs:jsr305", version = "3.0.2" }
			junit-bom = { module = "org.junit:junit-bom", version = "5.10.2" }
			junit-jupiter = { module = "org.junit.jupiter:junit-jupiter" }
			junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }
			""".trimIndent() + "\n"
		)

		val core = mono.dir("acme-core")
		core.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		core.writeFile("src/main/java/com/acme/core/Core.java", "package com.acme.core;\npublic final class Core { public static String v() { return \"ok\"; } }\n")

		val skip = mono.dir("acme-skip")
		skip.writeLines("build.gradle.kts", "plugins { id(\"org.jbax.publishing-conventions\") }\n")
		skip.writeFile("src/main/java/com/acme/skip/Skip.java", "package com.acme.skip;\npublic final class Skip {}\n")

		// Declares `groovy` (which applies `java`) BEFORE `org.jbax.publishing-conventions`, uses ProviderConvertible `libs.foo`,
		// and declares `jmhModules` + `jmhImplementation` that must no-op when `-Preactor.jmh.enabled=false`.
		val app = mono.dir("acme-app")
		app.writeLines(
			"build.gradle.kts",
			"""
			plugins {
				groovy
				id("org.jbax.publishing-conventions")
			}
			dependencies {
				apiModules("core")
				optionalImplementation(libs.foo)
				optionalApi(libs.foo.bar)
				jmhModules("core")
				jmhImplementation(libs.foo)
			}
			"""
		)
		app.writeFile(
			"src/main/java/com/acme/app/App.java",
			"""
			package com.acme.app;
			import com.acme.core.*;
			import javax.annotation.*;
			import org.slf4j.*;
			public final class App {
				private static final Logger LOG = LoggerFactory.getLogger(App.class);
				@Nullable public static String run() { LOG.debug("run"); return Core.v(); }
			}
			""".trimIndent() + "\n"
		)
		app.writeFile(
			"src/test/java/com/acme/app/AppTest.java",
			"""
			package com.acme.app;
			import org.junit.jupiter.api.*;
			class AppTest {
				@Test void runsWithGroovyBeforePublishingConventions() { Assertions.assertEquals("ok", App.run()); }
			}
			""".trimIndent() + "\n"
		)
		app.writeFile(
			"src/jmh/java/com/acme/app/AppBench.java",
			"""
			package com.acme.app;
			import org.openjdk.jmh.annotations.*;
			public class AppBench {
				@Benchmark public String bench() { return App.run(); }
			}
			""".trimIndent() + "\n"
		)

		val bom = mono.dir("acme-bom")
		bom.writeLines(
			"build.gradle.kts",
			"""
			plugins { id("org.jbax.bom-conventions") }
			bomExcludes("skip")
			"""
		)
		mono.gitInitAndCommit("init guards monorepo", branch = "main")

		parentDir.writeLines(
			"settings.gradle.kts",
			"""
			plugins {
				id("org.jbax.reactor-view")
				id("org.jbax.shared-catalogs")
			}
			"""
		)
		parentDir.writeReactorBuildScript()
		parentDir.writeFile("gradle/release.versions.toml", "[versions]\nrevision = \"1.0\"\ninternal-release = \"AUTO\"\n")
		parentDir.writeFile(
			"gradle/reactor.properties",
			"""
			reactor.name=acme
			reactor.group=com.acme
			reactor.base.package=com.acme
			reactor.modules.dir=../mono
			reactor.target.jdk=21
			reactor.test.framework=junit
			reactor.java.automatic-module-name=auto
			reactor.version.tag-based=false
			""".trimIndent() + "\n"
		)

		// 1. Groovy declared before publishing-conventions still gets Git version (1.0.1), Automatic-Module-Name, JUnit tests, and JMH
		val run = parentDir.gradleRunner(":acme-app:test", ":acme-app:jar", ":acme-app:compileJmhJava", ":acme-bom:generatePomFileForMavenPublication").buildOk()
		assertTrue(run.output.contains("acme-app (v1.0.1) -> Open-Source latest-jdk21"), run.output)
		val jar = File(app, "build/libs").listFiles()!!.first { it.name.endsWith(".jar") && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") }
		ZipFile(jar).use { zip ->
			val mf = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).bufferedReader().readText()
			assertTrue(mf.contains("Automatic-Module-Name: com.acme.app"), mf)
		}

		// 2. Short-name bomExcludes("skip") excludes acme-skip while keeping acme-core and acme-app
		val bomPom = File(bom, "build/publications/maven/pom-default.xml").readText()
		assertTrue(bomPom.contains("<artifactId>acme-core</artifactId>"), bomPom)
		assertTrue(bomPom.contains("<artifactId>acme-app</artifactId>"), bomPom)
		assertFalse(bomPom.contains("<artifactId>acme-skip</artifactId>"), bomPom)

		// 3. -Preactor.jmh.enabled=false evaluates cleanly without UnknownConfigurationException on jmhModules / jmhImplementation
		parentDir.gradleRunner(":acme-app:test", "--dry-run", "-Preactor.jmh.enabled=false").buildOk()
	}
}
