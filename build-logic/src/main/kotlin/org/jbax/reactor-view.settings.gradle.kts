package org.jbax

import org.gradle.api.*
import org.jbax.view.*

/// Reactor module selection: includes all sibling modules or a focused `reactor.view` slice.
propagateStrictTestsSetting()
val reactorConfig = getReactorConfig()
if (!reactorConfig.rawValue(ReactorConfig.KEY_DEPS_BINARY).isNullOrBlank()) {
	val reactorGroup = reactorConfig.rawValue(ReactorConfig.KEY_GROUP)?.trim().orEmpty()
	dependencyResolutionManagement {
		repositories {
			mavenLocal {
				if (reactorGroup.isNotEmpty()) {
					content { includeGroup(reactorGroup) }
				}
			}
		}
	}
}
val ignoredDirectories = reactorConfig.ignoredDirs()
val modulesDirectory = getReactorSetting(ReactorConfig.KEY_MODULES_DIR) ?: reactorConfig.value(ReactorConfig.KEY_MODULES_DIR, "..")
val reactorRoot = resolvePath(rootDir, modulesDirectory)

val discoveredModules = discoverReactorModules(reactorRoot, ignoredDirectories)
	.filterNot { it.canonicalFile == rootDir.canonicalFile }
val nestedBuilds = discoveredModules.filter { it.isNestedBuild() }
val reactorModules = discoveredModules.filterNot { it in nestedBuilds }.associateBy { it.name }

val viewSeeds = getReactorSetting(ReactorConfig.KEY_VIEW)
	?.let(::parseCsvList)
	?.map { it.removePrefix(":") }
	?.filter { it.isNotEmpty() && it !in ignoredDirectories }
	?.distinct()
	?: emptyList()

val viewKind = ReactorViewKind.parseOrNull(getReactorSetting(ReactorConfig.KEY_VIEW_KIND))
val explicitCliView = gradle.startParameter.projectProperties.containsKey(ReactorConfig.KEY_VIEW) ||
	System.getProperty(ReactorConfig.KEY_VIEW) != null
val worktreeManifestModules = if (viewKind == ReactorViewKind.WORKTREE && !explicitCliView) {
	ViewManifest.readOrNull(rootDir)?.modules?.filter { it in reactorModules }.orEmpty()
} else {
	emptyList()
}

val includeNestedBuilds = reactorConfig.value(ReactorConfig.KEY_NESTED_BUILDS, "true").toBoolean()

if (viewSeeds.isEmpty() && worktreeManifestModules.isEmpty()) {
	if (includeNestedBuilds) {
		nestedBuilds.sortedBy { it.name }.forEach { build ->
			println("Reactor: linking nested build ${build.name}")
			includeBuild(build.absolutePath)
		}
	} else if (nestedBuilds.isNotEmpty()) {
		println("Reactor: nested builds disabled (${ReactorConfig.KEY_NESTED_BUILDS}=false)")
	}
	reactorModules.values.forEach { module ->
		println("Reactor: linking ${module.name}")
		include(module.name)
		project(":${module.name}").projectDir = module
	}
} else {
	val nestedSeeds = viewSeeds.filter { seed -> nestedBuilds.any { it.name == seed } }
	val topSeeds = viewSeeds.filterNot { it in nestedSeeds }

	nestedSeeds.sorted().forEach { seed ->
		val build = nestedBuilds.first { it.name == seed }
		println("Reactor view: linking nested build ${build.name}")
		includeBuild(build.absolutePath)
	}

	if (topSeeds.isEmpty() && worktreeManifestModules.isEmpty()) {
		if (nestedSeeds.isEmpty()) {
			throw GradleException(
				"${ReactorConfig.KEY_VIEW}: none of ${viewSeeds.joinToString(", ") { ":$it" }} exists in the reactor. " +
					"Available modules: ${(reactorModules.keys + nestedBuilds.map { it.name }).sorted().joinToString(", ")}"
			)
		}
	} else {
		val dependents = isReactorFlagSet(ReactorConfig.KEY_VIEW_DEPENDENTS)
		val seedModules = reactorViewModules(reactorModules, topSeeds, dependents)
		val viewModules = (seedModules + worktreeManifestModules).distinct()
		topSeeds.filter { it !in reactorModules }.forEach {
			println("Reactor view: warning - '$it' has no ${ReactorConfig.FILE_BUILD} in the reactor, skipping")
		}
		if (viewModules.isEmpty()) {
			throw GradleException(
				"${ReactorConfig.KEY_VIEW}: none of ${topSeeds.joinToString(", ") { ":$it" }} exists in the reactor. " +
					"Available modules: ${reactorModules.keys.sorted().joinToString(", ")}"
			)
		}
		missingProjectDependencies(reactorModules.values.filter { it.name in viewModules }, viewModules.toSet())
			.forEach { println("Reactor view: warning - $it, which is not present next to the build root") }
		val seedLabel = topSeeds.ifEmpty { worktreeManifestModules }
		println(
			"Reactor view: ${if (dependents) "dependents of" else "dependencies of"} " +
				"${seedLabel.joinToString(", ") { ":$it" }} -> ${viewModules.size} module(s): ${viewModules.joinToString(", ")}"
		)
		viewModules.forEach { module ->
			include(module)
			project(":$module").projectDir = reactorModules.getValue(module)
		}
	}
}
