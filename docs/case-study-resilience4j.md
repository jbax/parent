# Case study: migrating resilience4j onto parent

Migrates the 29-module open-source gradle build [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) onto `parent` using declarative `reactor.properties`, matching upstream maven, OSGi, and JMH publishing.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

| Reference | Location |
|---|---|
| Upstream baseline | [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) at [87b88b1b](https://github.com/resilience4j/resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) (`master` on [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/master)) |
| Migrated fork | [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) at [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad) ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) |
| Parent reactor | [jbax/parent](https://github.com/jbax/parent/tree/case-study-resilience4j) (`main` plus `gradle/reactor.properties` pointing to `../case-study-resilience4j`) |
| Host toolchains | JDK 27 (`JAVA_HOME`), JDK 25, JDK 24 local; JDK 21 auto-provisioned via Foojay for tests and Groovy/Kotlin |

## Reproduce this case study

Clone both repositories as siblings on the `case-study-resilience4j` branch:

```bash
mkdir resilience4j-case-study && cd resilience4j-case-study

git clone https://github.com/jbax/parent.git parent
git -C parent checkout case-study-resilience4j

git clone https://github.com/jbax/case-study-resilience4j.git case-study-resilience4j
git -C case-study-resilience4j checkout case-study-resilience4j
```

Run verification commands from `parent/`:

```bash
cd parent

./gradlew projects
./gradlew :resilience4j-circuitbreaker:test :resilience4j-retry:test
./gradlew test
./gradlew compileJmhJava
./gradlew analyzeCoupling
./gradlew publishToMavenLocal -Dmaven.repo.local=build/test-m2

./gradlew createView --module=resilience4j-circuitbreaker,resilience4j-retry --view-name=cb-retry
./gradlew viewClone --source-view=cb-retry --slug=cb-clone
./gradlew viewVerify --view=cb-clone
./gradlew viewDestroy --view=cb-clone
```

To run the upstream Groovy baseline for comparison, check out `master` in `case-study-resilience4j/` and run `./gradlew` on JDK 21 or JDK 24.

## Scorecard: upstream vs. `parent`

### Build-script size and structure

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Delta |
|---|---:|---:|---|
| Modules discovered / migrated | 29 (manual `settings.gradle`) | 29 (auto-discovered via `reactor.modules.dir`) | 29/29 (100%) |
| Root build-script LOC (`settings.gradle`, `build.gradle`, `publishing.gradle`) | 288 | 0 (stock 3-line `parent/build.gradle.kts` + `reactor.properties`) | -288 (-100%) |
| Module build-script LOC (29 modules) | 567 | 323 | -244 (-43.0%) |
| Total build-script LOC | 855 | 323 | -532 (-62.2%) |
| Average LOC per module | 19.6 | 11.1 | -8.5 (-43.4%) |
| `resilience4j-bom` | 80 LOC (24 manual constraints) | 1 LOC (auto-populates 27 OSS modules) | -79 (-98.8%) |
| `resilience4j-core` | 28 LOC | 7 LOC (`testMaxHeap("2g")`, auto `java-test-fixtures`) | -21 (-75.0%) |
| `resilience4j-kotlin` | 40 LOC | 14 LOC (auto Kotlin toolchain + `optionalModules`) | -26 (-65.0%) |
| `resilience4j-micronaut` | 75 LOC | 39 LOC (auto `groovy` + `bomPlatform`) | -36 (-48.0%) |
| `resilience4j-spring6` | 38 LOC | 15 LOC (`apiModules`, `optionalModules`, `optionalImplementation`) | -23 (-60.5%) |
| `resilience4j-spring-boot3` / `spring-boot4` | 48 / 63 LOC | 26 / 39 LOC | -22 / -24 |
| Imperative constructs (`allprojects`, `subprojects`, `configure(`, `afterEvaluate`, `withXml`, `ext.*`) | 37 | 0 | -37 (-100%) |

### Capabilities, toolchains, and publishing parity

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Result |
|---|---|---|---|
| Version catalog | `gradle/libs.versions.toml` (7 plugins) | Preserved in `case-study-resilience4j/gradle/libs.versions.toml` (1 plugin: `kotlin-jvm`) | Preserved in place |
| JMH benchmarks (`src/jmh`) | Third-party `me.champeau.jmh` plugin | Built-in `src/jmh` + JMH 1.37 (`5/5` modules, `29` benchmarks via `compileJmhJava`) | Full parity |
| Published maven artifacts | 28 (27 jars + sources + javadoc + OSGi + 1 BOM; `resilience4j-test` skipped) | 28 unsuffixed artifacts (27 reproducible OSGi jars + sources + javadoc + `LICENSE.txt`/`COPYRIGHT.txt` + 6 pom `<developer>` entries + 27-module BOM; `resilience4j-test` skipped) | Full parity |
| Default host JDK 27 | Fails (gradle 9.4.1 crashes with major version 71) | Passes (gradle 9.9.3 on JDK 27, `--release 21`, Foojay JDK 21 test/Groovy/Kotlin toolchains) | Fixed |

### Configuration speed and test execution

Measured with configuration cache enabled (`org.gradle.configuration-cache=true`):

| Metric | Upstream (`resilience4j` Groovy) | Migrated (`parent`) | Delta |
|---|---:|---:|---|
| Warm full-reactor config (`test --dry-run`) | 2.91s wall (`2s` gradle, JDK 24) | 0.79s wall (`727ms` gradle, JDK 27) | 3.7x faster |
| Warm 2-target config (`circuitbreaker`, `retry` `--dry-run`) | 0.96s wall (`530ms` gradle, 29 modules) | `314ms` auto-view / `326ms` `cb-retry` view (zero-copy `build-logic`, 4 modules, CC reuse) | 1.6x-1.7x faster gradle |
| Warm 2-target clean test (`circuitbreaker` + `retry`, 386 tests) | 18s (JDK 24, sequential) | 9.95s wall / `9s` gradle (`cb-retry` view, 4/29 modules) | 1.8x faster |
| `publishToMavenLocal` (28 artifacts) | n/a | `1s` (CC reuse) | Cached config |
| `analyzeCoupling` (28 source modules) | n/a | `1s` (JavaParser + root-only auto-view) | Zero subproject link |
| Full reactor clean test | 4m 46s (JDK 24, 28/29 pass; `resilience4j-micronaut` fails `compileTestGroovy`) | 48s (warm cache) / `1m 4s` (`--no-build-cache` from scratch, `2,611 / 0 / 21`) / 1m 13s (full tests + JMH + coupling + publish, 29/29 pass) | 3.9x-5.9x faster |
| Total tests executed / failed / skipped | 2,537 / 0 / 21 (28/29 modules) | 2,611 / 0 / 21 (29/29 modules; `resilience4j-micronaut` fixed: `+74` tests) | +74 passing |

All 27 `publishing-conventions` modules, 1 `bom-conventions` module (`resilience4j-bom`), and 1 `internal-conventions` module (`resilience4j-test`) pass with identical per-module test and skip counts to upstream, plus 74 restored tests in `resilience4j-micronaut` (total 2,611 executed, 0 failed, 21 skipped).

## Side-by-side before vs. after snippets

All keys and `*Modules(...)` helpers below are documented in [Configuration, module DSL, and workspace audits](configuration-and-audits.md#configuration-module-dsl-and-workspace-audits).

### Root build logic

Before (`settings.gradle` 34 LOC + `build.gradle` 146 LOC + `publishing.gradle` 108 LOC = 288 LOC):

```groovy
// settings.gradle -- 29 manual include(...) calls
rootProject.name = "resilience4j"
include("resilience4j-test")
include("resilience4j-core")
// ... 27 more

// build.gradle -- imperative cross-project hooks
allprojects { apply plugin: "jacoco"; group = "io.github.resilience4j"; ... }
ext { coreProjects = subprojects.findAll { p -> !p.name.endsWith("-bom") } }
configure(project.coreProjects) {
    apply plugin: "java-library"
    apply plugin: "maven-publish"
    apply plugin: "signing"
    apply from: "${rootDir}/publishing.gradle"
    afterEvaluate {
        jar {
            from("../") { include "COPYRIGHT.txt"; include "LICENSE.txt" }
            manifest.attributes("Automatic-Module-Name": moduleName)
        }
    }
}
```

After (declarative [gradle/reactor.properties](../gradle/reactor.properties) on `case-study-resilience4j`):

```properties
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

### Module build files after migration

`resilience4j-core/build.gradle.kts` (7 LOC, was 28 LOC):

```kotlin
plugins { id("org.jbax.publishing-conventions") }

testMaxHeap("2g")

dependencies {
	testImplementation(libs.mock.clock)
}
```

`resilience4j-bom/build.gradle.kts` (1 LOC, was 80 LOC):

```kotlin
plugins { id("org.jbax.bom-conventions") }
```

`resilience4j-kotlin/build.gradle.kts` (14 LOC, was 40 LOC):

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

`resilience4j-spring6/build.gradle.kts` (15 LOC, was 38 LOC):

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

- Publishing (`publishToMavenLocal`, `1s` with configuration cache reuse): 27 library artifacts emit unsuffixed `<artifactId>`, reproducible `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom`, bundled `LICENSE.txt` and `COPYRIGHT.txt`, `Automatic-Module-Name`, 6 `<developer>` entries, and OSGi `Export-Package` excluding `.internal` packages. `resilience4j-core` pom contains only `org.slf4j:slf4j-api:1.7.30` with no test-fixture jars or dependencies. `resilience4j-bom` emits 27 constraints; `resilience4j-test` is excluded via `reactor.publish.internal-local=false`.
- Built-in `src/jmh` (`compileJmhJava`): 29 benchmark entries generated in `build/classes/java/jmh/META-INF/BenchmarkList` across 5 modules (`bulkhead`: 3 using `jmhModules("test")`, `circuitbreaker`: 4, `circularbuffer`: 2, `core`: 18, `ratelimiter`: 2).
- Static coupling audit (`analyzeCoupling`, `1s` via JavaParser + root-only auto-view): parses `api`, `implementation`, `optionalApi`, `optionalImplementation`, `compileOnly`, `compileOnlyApi`, and all `*Modules(...)` helpers across 28 source modules, including non-JPMS same-package references and static wildcard imports.
- Partial view and monorepo worktree (`createView` + `viewClone`): uses zero-copy `build-logic` (`326ms` `cb-retry` config with configuration cache reuse) and provisions one monorepo git worktree at `cb-clone/modules` (`"kind": "monorepo"`), configuring 4 of 29 modules (`circuitbreaker`, `core`, `retry`, `test`); `viewDestroy` removes the worktree and branch. See [Focused mini-reactor views and isolated git worktree clones](views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones).

Next up: [Migrating existing gradle, maven, and monorepo projects](migration.md#migrating-existing-gradle-maven-and-monorepo-projects).

This page was generated from [docs/templates/case-study-resilience4j.md](templates/case-study-resilience4j.md) using `./gradlew :render-docs`.
