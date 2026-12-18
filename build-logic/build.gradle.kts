import org.gradle.jvm.tasks.*
import org.gradle.plugin.use.*
import org.gradle.process.*
import org.jetbrains.kotlin.gradle.dsl.*

plugins {
	id("org.jetbrains.kotlin.jvm") version embeddedKotlinVersion
	id("org.jetbrains.kotlin.plugin.sam.with.receiver") version embeddedKotlinVersion
	`java-gradle-plugin`
}

samWithReceiver {
	annotation("org.gradle.api.HasImplicitReceiver")
}

val testGuards = sourceSets.create("testGuards")

/// Resolves a `[plugins]` alias to its marker coordinate, so `libs.versions.toml` needs no duplicate `[libraries]` entries.
fun pluginArtifact(plugin: Provider<PluginDependency>): Provider<String> =
	plugin.map { "${it.pluginId}:${it.pluginId}.gradle.plugin:${it.version.requiredVersion}" }

dependencies {
	"testGuardsCompileOnly"(libs.testng)

	implementation(libs.jackson.databind)
	implementation(libs.jackson.module.kotlin)
	implementation(libs.jackson.dataformat.toml)
	implementation(libs.commons.configuration2)
	implementation(libs.javaparser.core)
	implementation(libs.commonmark)
	implementation(pluginArtifact(libs.plugins.foojay))
	implementation(pluginArtifact(libs.plugins.shadow))
	implementation(pluginArtifact(libs.plugins.spotbugs))
	implementation(pluginArtifact(libs.plugins.cpd)) {
		exclude(group = "net.sourceforge.pmd")
	}
	implementation(pluginArtifact(libs.plugins.bnd))

	testImplementation(libs.junit.jupiter)
	testImplementation(libs.testng)
	testImplementation(testGuards.output)
	testImplementation(gradleTestKit())
	testImplementation(libs.wiremock.standalone)
	testImplementation(fileTree(File(gradle.gradleHomeDir, "lib/plugins")) { include("bcpg-*.jar", "bcprov-*.jar", "bcutil-*.jar") })
	testRuntimeOnly(libs.junit.platform.launcher)
}

val testGuardsJar = tasks.register<Jar>("testGuardsJar") {
	archiveFileName.set("testng-guards.jar")
	destinationDirectory.set(layout.buildDirectory.dir("generated-test-guards"))
	from(testGuards.output)
}

tasks.processResources {
	from(testGuardsJar) {
		into("org/jbax/testguards")
	}
}

tasks.test {
	useJUnitPlatform()
	maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
	val runtimeCp = configurations.runtimeClasspath
	jvmArgumentProviders.add(CommandLineArgumentProvider {
		listOf("-DbuildLogic.runtimeClasspath=${runtimeCp.get().asPath}")
	})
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
	options.release.set(if (name == "compileTestGuardsJava") 11 else bytecodeTarget)
}

gradlePlugin {
	plugins {
		register("bomConventions") { id = "org.jbax.bom-conventions"; implementationClass = "org.jbax.BomConventionsPlugin" }
		register("internalConventions") { id = "org.jbax.internal-conventions"; implementationClass = "org.jbax.InternalConventionsPlugin" }
		register("javaConventions") { id = "org.jbax.java-conventions"; implementationClass = "org.jbax.JavaConventionsPlugin" }
		register("publishingConventions") { id = "org.jbax.publishing-conventions"; implementationClass = "org.jbax.PublishingConventionsPlugin" }
		register("reactorConventions") { id = "org.jbax.reactor-conventions"; implementationClass = "org.jbax.ReactorConventionsPlugin" }
		register("reactorView") { id = "org.jbax.reactor-view"; implementationClass = "org.jbax.ReactorViewSettingsPlugin" }
		register("shadingConventions") { id = "org.jbax.shading-conventions"; implementationClass = "org.jbax.ShadingConventionsPlugin" }
		register("sharedCatalogs") { id = "org.jbax.shared-catalogs"; implementationClass = "org.jbax.SharedCatalogsSettingsPlugin" }
		register("staticAnalysisConventions") { id = "org.jbax.static-analysis-conventions"; implementationClass = "org.jbax.StaticAnalysisConventionsPlugin" }
		register("testingConventions") { id = "org.jbax.testing-conventions"; implementationClass = "org.jbax.TestingConventionsPlugin" }
		register("versioningConventions") { id = "org.jbax.versioning-conventions"; implementationClass = "org.jbax.VersioningConventionsPlugin" }
	}
}
