# Shading and non-modular dependencies

Java builds running with `modularity.inferModulePath = true` (enabled in [java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts)) gain strong encapsulation and clean dependency graphs - great until you need a library that ships without a `module-info.java`, suffers from split packages, or needs to be delivered as a self-contained CLI or Java agent jar.

[shading-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/shading-conventions.gradle.kts) comes with three purpose-built shading modes plus two module-path helpers so you never have to copy ShadowJar boilerplate into individual modules.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Strategy 1: Embed and relocate a non-JPMS library inside your module (`shadeEmbed`)

Suppose your modular library `:regex` wants to use `com.google.re2j` internally, but `re2j` has no `module-info.java` and you don't want consumers of `:regex` to inherit an automatic module or risk classpath version conflicts.

Declare the dependency using `shadeEmbed` in `../regex/build.gradle.kts`:

```kotlin
plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true

dependencies {
	shadeEmbed(libs.re2j)
}
```

### What happens automatically when you build

1. `shadeEmbed` is **non-transitive**: it embeds only the exact jars you list explicitly
2. `shading-conventions` inspects the jar's `.class` entries, computes the shortest owned package roots (`relocationRoots` in [Helpers.kt](../build-logic/src/main/kotlin/org/jbax/Helpers.kt), so a package like `org.w3c.dom.svg` is never over-folded into JDK's `org.w3c`), and refuses to relocate anything already under `reactor.base.package`
3. It relocates all classes into `<reactor.base.package>.<module>.shaded.<lib>`. With `reactor.base.package=com.acme` and module `regex`, `com.google.re2j.*` becomes `com.acme.regex.shaded.re2j.*`
4. During `compileJava` and `javadoc`, gradle passes `--patch-module com.acme.regex=<relocated-classes-dir>` so your module's java sources simply import `com.acme.regex.shaded.re2j.*` directly with full JPMS compilation
5. `writeShadeEmbedLicenses` extracts any `LICENSE`, `LICENSE.TXT`, `NOTICE`, or `NOTICE.TXT` from each embedded jar and writes them alongside a `RELOCATION.txt` manifest under `META-INF/licenses/<lib>/` inside your published jar
6. `embedShadeEmbed` merges your compiled classes and the relocated classes into the main output jar cleanly, so your published pom has **zero** runtime dependency on `com.google.re2j`

Run `./gradlew :regex:build` and watch the lifecycle log confirm the exact relocation:

```text
  [regex] shadeEmbed re2j-1.8.jar: com.google.re2j -> com.acme.regex.shaded.re2j
```

## Strategy 2: Build an SPI bridge module keeping original packages (`shadeBundle`)

Some multi-jar third-party libraries split the same package across 5 or 10 artifacts (for example Apache Batik or older xml libraries) or rely heavily on `ServiceLoader` / reflection that breaks if package names change.

Instead of relocating those packages, create a dedicated bridge module like `:batik-shaded` that bundles those split-package jars into **one** clean JPMS-friendly jar while keeping their original package names intact:

```kotlin
plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true

// Optional custom Automatic-Module-Name (defaults to <reactor.base.package>.<module>)
ext["automaticModuleName"] = "com.acme.batik.shaded"

// Optional third-party license appended to the generated maven pom
ext["bundledLicenseName"] = "Apache-2.0"
ext["bundledLicenseUrl"] = "https://www.apache.org/licenses/LICENSE-2.0"
ext["bundledLicenseComments"] = "Bundles Apache Batik XML/SVG modules under original packages."

dependencies {
	shadeBundle(libs.batik.transcoder)
	shadeBundle(libs.batik.codec)
}
```

### What happens automatically

1. `shading-conventions` collects the maven `groupId`s of every dependency added to `shadeBundle` (ignoring BOMs)
2. All jars belonging to those bundled groups are merged into the module's primary outgoing artifact via `shadowJar` (with `mergeServiceFiles()` enabled so `META-INF/services/*` SPI providers merge cleanly), replacing the standard `jar` task on `apiElements` and `runtimeElements`
3. Every **non-bundled** transitive dependency (for example `org.slf4j:slf4j-api`) is automatically promoted to a real `implementation` dependency so it appears cleanly in your published pom instead of being swallowed into the fat jar
4. The jar manifest receives `Automatic-Module-Name: com.acme.batik.shaded`, giving downstream JPMS modules a single stable `requires com.acme.batik.shaded;` with zero split packages
5. `publishing-conventions` appends the `bundledLicenseName` / `bundledLicenseUrl` / `bundledLicenseComments` entry directly into the pom `<licenses>` block

## Strategy 3: Executable CLI and Java agent fat jars (`ext["shade"] = true`)

To ship a standalone runnable CLI jar or a `-javaagent:` instrumentation jar, enable `ext["shade"] = true` in that module's `build.gradle.kts`.

### Example A: Runnable CLI tool

```kotlin
plugins { id("org.jbax.internal-conventions") }

ext["shade"] = true
ext["mainClass"] = "com.acme.cli.Main"
// Optional custom filename (default: <module>-shaded.jar, or <module>-jdk21-shaded.jar on backports)
ext["shadedJarName"] = "acme-cli.jar"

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
// Optional custom relocation namespace segment (defaults to module name with '-' replaced by '.')
ext["relocationPrefix"] = "profiler"

dependencies {
	implementation(project(":core"))
	implementation(libs.classgraph)
}
```

### How `postShadeJar` works

When you run `./gradlew :cli:build`:

1. `postShadeJar` validates that `mainClass` / `agentClass` actually exists in `src/main` before building (failing fast on typos)
2. All runtime dependencies are copied to `build/deps/`. Every external jar whose common package prefix doesn't start with `reactor.base.package` is automatically relocated under `<reactor.base.package>.<prefix>.shaded.<libName>` so an agent or CLI never clashes with classes loaded by the host JVM.
3. Internal reactor modules under `reactor.base.package` keep their original package names
4. Service files (`META-INF/services`) are merged and manifest attributes (`Main-Class`, `Agent-Class`, `Can-Retransform-Classes`, `Can-Redefine-Classes`) are written automatically
5. On backport builds (`-PtargetJdk=21`), `-jdk21` is automatically inserted before `.jar` (`acme-cli-jdk21.jar`) so latest and backport fat jars can coexist in `build/libs/`

## Additional module-path and test-artifact knobs

### Forcing all dependencies onto the module path (`ext["forceModulePath"] = true`)

Some utility modules act as test frameworks or compile against test-oriented dependencies that gradle normally places on the classpath rather than the module path. Add one line to that module's `build.gradle.kts`:

```kotlin
ext["forceModulePath"] = true
```

[java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts) intercepts `compileJava` and `javadoc` to move every jar from `classpath` onto `--module-path` and clear `classpath`.

### Sharing test helpers across modules (`ext["buildTestJar"] = true`)

If module `:core` has reusable test fixtures that `:text`'s unit tests want to compile against without publishing test code to maven central:

In `../core/build.gradle.kts`:

```kotlin
ext["buildTestJar"] = true
```

This registers a `testJar` task producing `core-<version>-tests.jar` exposed on the `testArtifacts` configuration (never attached to maven publications).

In `../text/build.gradle.kts` (guarded so public standalone builds without optional helpers still succeed):

```kotlin
dependencies {
	findProject(":core")?.let {
		testImplementation(project(path = ":core", configuration = "testArtifacts"))
	}
}
```

Next up: [Quality, static analysis, dependencies, and coupling audits](quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits).
