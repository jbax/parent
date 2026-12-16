package org.jbax

import org.gradle.api.*
import org.gradle.api.initialization.*
import org.gradle.api.model.*
import org.gradle.api.plugins.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.testing.*
import org.gradle.api.tasks.testing.testng.*
import java.io.*
import java.lang.classfile.*
import java.util.concurrent.atomic.*

object StrictTestEnforcement {
	const val PROPERTY_NAME = "enforceStrictTests"
	const val TESTNG_GUARDS_RESOURCE = "org/jbax/testguards/testng-guards.jar"
	private const val PROPAGATED_MARKER = "org.jbax.strictTests.propagated"
	private const val TESTNG_TEST_DESCRIPTOR = "Lorg/testng/annotations/Test;"

	val TESTNG_GUARD_LISTENERS = listOf("org.jbax.testguards.FailOnSkippedTestsListener", "org.jbax.testguards.ForbidDisabledTestsTransformer")

	private val FORBIDDEN_MARKER_ANNOTATIONS = mapOf(
		"Lorg/testng/annotations/Ignore;" to "@org.testng.annotations.Ignore",
		"Lorg/junit/Ignore;" to "@org.junit.Ignore",
		"Lorg/junit/jupiter/api/Disabled;" to "@org.junit.jupiter.api.Disabled"
	)

