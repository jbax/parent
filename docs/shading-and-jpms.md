# Packaging non-modular dependencies and fat jars

Java modules use the module path automatically. When you need a third-party jar that lacks `module-info.java`, has split packages, or needs to be shipped inside a standalone CLI or Java agent jar, choose one of the three packaging modes below.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Embedding and relocating a library inside your module

Problem: your JPMS library depends on a small non-modular jar (like `re2j`), and you want to bundle it privately under your own package name with zero extra runtime dependencies in your maven pom.

Configuration: declare `shadeEmbed(...)` in `dependencies {}`.

Example (`../regex/build.gradle.kts`):

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	isOss.set(true)
}

dependencies {
	shadeEmbed(libs.re2j)
}
```

Run `./gradlew :regex:build`.

What happens:
1. Embeds only the explicitly declared jars (non-transitive), refusing any classes already under `reactor.base.package` and avoiding JDK packages like `org.w3c`.
2. Relocates packages into `<reactor.base.package>.<module>.shaded.<lib>` (for example `com.google.re2j.*` -> `com.acme.regex.shaded.re2j.*`) so your source code imports the relocated package directly during `compileJava` and `javadoc`.
3. Copies the library's `LICENSE*`, `NOTICE*`, and a `RELOCATION.txt` file into `META-INF/licenses/<lib>/`.
4. Merges the relocated classes into your main jar and omits `com.google.re2j` from your published pom.

## Bundling split-package libraries into a bridge module

Problem: a third-party library splits one package across multiple jars or relies on `ServiceLoader`, so JPMS rejects it unless its jars are merged under their original package names.

Configuration: declare `shadeBundle(...)` in `dependencies {}` and license metadata in `reactorModule { ... }`.

Example:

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

What happens when you build:
1. Merges all jars sharing the maven `groupId`s of your `shadeBundle` dependencies into one jar and combines `META-INF/services` files.
2. Keeps non-bundled transitive dependencies (such as `slf4j-api`) in the published pom.
3. Writes `Automatic-Module-Name` to the manifest so downstream modules can `requires` it cleanly.
4. Appends your `bundledLicense*` metadata into the pom `<licenses>` section.

## Building runnable CLI tools and java agents

Problem: you want a single self-contained jar you can run with `java -jar` or attach with `-javaagent`, without external third-party libraries clashing on the classpath.

Configuration: enable `shade.set(true)` in `reactorModule { ... }` and set either `mainClass` or `agentClass`.

### Runnable CLI example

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

### Java agent example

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

What happens when `postShadeJar` runs (part of `build`):
1. Verifies `mainClass` or `agentClass` exists in `src/main` before shading.
2. Relocates external jars outside `reactor.base.package` under `<reactor.base.package>.<prefix>.shaded.<libName>`, while keeping your own reactor modules at their original package names.
3. Merges `META-INF/services` and writes `Main-Class`, `Agent-Class`, `Can-Retransform-Classes`, and `Can-Redefine-Classes` to `META-INF/MANIFEST.MF`.
4. Inserts `-jdk<N>` before `.jar` on backport builds (`acme-cli-jdk21.jar`).

## Module-path and shared test-jar options

### Forcing all jars onto `--module-path`

Problem: gradle places a dependency on the classpath instead of the module path during compilation or javadoc.

Set `reactorModule { forceModulePath.set(true) }` in `build.gradle.kts`.

What happens: moves every jar on `compileJava` and `javadoc` onto `--module-path` and clears the classpath.

### Sharing test helpers across modules (`buildTestJar`)

Problem: you want `:text` tests to reuse test helper classes from `:core` without using `src/testFixtures` or publishing test code to maven.

In `../core/build.gradle.kts`, set `reactorModule { buildTestJar.set(true) }`. Consume it in `../text/build.gradle.kts`:

```kotlin
dependencies {
	findProject(":core")?.let {
		testImplementation(testArtifacts(":core"))
	}
}
```

What happens: `:core` builds `core-<version>-tests.jar` for internal test use only and keeps it out of published maven artifacts.

Next up: [Dependencies, static analysis, and coupling audits](quality-and-coupling.md#dependencies-static-analysis-and-coupling-audits).
