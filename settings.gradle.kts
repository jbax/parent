pluginManagement {
	repositories {
		mavenCentral()
		gradlePluginPortal()
	}
	includeBuild("build-logic")
}

plugins {
	id("org.jbax.reactor-view")
	id("org.jbax.shared-catalogs")
}
