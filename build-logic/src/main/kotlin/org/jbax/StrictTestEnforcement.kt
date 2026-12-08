package org.jbax

import org.gradle.api.*
import org.gradle.api.initialization.*
import org.gradle.api.plugins.*
import org.gradle.api.tasks.testing.*
import org.gradle.api.tasks.testing.testng.*
import java.io.*
import java.lang.classfile.*
import java.nio.file.*
import java.util.*
import java.util.concurrent.atomic.*

object StrictTestEnforcement {
	const val PROPERTY_NAME = "enforceStrictTests"
	const val TESTNG_GUARDS_RESOURCE = "org/jbax/testguards/testng-guards.jar"
	private const val PROPAGATED_MARKER = "org.jbax.strictTests.propagated"
	private const val TESTNG_TEST_DESCRIPTOR = "Lorg/testng/annotations/Test;"

	val TESTNG_GUARD_LISTENERS = listOf(
		"org.jbax.testguards.FailOnSkippedTestsListener",
		"org.jbax.testguards.ForbidDisabledTestsTransformer"
	)

	private val FORBIDDEN_MARKER_ANNOTATIONS = mapOf(
		"Lorg/testng/annotations/Ignore;" to "@org.testng.annotations.Ignore",
		"Lorg/junit/Ignore;" to "@org.junit.Ignore",
		"Lorg/junit/jupiter/api/Disabled;" to "@org.junit.jupiter.api.Disabled"
	)

	private fun inspectAnnotations(
		annotations: List<java.lang.classfile.Annotation>,
		ownerLabel: String,
		violations: MutableList<String>
	) {
		for (ann in annotations) {
			val desc = ann.className().stringValue()
			val forbiddenName = FORBIDDEN_MARKER_ANNOTATIONS[desc]
			if (forbiddenName != null) {
				violations.add("$ownerLabel has forbidden $forbiddenName")
			} else if (desc == TESTNG_TEST_DESCRIPTOR) {
				for (element in ann.elements()) {
					if (element.name().stringValue() == "enabled") {
						val value = element.value()
						if (value is AnnotationValue.OfBoolean && !value.booleanValue()) {
							violations.add("$ownerLabel has forbidden @org.testng.annotations.Test(enabled = false)")
						}
					}
				}
			}
		}
	}

	/// Scans compiled test classes for forbidden TestNG and JUnit disable/ignore annotations.
	fun findForbiddenTestAnnotations(testClassesDirs: Iterable<File>): List<String> {
		val violations = mutableListOf<String>()
		val cf = ClassFile.of()
		for (dir in testClassesDirs) {
			if (!dir.isDirectory) continue
			dir.walkTopDown()
				.filter { it.isFile && it.extension == "class" }
				.sortedBy { it.path }
				.forEach { classFile ->
					val model = cf.parse(classFile.toPath())
					val className = model.thisClass().asInternalName().replace('/', '.')
					model.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { attr ->
						inspectAnnotations(attr.annotations(), className, violations)
					}
					for (method in model.methods()) {
						val methodLabel = "$className#${method.methodName().stringValue()}"
						method.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { attr ->
							inspectAnnotations(attr.annotations(), methodLabel, violations)
						}
					}
				}
		}
		violations.sort()
		return violations
	}

	/// Fails the build when any compiled test class contains a forbidden disable/ignore annotation.
	fun scanTestClassesForForbiddenAnnotations(testClassesDirs: Iterable<File>, moduleName: String) {
		val violations = findForbiddenTestAnnotations(testClassesDirs)
		if (violations.isNotEmpty()) {
			throw GradleException(
				"BUILD FAILURE [:$moduleName]: Disabled/ignored tests are forbidden (${violations.size} violation(s)):\n  - " +
					violations.joinToString("\n  - ")
			)
		}
	}

	internal fun ensureTestNgGuardsJar(targetFile: File): File {
		val bytes = StrictTestEnforcement::class.java.classLoader
			.getResourceAsStream(TESTNG_GUARDS_RESOURCE)
			?.use { it.readBytes() }
			?: throw GradleException("Missing embedded TestNG guard jar resource: $TESTNG_GUARDS_RESOURCE")
		if (targetFile.isFile && targetFile.length() == bytes.size.toLong() && targetFile.readBytes().contentEquals(bytes)) {
			return targetFile
		}
		targetFile.parentFile.mkdirs()
		val tmp = File(targetFile.parentFile, "${targetFile.name}.${ProcessHandle.current().pid()}.${System.nanoTime()}.tmp")
		tmp.writeBytes(bytes)
		Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
		return targetFile
	}

	internal fun propagateFromSettings(settings: Settings) {
		val gradleExtra = (settings.gradle as? ExtensionAware)?.extensions?.extraProperties ?: return
		if (gradleExtra.has(PROPAGATED_MARKER)) return
		gradleExtra.set(PROPAGATED_MARKER, true)
		settings.gradle.settingsEvaluated(Action<Settings> {
			if (!gradleExtra.has(PROPERTY_NAME)) {
				extraPropertyOrNull(PROPERTY_NAME)?.let { gradleExtra.set(PROPERTY_NAME, it) }
			}
		})
	}
}

