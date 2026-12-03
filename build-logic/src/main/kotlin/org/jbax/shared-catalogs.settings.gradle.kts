package org.jbax

import org.gradle.api.*

plugins {
	id("org.gradle.toolchains.foojay-resolver-convention")
}

/// Registers java toolchain downloads and wires the shared `libs` and `release` catalogs from the nearest reactor `gradle/` directory
propagateStrictTestsSetting()
val reactorBuildDirectory = reactorBuildDirectoryName()
val catalogSearchDirs = listOf(
	File(settings.rootDir, "gradle"),
	File(settings.rootDir, "../gradle"),
	File(settings.rootDir, "../$reactorBuildDirectory/gradle")
)
val catalogDir = catalogSearchDirs.firstOrNull { File(it, "libs.versions.toml").isFile }
	?: throw GradleException(
		"org.jbax.shared-catalogs could not find libs.versions.toml. Searched: ${catalogSearchDirs.joinToString { it.canonicalPath }}. " +
			"Set ${ReactorConfig.KEY_BUILD_DIR} to the reactor build directory name in gradle/reactor.properties or pass -P${ReactorConfig.KEY_BUILD_DIR}=<dir>."
	)

dependencyResolutionManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
	}
	versionCatalogs {
		if (!File(settings.rootDir, "gradle/libs.versions.toml").isFile) {
			create("libs") { from(files(File(catalogDir, "libs.versions.toml"))) }
		}
		create("release") { from(files(File(catalogDir, "release.versions.toml"))) }
	}
}
