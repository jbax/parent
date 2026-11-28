package org.jbax.plan

import org.jbax.*
import org.jbax.view.*

/// `release-dependencies.toml` committed with a module release tag.
data class ReleaseManifest(
	val module: String,
	val version: String,
	val jdk: Int,
	val tag: String,
	val parent: String,
	val dependencies: Map<String, String>,
	val testDependencies: Map<String, String> = emptyMap(),
	val tagFormat: String? = null
) {
	init {
		require(module.isNotBlank()) { "release module is blank" }
		require(version.isNotBlank()) { "release version is blank" }
		val expectedTag = GitRepo.releaseTag(module, jdk, version, tagFormat)
		require(tag == expectedTag) { "release tag '$tag' does not match module/jdk/version (expected '$expectedTag')" }
		require(dependencies.keys.none { it == module }) { "release manifest cannot depend on itself" }
		require(testDependencies.keys.none { it == module || it in dependencies }) {
			"release manifest testDependencies cannot duplicate module or main dependencies"
		}
		require(!version.contains('-')) { "release version '$version' must not carry a qualifier" }
	}

	fun toToml(): String = TomlDocument.create()
		.section("release")
		.set("module", module)
		.set("version", version)
		.set("jdk", jdk)
		.set("tag", tag)
		.setIfNotBlank("tagFormat", tagFormat)
		.set("parent", parent)
		.section("dependencies")
		.setAll(dependencies)
		.apply {
			if (testDependencies.isNotEmpty()) {
				section("test-dependencies").setAll(testDependencies)
			}
		}
		.render()

	companion object {
		fun readSectionEntries(tomlText: String, section: String): List<Pair<String, String>> =
			TomlDocument.parse(tomlText).entries(section)

		fun readSectionValue(tomlText: String, section: String, key: String): String? =
			TomlDocument.parse(tomlText).get(section, key)
	}
}
