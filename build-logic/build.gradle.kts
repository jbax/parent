import org.gradle.plugin.use.*
import org.jetbrains.kotlin.gradle.dsl.*

plugins {
	`kotlin-dsl`
}

/// Resolves a `[plugins]` alias to its marker coordinate, so `libs.versions.toml` needs no duplicate `[libraries]` entries.
fun pluginArtifact(plugin: Provider<PluginDependency>): Provider<String> =
	plugin.map { "${it.pluginId}:${it.pluginId}.gradle.plugin:${it.version.requiredVersion}" }

dependencies {
	implementation(pluginArtifact(libs.plugins.foojay))
	implementation(pluginArtifact(libs.plugins.shadow))
	implementation(pluginArtifact(libs.plugins.spotbugs))
	implementation(pluginArtifact(libs.plugins.cpd))

	testImplementation(libs.junit.jupiter)
	testImplementation(gradleTestKit())
	testImplementation(libs.wiremock.standalone)
	testImplementation(fileTree(File(gradle.gradleHomeDir, "lib/plugins")) { include("bcpg-*.jar", "bcprov-*.jar", "bcutil-*.jar") })
	testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
	useJUnitPlatform()
}

val jdkVersion = libs.versions.java.get().toInt()
val bytecodeTarget = minOf(jdkVersion, JvmTarget.entries.mapNotNull { it.target.toIntOrNull() }.max())

kotlin {
	jvmToolchain(jdkVersion)
	compilerOptions {
		jvmTarget.set(JvmTarget.fromTarget(bytecodeTarget.toString()))
	}
}

tasks.withType<JavaCompile>().configureEach {
	options.release.set(bytecodeTarget)
}


