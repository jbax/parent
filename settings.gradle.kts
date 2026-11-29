/// Root project name comes from reactor.name across the layered reactor properties files, including the
/// `reactor.local.properties` files carried by `reactor.extensions.dir` folders.
rootProject.name = providers.gradleProperty("reactor.name").getOrElse(
	java.util.Properties().apply {
		fun loadIfPresent(file: File) {
			file.takeIf { it.isFile }?.reader(Charsets.UTF_8)?.use { load(it) }
		}
		listOf(
			"gradle/reactor.common.properties",
			"gradle/reactor.properties",
			"gradle/reactor.local.properties"
		).forEach { name -> loadIfPresent(File(rootDir, name)) }
		getProperty("reactor.extensions.dir").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { dir ->
			val resolved = File(dir).let { if (it.isAbsolute) it else File(rootDir, dir) }
			loadIfPresent(File(resolved, "reactor.local.properties"))
		}
		listOf(
			"gradle.properties",
			"gradle.view.properties"
		).forEach { name -> loadIfPresent(File(rootDir, name)) }
	}.getProperty("reactor.name", "reactor")
)

pluginManagement {
	includeBuild("build-logic")
}

plugins {
	id("org.jbax.reactor-view")
	id("org.jbax.shared-catalogs")
}