/// Propagates `extra["enforceStrictTests"]` from `settings.gradle.kts` onto `gradle.extra`.
fun Settings.propagateStrictTestsSetting() {
	StrictTestEnforcement.propagateFromSettings(this)
}

/// Resolves strict test enforcement: CLI (`-PenforceStrictTests`/`-Preactor.test.strict`) > project `ext` > `gradle`/`settings` `extra` > `reactor.test.strict` > `true`.
fun Project.isStrictTestsEnabled(): Boolean {
	val key = StrictTestEnforcement.PROPERTY_NAME
	val cliProps = gradle.startParameter.projectProperties
	cliReactorValue(cliProps, key)?.trim()?.takeIf { it.isNotEmpty() }?.let {
		return parseStrictBoolean(it, "-P$key")
	}
	cliReactorValue(cliProps, ReactorConfig.KEY_TEST_STRICT)?.trim()?.takeIf { it.isNotEmpty() }?.let {
		return parseStrictBoolean(it, "-P${ReactorConfig.KEY_TEST_STRICT}")
	}
	extraPropertyOrNull(key)?.let {
		return parseStrictBoolean(it, "project($path).ext['$key']")
	}
	(gradle as? ExtensionAware)?.extraPropertyOrNull(key)?.let {
		return parseStrictBoolean(it, "gradle.ext['$key']")
	}
	return getReactorConfig().strictBoolean(ReactorConfig.KEY_TEST_STRICT) ?: true
}

/// Resolves whether executed `Test` tasks must run at least one test (`reactor.test.require-executed`, default `false` when unset).
fun Project.isRequireExecutedTestsEnabled(): Boolean =
	getReactorConfig().strictBoolean(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED) ?: false

/// Attaches bytecode and runtime strict-test enforcement to all `Test` tasks in this project.
fun Project.configureStrictTestEnforcement() {
	val moduleName = project.name
	val projectPath = project.path
	val strictEnabled = project.provider { project.isStrictTestsEnabled() }
	val requireExecutedEnabled = project.provider { project.isRequireExecutedTestsEnabled() }
	val guardsJarLocation = project.layout.buildDirectory.file("strict-test-guards/testng-guards.jar")

	tasks.withType(Test::class.java).configureEach {
		val testTask = this
		inputs.property(StrictTestEnforcement.PROPERTY_NAME, strictEnabled)
		inputs.property(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED, requireExecutedEnabled)
		classpath += project.files(strictEnabled.map { enabled ->
			if (enabled && testTask.options is TestNGOptions) {
				listOf(StrictTestEnforcement.ensureTestNgGuardsJar(guardsJarLocation.get().asFile))
			} else {
				emptyList()
			}
		})

		val skippedTests = Collections.synchronizedList(mutableListOf<String>())
		val executedCount = AtomicLong(0L)
		var strictActive = false

		doFirst {
			skippedTests.clear()
			executedCount.set(0L)
			strictActive = strictEnabled.get()
			if (strictActive) {
				StrictTestEnforcement.scanTestClassesForForbiddenAnnotations(testClassesDirs.files, moduleName)
			}
		}

		addTestListener(object : TestListener {
			override fun beforeSuite(suite: TestDescriptor) {}
			override fun beforeTest(testDescriptor: TestDescriptor) {}

			override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
				executedCount.incrementAndGet()
				if (!strictActive || result.resultType != TestResult.ResultType.SKIPPED) return
				val label = "${testDescriptor.className ?: "<unknown>"}#${testDescriptor.name}"
				val ex = result.exception
				skippedTests.add(if (ex != null) "$label (${ex.javaClass.simpleName}: ${ex.message})" else label)
			}

			override fun afterSuite(suite: TestDescriptor, result: TestResult) {
				if (!strictActive) return
				if (suite.parent == null && (result.skippedTestCount > 0 || skippedTests.isNotEmpty())) {
					val details = synchronized(skippedTests) { skippedTests.sorted() }
					val detailText = if (details.isEmpty()) "" else ":\n  - " + details.joinToString("\n  - ")
					throw GradleException(
						"BUILD FAILURE [:$moduleName]: ${maxOf(result.skippedTestCount, details.size.toLong())} test(s) were skipped$detailText"
					)
				}
			}
		})

		doLast {
			if (didWork && requireExecutedEnabled.get() && executedCount.get() == 0L) {
				throw GradleException("BUILD FAILURE [:$moduleName]: 0 tests executed (check --tests filter and suiteFile)")
			}
		}
	}

	gradle.taskGraph.whenReady {
		val projectTests = allTasks.filterIsInstance<Test>().filter { it.project.path == projectPath }
		if (projectTests.isEmpty() || !strictEnabled.get()) return@whenReady
		projectTests.forEach { testTask ->
			(testTask.options as? TestNGOptions)?.listeners?.addAll(StrictTestEnforcement.TESTNG_GUARD_LISTENERS)
		}
	}
}
