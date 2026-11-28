/// Root project name comes from reactor.name across the layered reactor properties files.
rootProject.name = providers.gradleProperty("reactor.name").getOrElse(
	java.util.Properties().apply {
		listOf(
			"gradle/reactor.common.properties",
			"gradle/reactor.properties",
			"gradle/reactor.local.properties",
			"gradle.properties",
			"gradle.view.properties"
		).forEach { name ->
			File(rootDir, name).takeIf { it.isFile }?.reader(Charsets.UTF_8)?.use { load(it) }
		}
	}.getProperty("reactor.name", "reactor")
)

pluginManagement {
	includeBuild("build-logic")
}

plugins {
	id("org.jbax.reactor-view")
	id("org.jbax.shared-catalogs")
}
