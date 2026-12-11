package org.jbax

plugins {
	id("org.gradle.toolchains.foojay-resolver-convention")
}

/// Registers Java toolchain downloads and wires the shared `libs` and `release` catalogs from the nearest reactor `gradle/` directory.
propagateStrictTestsSetting()
val catalogDir = resolveCatalogDirectory()

dependencyResolutionManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
	}
	versionCatalogs {
		if (catalogDir.canonicalFile != settings.rootDir.gradleDir.canonicalFile) {
			create(ReactorConfig.CATALOG_LIBS) { from(files(catalogDir / "libs.versions.toml")) }
		}
		create(ReactorConfig.CATALOG_RELEASE) { from(files(catalogDir / "release.versions.toml")) }
	}
}
