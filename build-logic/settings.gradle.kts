rootProject.name = "build-logic"

plugins {
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

/// build-logic owns its own gradle/libs.versions.toml (auto-loaded as `libs`), isolated from consumer catalogs.
dependencyResolutionManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
	}
}
