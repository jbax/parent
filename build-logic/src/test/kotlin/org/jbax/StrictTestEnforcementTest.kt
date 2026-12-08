package org.jbax

import org.gradle.api.*
import org.gradle.api.plugins.*
import org.gradle.testfixtures.*
import org.jbax.testguards.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import org.testng.*
import org.testng.annotations.*
import java.io.*
import java.lang.reflect.*
import java.util.jar.*
import javax.tools.*

class StrictTestEnforcementTest {
	@TempDir lateinit var tempDir: File

	private fun compileSources(outDir: File, sources: Map<String, String>): File {
		val srcRoot = File(tempDir, "src-${System.nanoTime()}").apply { mkdirs() }
		val junit4Stubs = mapOf(
			"org/junit/Ignore.java" to "package org.junit;\nimport java.lang.annotation.*;\n@Retention(RetentionPolicy.RUNTIME)\npublic @interface Ignore { String value() default \"\"; }\n",
			"org/junit/Test.java" to "package org.junit;\nimport java.lang.annotation.*;\n@Retention(RetentionPolicy.RUNTIME)\npublic @interface Test {}\n"
		)
		val files = (junit4Stubs + sources).map { (relPath, content) ->
			File(srcRoot, relPath).apply {
				parentFile.mkdirs()
				writeText(content)
			}
		}
		outDir.mkdirs()
		val compiler = ToolProvider.getSystemJavaCompiler()
			?: error("System Java compiler is required for bytecode scanner tests")
		val err = ByteArrayOutputStream()
		val args = listOf(
			"-cp", System.getProperty("java.class.path"),
			"-d", outDir.absolutePath
		) + files.map { it.absolutePath }
		val exit = compiler.run(null, null, err, *args.toTypedArray())
		assertEquals(0, exit, "javac failed:\n${err.toString(Charsets.UTF_8)}")
		return outDir
	}

	@org.junit.jupiter.api.Test
	fun `bytecode scanner detects forbidden TestNG, JUnit 4, and JUnit 5 annotations`() {
		val classesDir = compileSources(
			File(tempDir, "forbidden-classes"),
			mapOf(
				"sample/pkgignored/package-info.java" to """
					@org.testng.annotations.Ignore
					package sample.pkgignored;
				""".trimIndent() + "\n",
				"sample/TestNgCases.java" to """
					package sample;
					import org.testng.annotations.*;
					@Ignore
					public class TestNgCases {
						@Test(enabled = false)
						public void disabledMethod() {}

						@Ignore
						@Test
						public void ignoredMethod() {}

						@Test(enabled = true)
						public void enabledMethod() {}
					}
				""".trimIndent() + "\n",
				"sample/TestNgClassDisabled.java" to """
					package sample;
					import org.testng.annotations.*;
					@Test(enabled = false)
					public class TestNgClassDisabled {
						public void someTest() {}
					}
				""".trimIndent() + "\n",
				"sample/JUnit4Cases.java" to """
					package sample;
					@org.junit.Ignore("class reason")
					public class JUnit4Cases {
						@org.junit.Ignore("method reason")
						@org.junit.Test
						public void ignoredMethod() {}
					}
				""".trimIndent() + "\n",
				"sample/JUnit5Cases.java" to """
					package sample;
					@org.junit.jupiter.api.Disabled("class reason")
					class JUnit5Cases {
						@org.junit.jupiter.api.Disabled("method reason")
						@org.junit.jupiter.api.Test
						void disabledMethod() {}
					}
				""".trimIndent() + "\n"
			)
		)

		val violations = StrictTestEnforcement.findForbiddenTestAnnotations(listOf(classesDir))
		assertEquals(
			listOf(
				"sample.JUnit4Cases has forbidden @org.junit.Ignore",
				"sample.JUnit4Cases#ignoredMethod has forbidden @org.junit.Ignore",
				"sample.JUnit5Cases has forbidden @org.junit.jupiter.api.Disabled",
				"sample.JUnit5Cases#disabledMethod has forbidden @org.junit.jupiter.api.Disabled",
				"sample.TestNgCases has forbidden @org.testng.annotations.Ignore",
				"sample.TestNgCases#disabledMethod has forbidden @org.testng.annotations.Test(enabled = false)",
				"sample.TestNgCases#ignoredMethod has forbidden @org.testng.annotations.Ignore",
				"sample.TestNgClassDisabled has forbidden @org.testng.annotations.Test(enabled = false)",
				"sample.pkgignored.package-info has forbidden @org.testng.annotations.Ignore"
			),
			violations
		)

		val err = assertThrows(GradleException::class.java) {
			StrictTestEnforcement.scanTestClassesForForbiddenAnnotations(listOf(classesDir), "demo")
		}
		assertTrue(err.message!!.contains("BUILD FAILURE [:demo]"), err.message)
		assertTrue(err.message!!.contains("9 violation(s)"), err.message)
	}

