# Shading and non-modular dependencies

[java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts) enables `modularity.inferModulePath = true`. [ShadingSupport.kt](../build-logic/src/main/kotlin/org/jbax/ShadingSupport.kt) provides three shading modes and two module-path helpers for non-JPMS dependencies, split-package SPI libraries, and standalone CLI or Java agent jars.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Strategy 1: Embed and relocate a non-JPMS library inside your module (`shadeEmbed`)

Embed a non-modular jar internally inside `:regex` with relocated packages:

```kotlin
plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true

dependencies {
	shadeEmbed(libs.re2j)
}
```

Automatic build behavior (`./gradlew :regex:build`):

1. **Non-transitive:** embeds only explicitly declared jars
2. **Package root calculation:** inspects `.class` entries for shortest owned roots (`relocationRoots` in [Helpers.kt](../build-logic/src/main/kotlin/org/jbax/Helpers.kt)), avoiding over-folding into JDK packages such as `org.w3c` and refusing classes already under `reactor.base.package`
3. **Relocation:** rewrites classes into `<reactor.base.package>.<module>.shaded.<lib>` (for example `com.google.re2j.*` -> `com.acme.regex.shaded.re2j.*`)
4. **JPMS compilation:** passes `--patch-module com.acme.regex=<relocated-classes-dir>` to `compileJava` and `javadoc` so sources import `com.acme.regex.shaded.re2j.*` directly
5. **License metadata:** `writeShadeEmbedLicenses` copies `LICENSE*` and `NOTICE*` plus `RELOCATION.txt` into `META-INF/licenses/<lib>/`
6. **Output jar:** `embedShadeEmbed` merges compiled and relocated classes into the main jar with zero runtime pom dependency on `com.google.re2j`

## Strategy 2: Build an SPI bridge module keeping original packages (`shadeBundle`)

Bundle split-package or `ServiceLoader`-dependent third-party jars into one JPMS-friendly bridge jar while keeping original package names:

```kotlin
plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true

ext["automaticModuleName"] = "com.acme.batik.shaded" // default: <reactor.base.package>.<module>
ext["bundledLicenseName"] = "Apache-2.0"
ext["bundledLicenseUrl"] = "https://www.apache.org/licenses/LICENSE-2.0"
ext["bundledLicenseComments"] = "Bundles Apache Batik XML/SVG modules under original packages."

dependencies {
	shadeBundle(libs.batik.transcoder)
	shadeBundle(libs.batik.codec)
}
```

Automatic build behavior:

1. Collects maven `groupId`s of `shadeBundle` dependencies (ignoring BOMs)
2. Merges all jars from those groups into the outgoing artifact via `shadowJar` with `mergeServiceFiles()`, replacing `jar` on `apiElements` and `runtimeElements`
3. Promotes non-bundled transitive dependencies (such as `org.slf4j:slf4j-api`) to `implementation` so they remain in the published pom
4. Writes `Automatic-Module-Name` to the jar manifest for downstream `requires`
5. Appends `bundledLicense*` metadata into the pom `<licenses>` block

## Strategy 3: Executable CLI and Java agent fat jars (`ext["shade"] = true`)

### Example A: Runnable CLI tool

```kotlin
plugins { id("org.jbax.internal-conventions") }

ext["shade"] = true
ext["mainClass"] = "com.acme.cli.Main"
ext["shadedJarName"] = "acme-cli.jar" // default: <module>-shaded.jar

dependencies {
	implementation(project(":core"))
	implementation(libs.picocli)
}
```

### Example B: Java instrumentation agent

```kotlin
plugins { id("org.jbax.internal-conventions") }

ext["shade"] = true
ext["agentClass"] = "com.acme.agent.ProfilerAgent"
ext["canRetransform"] = true
ext["canRedefine"] = true
ext["relocationPrefix"] = "profiler" // default: module name with '-' -> '.'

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

### Forcing all dependencies onto the module path (`ext["forceModulePath"] = true`)

Add `ext["forceModulePath"] = true` in `build.gradle.kts`. [java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts) moves every jar on `compileJava` and `javadoc` from `classpath` onto `--module-path` and clears `classpath`.

### Sharing test helpers across modules (`ext["buildTestJar"] = true`)

In `../core/build.gradle.kts`, add `ext["buildTestJar"] = true` to register `testJar` producing `core-<version>-tests.jar` on the `testArtifacts` configuration (excluded from maven publications).

Consume it in `../text/build.gradle.kts` (guarded for standalone builds):

```kotlin
dependencies {
	findProject(":core")?.let {
		testImplementation(project(path = ":core", configuration = "testArtifacts"))
	}
}
```

Next up: [Quality, static analysis, dependencies, and coupling audits](quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits).
