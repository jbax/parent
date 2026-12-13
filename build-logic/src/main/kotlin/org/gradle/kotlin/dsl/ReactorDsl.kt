package org.gradle.kotlin.dsl

import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.artifacts.dsl.*
import org.gradle.api.provider.*
import org.gradle.api.services.*
import org.gradle.api.tasks.testing.*
import org.jbax.*

/// Shared single-permit build service serializing tests that contend on an external resource (such as a fixed local port).
abstract class ExclusiveTestResourceService : BuildService<BuildServiceParameters.None>

/// Resolves the `testArtifacts` configuration of another reactor module (`testImplementation(testArtifacts(":base"))`).
fun DependencyHandler.testArtifacts(path: String): Dependency = project(mapOf("path" to path, "configuration" to "testArtifacts"))

private fun unwrapNotation(notation: Any): Any =
	if (notation is ProviderConvertible<*>) notation.asProvider() else notation

private fun DependencyHandler.addToNamedOrFallback(primaryConfig: String, fallbackConfigs: List<String>, notation: Any) {
	val unwrapped = unwrapNotation(notation)
	try {
		if (unwrapped is Provider<*>) addProvider(primaryConfig, unwrapped) else add(primaryConfig, unwrapped)
	} catch (_: UnknownConfigurationException) {
		fallbackConfigs.forEach { cfg ->
			if (unwrapped is Provider<*>) addProvider(cfg, unwrapped) else add(cfg, unwrapped)
		}
	}
}

/// Declares one or more optional dependencies on both `compileOnly` and `testImplementation`.
fun DependencyHandler.optionalImplementation(vararg notations: Any) {
	notations.forEach { addToNamedOrFallback(ReactorConfig.CONFIG_OPTIONAL_IMPLEMENTATION, listOf("compileOnly", "testImplementation"), it) }
}

/// Declares one or more optional API dependencies on both `compileOnlyApi` and `testImplementation`.
fun DependencyHandler.optionalApi(vararg notations: Any) {
	notations.forEach { addToNamedOrFallback(ReactorConfig.CONFIG_OPTIONAL_API, listOf("compileOnlyApi", "testImplementation"), it) }
}

/// Declares one or more dependencies on the auto-created `jmhImplementation` configuration (no-op when JMH is disabled).
fun DependencyHandler.jmhImplementation(vararg notations: Any) {
	notations.forEach { notation ->
		val unwrapped = unwrapNotation(notation)
		try {
			if (unwrapped is Provider<*>) addProvider("jmhImplementation", unwrapped) else add("jmhImplementation", unwrapped)
		} catch (_: UnknownConfigurationException) {
			return
		}
	}
}

/// Applies a BOM `platform(...)` across implementation, compileOnly, test, annotation processor, and testFixtures configurations.
fun DependencyHandler.bomPlatform(notation: Any) {
	val unwrapped = unwrapNotation(notation)
	val plat = if (unwrapped is Provider<*>) {
		@Suppress("UNCHECKED_CAST")
		platform(unwrapped as Provider<MinimalExternalModuleDependency>)
	} else {
		platform(unwrapped)
	}
	addToNamedOrFallback(
		ReactorConfig.CONFIG_BOM_PLATFORM,
		listOf("implementation", "compileOnly", "testImplementation", "annotationProcessor", "testAnnotationProcessor"),
		plat
	)
}

/// Applies a catalog BOM `platform(...)` across implementation, compileOnly, test, annotation processor, and testFixtures configurations.
fun DependencyHandler.bomPlatform(notation: Provider<MinimalExternalModuleDependency>) {
	val plat = platform(notation)
	addToNamedOrFallback(
		ReactorConfig.CONFIG_BOM_PLATFORM,
		listOf("implementation", "compileOnly", "testImplementation", "annotationProcessor", "testAnnotationProcessor"),
		plat
	)
}

private fun Project.siblingProjectDep(raw: String): Dependency =
	dependencies.project(mapOf("path" to ":${resolveSiblingModuleName(raw)}"))

/// Adds one or more sibling reactor modules to `api` (resolving exact name or `<reactor.name>-<name>`).
fun Project.apiModules(vararg modules: String) {
	modules.forEach { dependencies.add("api", siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules to `implementation` (resolving exact name or `<reactor.name>-<name>`).
fun Project.implementationModules(vararg modules: String) {
	modules.forEach { dependencies.add("implementation", siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules to `compileOnly` (resolving exact name or `<reactor.name>-<name>`).
fun Project.compileOnlyModules(vararg modules: String) {
	modules.forEach { dependencies.add("compileOnly", siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules as optional (`compileOnly` + `testImplementation`).
fun Project.optionalModules(vararg modules: String) {
	modules.forEach { dependencies.optionalImplementation(siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules as optional API (`compileOnlyApi` + `testImplementation`).
fun Project.optionalApiModules(vararg modules: String) {
	modules.forEach { dependencies.optionalApi(siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules to `testImplementation`.
fun Project.testModules(vararg modules: String) {
	modules.forEach { dependencies.add("testImplementation", siblingProjectDep(it)) }
}

/// Adds one or more sibling reactor modules' test fixtures (`testImplementation(testFixtures(project(...)))`).
fun Project.testFixturesModules(vararg modules: String) {
	modules.forEach { dependencies.add("testImplementation", dependencies.testFixtures(siblingProjectDep(it))) }
}

/// Adds one or more sibling reactor modules to `jmhImplementation` (no-op when JMH is disabled or absent).
fun Project.jmhModules(vararg modules: String) {
	if (configurations.findByName("jmhImplementation") == null) return
	modules.forEach { dependencies.add("jmhImplementation", siblingProjectDep(it)) }
}

/// Serializes this module's `Test` tasks against any other module claiming the same named resource under parallel execution.
fun Project.exclusiveTestResource(name: String) {
	val service = gradle.sharedServices.registerIfAbsent("exclusive-test-resource-$name", ExclusiveTestResourceService::class.java) {
		maxParallelUsages.set(1)
	}
	tasks.withType(Test::class.java).configureEach { usesService(service) }
}

/// Configures `maxHeapSize` on all `Test` tasks in this module (e.g. `testMaxHeap("2g")`).
fun Project.testMaxHeap(heap: String) {
	tasks.withType(Test::class.java).configureEach { maxHeapSize = heap }
}

/// Sets the `Automatic-Module-Name` JAR manifest entry for a non-JPMS module.
fun Project.automaticModuleName(name: String) {
	extensions.extraProperties["automaticModuleName"] = name
}

/// Excludes specific sibling module names from auto-populated BOM constraints in `org.jbax.bom-conventions`.
@Suppress("UNCHECKED_CAST")
fun Project.bomExcludes(vararg modules: String) {
	val key = ReactorConfig.EXTRA_BOM_EXCLUDES
	val set = if (extensions.extraProperties.has(key)) {
		extensions.extraProperties[key] as MutableSet<String>
	} else {
		linkedSetOf<String>().also { extensions.extraProperties[key] = it }
	}
	modules.forEach { set += it.removePrefix(":").trim() }
}