	@org.junit.jupiter.api.Test
	fun `bytecode scanner allows clean TestNG, JUnit 4, and JUnit 5 classes`() {
		val classesDir = compileSources(
			File(tempDir, "clean-classes"),
			mapOf(
				"sample/CleanTestNg.java" to """
					package sample;
					import org.testng.annotations.*;
					public class CleanTestNg {
						@Test public void one() {}
						@Test(enabled = true) public void two() {}
					}
				""".trimIndent() + "\n",
				"sample/CleanJUnit4.java" to """
					package sample;
					public class CleanJUnit4 {
						@org.junit.Test public void one() {}
					}
				""".trimIndent() + "\n",
				"sample/CleanJUnit5.java" to """
					package sample;
					class CleanJUnit5 {
						@org.junit.jupiter.api.Test void one() {}
					}
				""".trimIndent() + "\n"
			)
		)

		assertEquals(emptyList<String>(), StrictTestEnforcement.findForbiddenTestAnnotations(listOf(classesDir)))
		assertDoesNotThrow {
			StrictTestEnforcement.scanTestClassesForForbiddenAnnotations(listOf(classesDir), "clean")
		}
	}

	@Ignore
	private class SampleIgnoredClass {
		@Suppress("unused")
		fun run() {}
	}

	private class SampleAnnotatedMethods {
		@Ignore
		@Suppress("unused")
		fun ignoredMethod() {}

		@Suppress("unused")
		fun normalMethod() {}
	}

	private fun testAnnotationProxy(enabled: Boolean): ITestAnnotation =
		Proxy.newProxyInstance(
			ITestAnnotation::class.java.classLoader,
			arrayOf(ITestAnnotation::class.java)
		) { _, method, _ ->
			when (method.name) {
				"getEnabled" -> enabled
				else -> null
			}
		} as ITestAnnotation

	@org.junit.jupiter.api.Test
	fun `ForbidDisabledTestsTransformer rejects ignored and disabled TestNG targets`() {
		val transformer = ForbidDisabledTestsTransformer()
		val ignoredMethod = SampleAnnotatedMethods::class.java.getDeclaredMethod("ignoredMethod")
		val normalMethod = SampleAnnotatedMethods::class.java.getDeclaredMethod("normalMethod")

		val classErr = assertThrows(IllegalStateException::class.java) {
			transformer.transform(testAnnotationProxy(true), SampleIgnoredClass::class.java, null, null)
		}
		assertTrue(classErr.message!!.contains("@Ignore"), classErr.message)

		val methodErr = assertThrows(IllegalStateException::class.java) {
			transformer.transform(testAnnotationProxy(true), null, null, ignoredMethod)
		}
		assertTrue(methodErr.message!!.contains("ignoredMethod"), methodErr.message)

		val disabledErr = assertThrows(IllegalStateException::class.java) {
			transformer.transform(testAnnotationProxy(false), null, null, normalMethod)
		}
		assertTrue(disabledErr.message!!.contains("enabled = false"), disabledErr.message)

		assertDoesNotThrow {
			transformer.transform(testAnnotationProxy(true), SampleAnnotatedMethods::class.java, null, normalMethod)
		}
	}

	public class DirectPassTestNgSuite {
		@org.testng.annotations.Test
		fun passes() {}
	}

	public class DirectSkipTestNgSuite {
		@org.testng.annotations.Test
		fun skippedWithCause() {
			throw SkipException("not ready")
		}
	}

	@org.junit.jupiter.api.Test
	fun `FailOnSkippedTestsListener fails only when TestNG suite reports skipped tests`() {
		fun runTestNg(testClass: Class<*>) {
			val ng = TestNG()
			ng.setUseDefaultListeners(false)
			ng.setOutputDirectory(File(tempDir, "testng-out-${System.nanoTime()}").absolutePath)
			ng.setTestClasses(arrayOf(testClass))
			ng.addListener(FailOnSkippedTestsListener())
			ng.run()
		}

		assertDoesNotThrow { runTestNg(DirectPassTestNgSuite::class.java) }

		val err = assertThrows(AssertionError::class.java) {
			runTestNg(DirectSkipTestNgSuite::class.java)
		}
		assertTrue(err.message!!.contains("1 test(s) were skipped"), err.message)
		assertTrue(err.message!!.contains("skippedWithCause (SkipException: not ready)"), err.message)
	}

