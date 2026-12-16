# Shading and non-modular dependencies

[JavaConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/JavaConventionsPlugin.kt) enables `modularity.inferModulePath = true`. [ShadingSupport.kt](../build-logic/src/main/kotlin/org/jbax/ShadingSupport.kt) provides three shading modes and two module-path helpers for non-JPMS dependencies, split-package SPI libraries, and standalone CLI or Java agent jars.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Strategy 1: Embed and relocate a non-JPMS library inside your module (`shadeEmbed`)

Embed a non-modular jar internally inside `:regex` with relocated packages:

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	isOss.set(true)
}

dependencies {
	shadeEmbed(libs.re2j)
}
```

Running `./gradlew :regex:build` handles six steps automatically:

1. Embeds only explicitly declared jars (non-transitive)
2. Inspects `.class` entries for shortest owned package roots (`relocationRoots` in [ShadingSupport.kt](../build-logic/src/main/kotlin/org/jbax/ShadingSupport.kt)), avoiding over-folding into JDK packages such as `org.w3c` and refusing classes already under `reactor.base.package`
3. Relocates classes into `<reactor.base.package>.<module>.shaded.<lib>` (for example `com.google.re2j.*` -> `com.acme.regex.shaded.re2j.*`)
4. Passes `--patch-module com.acme.regex=<relocated-classes-dir>` to `compileJava` and `javadoc` so sources import `com.acme.regex.shaded.re2j.*` directly
5. Runs `writeShadeEmbedLicenses` to copy `LICENSE*`, `NOTICE*`, and `RELOCATION.txt` into `META-INF/licenses/<lib>/`
6. Runs `embedShadeEmbed` to merge compiled and relocated classes into the main jar with zero runtime pom dependency on `com.google.re2j`

## Strategy 2: Build an SPI bridge module keeping original packages (`shadeBundle`)

Bundle split-package or `ServiceLoader`-dependent third-party jars into one JPMS-friendly bridge jar while keeping original package names:

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	isOss.set(true)
	automaticModuleName.set("com.acme.batik.shaded") // default: <reactor.base.package>.<module>
	bundledLicenseName.set("Apache-2.0")
	bundledLicenseUrl.set("https://www.apache.org/licenses/LICENSE-2.0")
	bundledLicenseComments.set("Bundles Apache Batik XML/SVG modules under original packages.")
}

dependencies {
	shadeBundle(libs.batik.transcoder)
	shadeBundle(libs.batik.codec)
}
```

When you build the module:

1. Collects maven `groupId`s of `shadeBundle` dependencies (ignoring BOMs)
2. Merges all jars from those groups into the outgoing artifact via `shadowJar` with `mergeServiceFiles()`, replacing `jar` on `apiElements` and `runtimeElements`
3. Promotes non-bundled transitive dependencies (such as `org.slf4j:slf4j-api`) to `implementation` so they remain in the published pom
4. Writes `Automatic-Module-Name` to the jar manifest for downstream `requires`
5. Appends `bundledLicense*` metadata into the pom `<licenses>` block

## Strategy 3: Executable CLI and Java agent fat jars (`reactorModule { shade.set(true) }`)

### Example A: Runnable CLI tool

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	shade.set(true)
	mainClass.set("com.acme.cli.Main")
	shadedJarName.set("acme-cli.jar") // default: <module>-shaded.jar
}

dependencies {
	implementation(project(":core"))
	implementation(libs.picocli)
}
```

### Example B: Java instrumentation agent

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	shade.set(true)
	agentClass.set("com.acme.agent.ProfilerAgent")
	canRetransform.set(true)
	canRedefine.set(true)
	relocationPrefix.set("profiler") // default: module name with '-' -> '.'
}

dependencies {
	implementation(project(":core"))
	implementation(libs.classgraph)
}
```

### How `postShadeJar` works

1. Verifies `mainClass` / `agentClass` exists in `src/main` before shading
2. Copies runtime dependencies to `build/deps/` and relocates external jars outside `reactor.base.package` under `<reactor.base.package>.<prefix>.shaded.<libName>`
3. Keeps reactor modules under `reactor.base.package` at their original package names
4. Merges `META-INF/services` and writes `Main-Class`, `Agent-Class`, `Can-Retransform-Classes`, and `Can-Redefine-Classes` manifest attributes
5. Inserts `-jdk<N>` before `.jar` on backport builds (`acme-cli-jdk21.jar`)

## Additional module-path and test-artifact knobs

### Forcing all dependencies onto the module path (`forceModulePath`)

Configure `reactorModule { forceModulePath.set(true) }` in `build.gradle.kts`. [JavaConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/JavaConventionsPlugin.kt) moves every jar on `compileJava` and `javadoc` from `classpath` onto `--module-path` and clears `classpath`.

### Sharing test helpers across modules (`buildTestJar`)

In `../core/build.gradle.kts`, configure `reactorModule { buildTestJar.set(true) }` to register `testJar` producing `core-<version>-tests.jar` on the `testArtifacts` configuration (excluded from maven publications).

Consume it in `../text/build.gradle.kts` (guarded for standalone builds):

```kotlin
dependencies {
	findProject(":core")?.let {
		testImplementation(testArtifacts(":core"))
	}
}
```

Next up: [Quality, static analysis, dependencies, and coupling audits](quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits).