	private fun inspectAnnotations(annotations: List<java.lang.classfile.Annotation>, ownerLabel: String, violations: MutableList<String>) {
		for (ann in annotations) {
			val desc = ann.className().stringValue()
			val forbiddenName = FORBIDDEN_MARKER_ANNOTATIONS[desc]
			if (forbiddenName != null) {
				violations.add("$ownerLabel has forbidden $forbiddenName")
			} else if (desc == TESTNG_TEST_DESCRIPTOR) {
				for (element in ann.elements()) {
					val value = element.value()
					if (element.name().stringValue() == "enabled" && value is AnnotationValue.OfBoolean && !value.booleanValue()) {
						violations.add("$ownerLabel has forbidden @org.testng.annotations.Test(enabled = false)")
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
			dir.walkTopDown().filter { it.isFile && it.extension == "class" }.sortedBy { it.path }.forEach { classFile ->
				val model = cf.parse(classFile.toPath())
				val className = model.thisClass().asInternalName().replace('/', '.')
				model.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { inspectAnnotations(it.annotations(), className, violations) }
				for (method in model.methods()) {
					method.findAttribute(Attributes.runtimeVisibleAnnotations()).ifPresent { inspectAnnotations(it.annotations(), "$className#${method.methodName().stringValue()}", violations) }
				}
			}
		}
		violations.sort()
		return violations
	}

	/// Fails the build when any compiled test class contains a forbidden disable/ignore annotation.
	fun scanTestClassesForForbiddenAnnotations(testClassesDirs: Iterable<File>, moduleName: String) {
		val violations = findForbiddenTestAnnotations(testClassesDirs)
		if (violations.isNotEmpty()) fail("BUILD FAILURE [:$moduleName]: Disabled/ignored tests are forbidden (${violations.size} violation(s)):\n  - ${violations.joinToString("\n  - ")}")
	}

	internal fun ensureTestNgGuardsJar(targetFile: File): File {
		val bytes = readClasspathResourceBytes(StrictTestEnforcement::class.java, TESTNG_GUARDS_RESOURCE, "Missing embedded TestNG guard jar resource: $TESTNG_GUARDS_RESOURCE")
		if (targetFile.isFile && targetFile.length() == bytes.size.toLong() && targetFile.readBytes().contentEquals(bytes)) return targetFile
		return writeFileAtomically(targetFile, bytes)
	}

	internal fun propagateFromSettings(settings: Settings) {
		val gradleExtra = (settings.gradle as? ExtensionAware)?.extensions?.extraProperties ?: return
		if (gradleExtra.has(PROPAGATED_MARKER)) return
		gradleExtra.set(PROPAGATED_MARKER, true)
		settings.gradle.settingsEvaluated(Action<Settings> {
			if (!gradleExtra.has(PROPERTY_NAME)) extraPropertyOrNull(PROPERTY_NAME)?.let { gradleExtra.set(PROPERTY_NAME, it) }
		})
	}
}

/// Propagates `extra["enforceStrictTests"]` from `settings.gradle.kts` onto `gradle.extra`.
fun Settings.propagateStrictTestsSetting() = StrictTestEnforcement.propagateFromSettings(this)

/// Resolves strict test enforcement: CLI (`-PenforceStrictTests`/`-Preactor.test.strict`) > project `ext` > `gradle`/`settings` `extra` > `reactor.test.strict` > `true`.
fun Project.isStrictTestsEnabled(): Boolean {
	val key = StrictTestEnforcement.PROPERTY_NAME
	val cliProps = gradle.startParameter.projectProperties
	cliReactorValue(cliProps, key)?.let { return parseStrictBoolean(it, "-P$key") }
	cliReactorValue(cliProps, ReactorConfig.KEY_TEST_STRICT)?.let { return parseStrictBoolean(it, "-P${ReactorConfig.KEY_TEST_STRICT}") }
	extraPropertyOrNull(key)?.let { return parseStrictBoolean(it, "project($path).ext['$key']") }
	(gradle as? ExtensionAware)?.extraPropertyOrNull(key)?.let { return parseStrictBoolean(it, "gradle.ext['$key']") }
	return getReactorConfig().strictBoolean(ReactorConfig.KEY_TEST_STRICT) ?: true
}

/// Resolves whether executed `Test` tasks must run at least one test (`reactor.test.require-executed`, default `false` when unset).
fun Project.isRequireExecutedTestsEnabled(): Boolean = getReactorConfig().strictBoolean(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED) ?: false

private class StrictTestExecutionListener(
	private val moduleName: String,
	private val strictEnabled: Property<Boolean>,
	private val requireExecutedEnabled: Property<Boolean>,
	private val guardsJarFile: File
) : TestListener {
	private val skippedTests = ArrayList<String>()
	private val executedCount = AtomicLong(0L)
	private val strictActive = AtomicBoolean(false)

	fun onTaskStart(task: Test) {
		synchronized(skippedTests) { skippedTests.clear() }
		executedCount.set(0L)
		val active = strictEnabled.get()
		strictActive.set(active)
		if (active) {
			(task.options as? TestNGOptions)?.let { opts ->
				StrictTestEnforcement.ensureTestNgGuardsJar(guardsJarFile)
				StrictTestEnforcement.TESTNG_GUARD_LISTENERS.forEach { listener ->
					if (listener !in opts.listeners) opts.listeners.add(listener)
				}
			}
			StrictTestEnforcement.scanTestClassesForForbiddenAnnotations(task.testClassesDirs.files, moduleName)
		}
	}

	fun onTaskFinish(didWork: Boolean) {
		if (didWork && requireExecutedEnabled.get() && executedCount.get() == 0L) {
			fail("BUILD FAILURE [:$moduleName]: 0 tests executed (check --tests filter and suiteFile)")
		}
	}

	override fun beforeSuite(suite: TestDescriptor) {}
	override fun beforeTest(testDescriptor: TestDescriptor) {}

	override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
		executedCount.incrementAndGet()
		if (!strictActive.get() || result.resultType != TestResult.ResultType.SKIPPED) return
		val label = "${testDescriptor.className ?: "<unknown>"}#${testDescriptor.name}"
		val ex = result.exception
		val entry = if (ex != null) "$label (${ex.javaClass.simpleName}: ${ex.message})" else label
		synchronized(skippedTests) { skippedTests.add(entry) }
	}

	override fun afterSuite(suite: TestDescriptor, result: TestResult) {
		if (!strictActive.get()) return
		if (suite.parent == null && (result.skippedTestCount > 0 || synchronized(skippedTests) { skippedTests.isNotEmpty() })) {
			val details = synchronized(skippedTests) { skippedTests.sorted() }
			val detailText = if (details.isEmpty()) "" else ":\n  - " + details.joinToString("\n  - ")
			fail("BUILD FAILURE [:$moduleName]: ${maxOf(result.skippedTestCount, details.size.toLong())} test(s) were skipped$detailText")
		}
	}
}

private fun configureStrictTestTask(
	testTask: Test,
	moduleName: String,
	strictEnabled: Property<Boolean>,
	requireExecutedEnabled: Property<Boolean>,
	isTestNgProp: Property<Boolean>,
	guardsJarFile: File,
	objects: ObjectFactory
) {
	testTask.inputs.property(StrictTestEnforcement.PROPERTY_NAME, strictEnabled)
	testTask.inputs.property(ReactorConfig.KEY_TEST_REQUIRE_EXECUTED, requireExecutedEnabled)
	testTask.classpath += objects.fileCollection().from(strictEnabled.zip(isTestNgProp) { enabled, testNg ->
		if (enabled && testNg) listOf(guardsJarFile) else emptyList()
	})

	val listener = StrictTestExecutionListener(moduleName, strictEnabled, requireExecutedEnabled, guardsJarFile)
	testTask.doFirst { listener.onTaskStart(this as Test) }
	testTask.addTestListener(listener)
	testTask.doLast { listener.onTaskFinish(didWork) }
}

/// Attaches bytecode and runtime strict-test enforcement to all `Test` tasks in this project.
fun Project.configureStrictTestEnforcement() {
	val moduleName = project.name
	val strictEnabled = objects.property(Boolean::class.java).convention(true)
	val requireExecutedEnabled = objects.property(Boolean::class.java).convention(false)
	val guardsJarFile = rootProject.rootDir / ".gradle/strict-test-guards/testng-guards.jar"

	afterEvaluate {
		strictEnabled.set(project.isStrictTestsEnabled()); strictEnabled.finalizeValue()
		requireExecutedEnabled.set(project.isRequireExecutedTestsEnabled()); requireExecutedEnabled.finalizeValue()
	}

	val registeredTestProps = mutableListOf<Pair<Test, Property<Boolean>>>()
	tasks.withType(Test::class.java).configureEach {
		val isTestNgProp = objects.property(Boolean::class.java).convention(false)
		registeredTestProps += this to isTestNgProp
		configureStrictTestTask(this, moduleName, strictEnabled, requireExecutedEnabled, isTestNgProp, guardsJarFile, objects)
	}
	gradle.taskGraph.whenReady {
		registeredTestProps.forEach { (testTask, prop) ->
			prop.set(testTask.options is TestNGOptions)
			prop.finalizeValue()
		}
	}
}
