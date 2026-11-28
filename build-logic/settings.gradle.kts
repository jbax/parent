rootProject.name = "build-logic"

plugins {
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

/// build-logic cannot apply its own org.jbax.shared-catalogs plugin, so it reads the parent catalog directly.
dependencyResolutionManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
	}
	versionCatalogs {
		create("libs") { from(files("../gradle/libs.versions.toml")) }
	}
}
