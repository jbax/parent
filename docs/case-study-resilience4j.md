# Case study: migrating resilience4j onto parent

This case study documents migrating a real-world 29-module open-source gradle build ([resilience4j/resilience4j](https://github.com/resilience4j/resilience4j)) onto `parent` with zero custom root build scripts, zero custom gradle extension scripts, and full maven, OSGi, and JMH publishing parity.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

| Reference | Location |
|---|---|
| Upstream baseline | [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) at commit [87b88b1b](https://github.com/resilience4j/resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) |
| Migrated fork | [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j) on [case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) at commit [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad) ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) |
| Parent reactor | [jbax/parent](https://github.com/jbax/parent) on [case-study-resilience4j](https://github.com/jbax/parent/tree/case-study-resilience4j) |
| Host toolchains | JDK 27 (`JAVA_HOME`), JDK 25, and JDK 24 locally installed; JDK 21 auto-provisioned by `parent` via Foojay for test execution and Groovy/Kotlin compilation |

## Reproduce this case study

Clone [jbax/parent](https://github.com/jbax/parent/tree/case-study-resilience4j) and [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) as sibling directories on the `case-study-resilience4j` branch:

```bash
mkdir resilience4j-case-study && cd resilience4j-case-study

git clone https://github.com/jbax/parent.git parent
git -C parent checkout case-study-resilience4j

git clone https://github.com/jbax/case-study-resilience4j.git case-study-resilience4j
git -C case-study-resilience4j checkout case-study-resilience4j
```

Run reactor commands from `parent/` (every Resilience4j module stays in place inside `../case-study-resilience4j/`):

```bash
cd parent

# 1. Verify all 29 modules auto-discover from ../case-study-resilience4j
./gradlew projects

# 2. Run a focused 2-module test slice (auto-view loads only needed dependencies)
./gradlew :resilience4j-circuitbreaker:test :resilience4j-retry:test

# 3. Run the full 29-module test suite (2,611 tests)
./gradlew test

# 4. Compile all 5 src/jmh benchmark modules via zero-config JMH support
./gradlew compileJmhJava

# 5. Run static cross-module coupling analysis
./gradlew analyzeCoupling

# 6. Publish all 28 Maven/OSGi artifacts (27 JAR + sources + javadoc + 1 BOM) locally
./gradlew publishToMavenLocal -Dmaven.repo.local=build/test-m2

# 7. Create a focused 4-module partial view and isolated Git worktree clone
./gradlew createView --module=resilience4j-circuitbreaker,resilience4j-retry --view-name=cb-retry
./gradlew viewClone --source-view=cb-retry --slug=cb-clone
./gradlew viewVerify --view=cb-clone
./gradlew viewDestroy --view=cb-clone
```

To compare against the upstream Groovy build, switch `case-study-resilience4j` to [master](https://github.com/jbax/case-study-resilience4j/tree/master) ([87b88b1b](https://github.com/jbax/case-study-resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d)) and run `./gradlew` inside `case-study-resilience4j/` on JDK 21 or JDK 24, or review the [compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad) against [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad).

## Scorecard: upstream vs. `parent`

### Build-script size and structure

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Delta |
|---|---:|---:|---|
| Modules discovered / migrated | 29 (manual `settings.gradle`) | 29 (auto-discovered via `reactor.modules.dir=../case-study-resilience4j`) | 29/29 (100%) |
| Root build-script LOC (`settings.gradle`, `build.gradle`, `publishing.gradle`) | 288 | 0 in `case-study-resilience4j`, 0 custom extension scripts in `parent` (stock 3-line `parent/build.gradle.kts` + declarative `reactor.properties`) | -288 (-100% custom root code) |
| Module build-script LOC (29 modules) | 567 | 323 | -244 (-43.0%) |
| Total build-script LOC across repository | 855 | 323 | -532 (-62.2%) |
| Average LOC per module build file | 19.6 | 11.1 | -8.5 (-43.4%) |
| BOM module (`resilience4j-bom`) | 80 LOC (24 manual constraints) | 1 LOC (auto-populates all 27 published OSS modules) | -79 (-98.8%) |
| Core module (`resilience4j-core`) | 28 LOC (manual `java-test-fixtures` + heap `jvmArgs`) | 7 LOC (`testMaxHeap("2g")`, auto `java-test-fixtures`, zero pom leaks) | -21 (-75.0%) |
| Kotlin module (`resilience4j-kotlin`) | 40 LOC | 14 LOC (auto Kotlin toolchain + `optionalModules(...)`) | -26 (-65.0%) |
| Micronaut module (`resilience4j-micronaut`) | 75 LOC (manual `groovy` + repeated platforms) | 39 LOC (auto `groovy` + `bomPlatform(...)` + `*Modules(...)`) | -36 (-48.0%) |
| Spring 6 module (`resilience4j-spring6`) | 38 LOC | 15 LOC (`apiModules` + `optionalModules` + variadic `optionalImplementation`) | -23 (-60.5%) |
| Spring Boot 3 module (`resilience4j-spring-boot3`) | 48 LOC | 26 LOC (auto `processResources` ordering + `*Modules(...)`) | -22 (-45.8%) |
| Spring Boot 4 module (`resilience4j-spring-boot4`) | 63 LOC | 39 LOC (auto `processResources` ordering + `*Modules(...)`) | -24 (-38.1%) |
| Smallest modules (`resilience4j-bom`, `resilience4j-circularbuffer`) | 80 / 4 LOC | 1 / 1 LOC | -98.8% / -75.0% |
| Imperative constructs (`allprojects`, `subprojects`, `configure(`, `afterEvaluate`, `withXml`, `ext.*`) | 37 | 0 | -37 (-100%) |

### Capabilities, toolchains, and publishing parity

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Delta |
|---|---|---|---|
| Dependency catalog ownership | `gradle/libs.versions.toml` (7 plugins) | `case-study-resilience4j/gradle/libs.versions.toml` (1 plugin: `kotlin-jvm`; 6 legacy root plugins pruned) | Preserved in place |
| JMH benchmarks (`src/jmh`) | Third-party `me.champeau.jmh` plugin | Zero-config `src/jmh` source set + JMH 1.37 annotation processing (`5/5` modules, `29` benchmarks compiled via `compileJmhJava`) | Full JMH parity (zero third-party plugin) |
| Published maven artifacts (`publishToMavenLocal`) | 28 (27 jars + sources + javadoc + OSGi + 1 BOM; `resilience4j-test` skipped) | 28 unsuffixed artifacts (27 reproducible OSGi jars + sources + javadoc + `LICENSE.txt`/`COPYRIGHT.txt` + 6 pom `<developer>` entries + 1 auto-populated 27-module BOM; `resilience4j-test` skipped; 0 leaked test-fixture pom deps) | Full publishing parity |
| Default host JDK 27 compatibility | Fails (gradle 9.4.1 crashes with `Unsupported class file major version 71`) | Passes (gradle 9.9.3 on JDK 27, `--release 21`, Foojay JDK 21 test/Groovy/Kotlin toolchains) | Fixed |

### Configuration speed and test execution

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Delta |
|---|---:|---:|---|
| Warm full-reactor config time (`test --dry-run`) | 2.91s wall (`2s` gradle, JDK 24) | 0.79s wall (`727ms` gradle, JDK 27) | 3.7x faster |
| Warm 2-target config time (`circuitbreaker`, `retry` `--dry-run`) | 0.96s wall (`530ms` gradle, 29 modules configured) | 0.45s wall (`388ms` auto-view) / 0.47s wall (`387ms` `cb-retry` view, 4 modules) | 2.1x faster |
| Warm 2-target clean test (`circuitbreaker` + `retry`, 386 tests) | 18s (JDK 24, sequential) | 9.95s wall / `9s` gradle (`cb-retry` partial view, 4/29 modules) | 1.8x faster |
| Full reactor clean test execution | 4m 46s (JDK 24, 28/29 modules pass; `resilience4j-micronaut` fails `compileTestGroovy`) | 48s (warm cache) / 1m 13s (full tests + `compileJmhJava` + `analyzeCoupling` + `publishToMavenLocal`, 29/29 modules pass) | 3.9x-5.9x faster |
| Modules passing tests | 28 / 29 | 29 / 29 | +1 (`resilience4j-micronaut` fixed) |
| Total tests executed / failed / skipped | 2,537 / 0 / 21 | 2,611 / 0 / 21 | +74 passing tests (zero deleted or weakened) |

### Per-module test verification

| Module | Plugin | Upstream tests (JDK 24) | Migrated tests (`parent`) | Failures | Skipped |
|---|---|---:|---:|---:|---:|
| `resilience4j-all` | `publishing-conventions` | 43 | 43 | 0 | 0 |
| `resilience4j-annotations` | `publishing-conventions` | 0 | 0 | 0 | 0 |
| `resilience4j-bom` | `bom-conventions` | 0 | 0 | 0 | 0 |
| `resilience4j-bulkhead` | `publishing-conventions` | 201 | 201 | 0 | 1 |
| `resilience4j-cache` | `publishing-conventions` | 30 | 30 | 0 | 0 |
| `resilience4j-circuitbreaker` | `publishing-conventions` | 249 | 249 | 0 | 0 |
| `resilience4j-circularbuffer` | `publishing-conventions` | 14 | 14 | 0 | 0 |
| `resilience4j-commons-configuration` | `publishing-conventions` | 25 | 25 | 0 | 0 |
| `resilience4j-consumer` | `publishing-conventions` | 7 | 7 | 0 | 0 |
| `resilience4j-core` | `publishing-conventions` | 250 | 250 | 0 | 0 |
| `resilience4j-feign` | `publishing-conventions` | 46 | 46 | 0 | 0 |
| `resilience4j-framework-common` | `publishing-conventions` | 128 | 128 | 0 | 0 |
| `resilience4j-hedge` | `publishing-conventions` | 83 | 83 | 0 | 5 |
| `resilience4j-kotlin` | `publishing-conventions` | 76 | 76 | 0 | 2 |
| `resilience4j-metrics` | `publishing-conventions` | 52 | 52 | 0 | 0 |
| `resilience4j-micrometer` | `publishing-conventions` | 154 | 154 | 0 | 0 |
| `resilience4j-micronaut` | `publishing-conventions` | 0 (compile failure on JDK 24) | 74 | 0 | 0 |
| `resilience4j-micronaut-annotation` | `publishing-conventions` | 0 | 0 | 0 | 0 |
| `resilience4j-ratelimiter` | `publishing-conventions` | 116 | 116 | 0 | 0 |
| `resilience4j-reactor` | `publishing-conventions` | 98 | 98 | 0 | 1 |
| `resilience4j-retry` | `publishing-conventions` | 137 | 137 | 0 | 0 |
| `resilience4j-rxjava2` | `publishing-conventions` | 121 | 121 | 0 | 0 |
| `resilience4j-rxjava3` | `publishing-conventions` | 135 | 135 | 0 | 0 |
| `resilience4j-spring-boot3` | `publishing-conventions` | 101 | 101 | 0 | 6 |
| `resilience4j-spring-boot4` | `publishing-conventions` | 107 | 107 | 0 | 6 |
| `resilience4j-spring6` | `publishing-conventions` | 221 | 221 | 0 | 0 |
| `resilience4j-test` | `internal-conventions` (unpublished) | 0 | 0 | 0 | 0 |
| `resilience4j-timelimiter` | `publishing-conventions` | 56 | 56 | 0 | 0 |
| `resilience4j-vavr` | `publishing-conventions` | 87 | 87 | 0 | 0 |
| **Total** | **27 pub + 1 BOM + 1 internal** | **2,537** | **2,611** | **0** | **21** |

## Side-by-side before vs. after snippets

All declarative keys and `*Modules(...)` helpers shown below are documented in [Configuration, module DSL, and workspace audits](configuration-and-audits.md#configuration-module-dsl-and-workspace-audits).

### Root build logic

Before (`settings.gradle` 34 LOC + `build.gradle` 146 LOC + `publishing.gradle` 108 LOC = 288 LOC):

```groovy
// settings.gradle -- manual list of 29 include(...) calls
rootProject.name = "resilience4j"
include("resilience4j-test")
include("resilience4j-core")
// ... 27 more manual include(...) lines

// build.gradle -- imperative cross-project injection and afterEvaluate
allprojects { apply plugin: "jacoco"; group = "io.github.resilience4j"; ... }
ext { coreProjects = subprojects.findAll { p -> !p.name.endsWith("-bom") } }
configure(project.coreProjects) {
    apply plugin: "java-library"
    apply plugin: "maven-publish"
    apply plugin: "signing"
    apply from: "${rootDir}/publishing.gradle"
    // ...
    afterEvaluate {
        jar {
            from("../") { include "COPYRIGHT.txt"; include "LICENSE.txt" }
            manifest.attributes("Automatic-Module-Name": moduleName)
        }
    }
}
```

After (0 LOC in `case-study-resilience4j` root, 0 custom extension scripts in `parent`; declarative [gradle/reactor.properties](../gradle/reactor.properties) on the [case-study-resilience4j](https://github.com/jbax/parent/tree/case-study-resilience4j) branch):

```properties
# parent/gradle/reactor.properties (key settings)
reactor.name=resilience4j
reactor.group=io.github.resilience4j
reactor.base.package=io.github.resilience4j
reactor.modules.dir=../case-study-resilience4j
reactor.target.jdk=21
reactor.java.compiler.args=-parameters -Xlint:unchecked
reactor.java.automatic-module-name=auto
reactor.javadoc.strict=false
reactor.osgi.enabled=true
reactor.osgi.export=
reactor.osgi.import=!javax.annotation,!javax.annotation.meta,*
reactor.osgi.description=A lightweight fault tolerance library
reactor.dependencies.implementation=slf4j
reactor.dependencies.compile-only=jsr305
reactor.dependencies.test-implementation=bundle:testing
reactor.publish.test-fixtures=false
reactor.publish.internal-local=false
reactor.bom.auto-include=true
reactor.scm.monorepo=auto
reactor.developers=RobWin:Robert Winkler; storozhukBM:Bogdan Storozhuk; Romeh:Mahmoud Romeh; dlsrb6342:Ingyu Hwhang; Hexmind:Tomasz Skowronski; drmaas:Dan Maas
reactor.test.framework=junit
reactor.test.jvm-args=--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util.concurrent.locks=ALL-UNNAMED --add-opens=java.base/java.time=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED -XX:+EnableDynamicAgentLoading
reactor.jmh.enabled=true
```

### Core module: `resilience4j-core`

Before (`resilience4j-core/build.gradle`, 28 LOC) -> after (`resilience4j-core/build.gradle.kts`, 7 LOC: auto `java-test-fixtures`, auto `src/jmh`, zero pom leaks, `testMaxHeap("2g")`):

```kotlin
plugins { id("org.jbax.publishing-conventions") }

testMaxHeap("2g")

dependencies {
	testImplementation(libs.mock.clock)
}
```

### BOM module: `resilience4j-bom`

Before (`resilience4j-bom/build.gradle`, 80 LOC) -> after (`resilience4j-bom/build.gradle.kts`, 1 LOC, auto-populating all 27 published OSS sibling modules with multi-repo and partial-view safety):

```kotlin
plugins { id("org.jbax.bom-conventions") }
```

### Integration module: `resilience4j-kotlin`

Before (`resilience4j-kotlin/build.gradle`, 40 LOC) -> after (`resilience4j-kotlin/build.gradle.kts`, 14 LOC):

```kotlin
plugins {
	id("org.jbax.publishing-conventions")
	alias(libs.plugins.kotlin.jvm)
}

dependencies {
	implementation(libs.kotlin.stdlib)
	implementation(libs.kotlinx.coroutines.core)

	optionalModules("bulkhead", "circuitbreaker", "micrometer", "ratelimiter", "retry", "timelimiter")

	testFixturesModules("micrometer")
	testImplementation(libs.lincheck)
}
```

### Framework module: `resilience4j-spring6`

Before (`resilience4j-spring6/build.gradle`, 38 LOC) -> after (`resilience4j-spring6/build.gradle.kts`, 15 LOC):

```kotlin
plugins { id("org.jbax.publishing-conventions") }

dependencies {
	apiModules("annotations", "consumer", "framework-common")

	optionalModules("metrics", "reactor", "rxjava2", "rxjava3")
	optionalImplementation(libs.aspectj.rt, libs.reactor.core, libs.rxjava2, libs.rxjava3, libs.spring6.context)

	compileOnly(libs.spring6.core)

	testFixturesModules("micrometer")
	testImplementation(libs.spring.boot3.aop)
	testImplementation(libs.spring.boot3.test)
	testImplementation(libs.spring.boot3.web)
}
```

## Capabilities verified on Resilience4j

### Maven and OSGi publishing parity (`publishToMavenLocal`)

```bash
./gradlew publishToMavenLocal -Dmaven.repo.local=build/test-m2
```

Verified across all 28 published artifacts (zero `testFixturesApiElements`/`testFixturesRuntimeElements` warnings):

- 27 library artifacts: unsuffixed `<artifactId>`, reproducible `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom`, bundled `LICENSE.txt` and `COPYRIGHT.txt`, `Automatic-Module-Name`, and OSGi headers using the built-in default export filter (`!*.internal,!*.internal.*,*;-noimport:=true` with blank `reactor.osgi.export=`, 0 `.internal` packages leaked into `Export-Package`)
- Zero leaked test-fixture dependencies: `resilience4j-core` pom contains 1 dependency (`org.slf4j:slf4j-api:1.7.30`) and 0 `mockito`/`assertj`/`junit`/`logback`/`awaitility` entries; 0 `-test-fixtures.jar` artifacts published
- Multi-developer pom parity: all 6 Resilience4j maintainers appear under `<developers>` via `reactor.developers`
- 1 auto-populated BOM artifact (`resilience4j-bom`): unsuffixed `<artifactId>resilience4j-bom</artifactId>`, `<packaging>pom</packaging>`, 27 unsuffixed `<dependencyManagement>` constraints
- `resilience4j-test` excluded: absent from the published repository via `reactor.publish.internal-local=false`

### Zero-config `src/jmh` compilation (`compileJmhJava`)

```bash
./gradlew compileJmhJava --console=plain
```

Verified across all 5 JMH modules (29 benchmark entries generated in `build/classes/java/jmh/META-INF/BenchmarkList` via JMH 1.37 annotation processing, zero third-party JMH gradle plugin):

- `resilience4j-bulkhead`: 3 entries (using `jmhModules("test")` for `RxJava2Adapter`)
- `resilience4j-circuitbreaker`: 4 entries
- `resilience4j-circularbuffer`: 2 entries
- `resilience4j-core`: 18 entries (including Java 21 virtual-thread benchmarks)
- `resilience4j-ratelimiter`: 2 entries

### Static coupling audit (`analyzeCoupling`)

```bash
./gradlew analyzeCoupling --console=plain
```

`analyzeCoupling` parses `api`, `implementation`, `optionalApi`, `optionalImplementation`, `compileOnly`, `compileOnlyApi`, and all `*Modules(...)` sibling helpers via shared resolution. It skips comment and javadoc tokens, and detects non-JPMS same-package references and `import static <OwnerFqn>.*;` wildcard imports across all 28 source modules.

### Focused partial view (`createView`) and monorepo worktree clone (`viewClone`)

```bash
./gradlew createView --module=resilience4j-circuitbreaker,resilience4j-retry --view-name=cb-retry
./gradlew viewClone --source-view=cb-retry --slug=cb-clone
./gradlew viewVerify --view=cb-clone
./gradlew viewDestroy --view=cb-clone
```

- Single monorepo Git worktree provisioned at `cb-clone/modules` (`"kind": "monorepo"`), tracing `*Modules(...)` dependencies to configure only 4 of 29 modules (`resilience4j-circuitbreaker`, `resilience4j-core`, `resilience4j-retry`, `resilience4j-test`)
- `viewDestroy` removes the worktree directory and temporary branch cleanly; see [Focused mini-reactor views and isolated git worktree clones](views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones)

## Repository and branch layout

| Repository | Branch | Commit / view | Purpose |
|---|---|---|---|
| [jbax/parent](https://github.com/jbax/parent) | [main](https://github.com/jbax/parent/tree/main) | Branch HEAD | General-purpose reactor baseline (no project-specific config) |
| [jbax/parent](https://github.com/jbax/parent) | [case-study-resilience4j](https://github.com/jbax/parent/tree/case-study-resilience4j) | Branch HEAD | Identical to `main` except `gradle/reactor.properties` pointing to `../case-study-resilience4j` and removed root `gradle/libs.versions.toml` |
| [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j) | [master](https://github.com/jbax/case-study-resilience4j/tree/master) | [87b88b1b](https://github.com/jbax/case-study-resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) ([upstream](https://github.com/resilience4j/resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d)) | Unmodified upstream Resilience4j baseline |
| [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j) | [case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) | [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad) ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) | Migrated 29-module declarative build (`build.gradle.kts` + preserved `gradle/libs.versions.toml`) |

Next up: [Migrating existing gradle, maven, and monorepo projects](migration.md#migrating-existing-gradle-maven-and-monorepo-projects).

This page was generated from [docs/templates/case-study-resilience4j.md](templates/case-study-resilience4j.md) using `./gradlew :render-docs`.