	@org.junit.jupiter.api.Test
	fun `enforceStrictTests precedence follows CLI over project ext over gradle ext over reactor properties over default true`() {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		val gradleExtra = (project.gradle as ExtensionAware).extensions.extraProperties
		val reactorProps = File(tempDir, "gradle/reactor.properties").apply { parentFile.mkdirs() }

		assertTrue(project.isStrictTestsEnabled())

		reactorProps.writeText("${ReactorConfig.KEY_TEST_STRICT}=false\n")
		assertFalse(project.isStrictTestsEnabled())

		gradleExtra.set(StrictTestEnforcement.PROPERTY_NAME, true)
		assertTrue(project.isStrictTestsEnabled())

		reactorProps.writeText("${ReactorConfig.KEY_TEST_STRICT}=true\n")
		gradleExtra.set(StrictTestEnforcement.PROPERTY_NAME, false)
		assertFalse(project.isStrictTestsEnabled())

		project.extensions.extraProperties.set(StrictTestEnforcement.PROPERTY_NAME, true)
		assertTrue(project.isStrictTestsEnabled())

		project.extensions.extraProperties.set(StrictTestEnforcement.PROPERTY_NAME, false)
		assertFalse(project.isStrictTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(StrictTestEnforcement.PROPERTY_NAME to "true")
		assertTrue(project.isStrictTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(ReactorConfig.KEY_TEST_STRICT to "true")
		assertTrue(project.isStrictTestsEnabled())

		project.extensions.extraProperties.set(StrictTestEnforcement.PROPERTY_NAME, true)
		project.gradle.startParameter.projectProperties = mapOf(StrictTestEnforcement.PROPERTY_NAME to "false")
		assertFalse(project.isStrictTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(ReactorConfig.KEY_TEST_STRICT to "false")
		assertFalse(project.isStrictTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(StrictTestEnforcement.PROPERTY_NAME to "maybe")
		val err = assertThrows(GradleException::class.java) { project.isStrictTestsEnabled() }
		assertTrue(err.message!!.contains("Invalid boolean"), err.message)
	}

	@org.junit.jupiter.api.Test
	fun `embedded TestNG guards jar extracts cleanly and is idempotent`() {
		val jarFile = File(tempDir, "guards/testng-guards.jar")
		val first = StrictTestEnforcement.ensureTestNgGuardsJar(jarFile)
		assertTrue(first.isFile)
		val entries = JarFile(first).use { jar -> jar.entries().toList().map { it.name }.toSet() }
		assertTrue("org/jbax/testguards/FailOnSkippedTestsListener.class" in entries, entries.toString())
		assertTrue("org/jbax/testguards/ForbidDisabledTestsTransformer.class" in entries, entries.toString())

		val fixedTime = 1_700_000_000_000L
		assertTrue(first.setLastModified(fixedTime))
		StrictTestEnforcement.ensureTestNgGuardsJar(jarFile)
		assertEquals(fixedTime, first.lastModified(), "Unchanged jar should not be rewritten")
	}

	@org.junit.jupiter.api.Test
	fun `require-executed precedence follows CLI over reactor properties over default false`() {
		val project = ProjectBuilder.builder().withProjectDir(tempDir).build()
		val reactorProps = File(tempDir, "gradle/reactor.properties").apply { parentFile.mkdirs() }

		assertFalse(project.isRequireExecutedTestsEnabled())

		reactorProps.writeText("${ReactorConfig.KEY_TEST_REQUIRE_EXECUTED}=true\n")
		assertTrue(project.isRequireExecutedTestsEnabled())

		reactorProps.writeText("${ReactorConfig.KEY_TEST_REQUIRE_EXECUTED}=false\n")
		assertFalse(project.isRequireExecutedTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED to "true")
		assertTrue(project.isRequireExecutedTestsEnabled())

		reactorProps.writeText("${ReactorConfig.KEY_TEST_REQUIRE_EXECUTED}=true\n")
		project.gradle.startParameter.projectProperties = mapOf(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED to "false")
		assertFalse(project.isRequireExecutedTestsEnabled())

		project.gradle.startParameter.projectProperties = mapOf(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED to "invalid")
		val err = assertThrows(GradleException::class.java) { project.isRequireExecutedTestsEnabled() }
		assertTrue(err.message!!.contains("Invalid boolean"), err.message)
	}
}
