# Configuration, module DSL, and workspace audits

Configuration layering, module conventions, declarative build properties, Kotlin DSL helpers, workspace audits, heap tuning, and gradle upgrades.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Configuration files and layering

Settings load in fixed order, with later layers overriding earlier ones:

```text
reactor.common.properties
  -> reactor.properties
  -> reactor.local.properties
  -> reactor.extensions.dir local overlays
  -> gradle.properties
  -> gradle.view.properties
  -> -D / -P command-line properties
```

| File | Required? | Purpose |
|---|---|---|
| [gradle/reactor.properties](../gradle/reactor.properties) | Yes | Identity (`reactor.name`, `reactor.group`, `reactor.base.package`), `reactor.target.jdk`, `reactor.test.framework`, vendor/developer/SCM metadata, OSGi, shared dependencies, and publishing rules; starter profiles live in `templates/reactor.properties.*` |
| [gradle/libs.versions.toml](../gradle/libs.versions.toml) | Optional if `<modulesDir>/gradle/libs.versions.toml` exists | Shared dependency, bundle, plugin, and JDK (`java`) version catalog; when omitted in `parent/`, [ReactorViewSettingsPlugin](../build-logic/src/main/kotlin/org/jbax/Helpers.kt) reads `<modulesDir>/gradle/libs.versions.toml` (or `reactor.catalog.file`) |
| `gradle/reactor.local.properties` | Optional (gitignored) | Machine-local overrides (`reactor.views.root`, `reactor.secrets.file`, `reactor.extensions.dir`, `reactor.profile`); `reactor.local.properties` and `profiles.local.properties` in each `reactor.extensions.dir` folder layer on top (conflicting values across folders fail fast) |
| [gradle/profiles.properties](../gradle/profiles.properties) | Optional | Named build profiles (`quickcheck`, `deployall`) with task guardrails and wall-clock timeouts |
| [gradle/release.versions.toml](../gradle/release.versions.toml) | Optional | Default `revision` and `internal-release` version settings |
| [gradle.properties](../gradle.properties) | Optional | Daemon heap (`org.gradle.jvmargs`), parallel execution, and build-cache flags |

## Part 2: Module structure and built-in conventions

Place each module folder beside `parent/` (or under `reactor.modules.dir`):

```text
my-workspace/
  parent/                            # clone of this repo
  my-module/
    settings.gradle.kts              # rootProject.name = "my-module"
    build.gradle.kts                 # publishing-conventions, bom-conventions, or internal-conventions
    src/main/java/                   # Java sources (plus optional src/testFixtures, src/jmh, src/*/groovy)
```

Each module applies one of three plugins:

- `org.jbax.publishing-conventions`: public open-source library (`isOss = true`) with sources jar, javadoc jar, reproducible archives, optional OSGi manifest via `bnd`, bundled root `LICENSE*`/`COPYRIGHT*`/`NOTICE*`, maven pom metadata, and publishing tasks
- `org.jbax.bom-conventions`: `java-platform` BOM module that auto-populates `api` constraints for every published OSS sibling module (respecting multi-repo versions and sliced views)
- `org.jbax.internal-conventions`: private or helper module (`isOss = false` unless set to `ext["isOss"] = true`); remote `PublishToMavenRepository` tasks stay disabled, and `reactor.publish.internal-local=false` also skips `publishToMavenLocal`

Automatic conventions wired by [java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts):

- `src/testFixtures`: applies `java-test-fixtures`, wires `reactor.test.framework` and `reactor.dependencies.*` onto `testFixturesImplementation`, and omits `testFixturesApiElements`/`testFixturesRuntimeElements` from published maven poms unless `reactor.publish.test-fixtures=true`
- `src/jmh`: registers a `jmh` source set extending `main`, wires `jmh-core` and `jmh-generator-annprocess` (catalog `jmh` version or `1.37` fallback), and registers a lazy `jmh` `JavaExec` task accepting `-PjmhIncludes=<regex>` and `-PjmhArgs=<args>`
- `src/main/groovy` or `src/test/groovy`: applies gradle's bundled `groovy` plugin and propagates `reactor.target.jdk` to `GroovyCompile`
- Kotlin JVM: when a module applies `org.jetbrains.kotlin.jvm`, `java-conventions` propagates `reactor.target.jdk` to the Kotlin JVM toolchain
- Annotation processors: lazily orders `compileJava` after `processResources` whenever `annotationProcessor` has dependencies
- Reproducible archives: sets `isPreserveFileTimestamps = false` and `isReproducibleFileOrder = true` on all `AbstractArchiveTask` tasks

### Open-source vs. private modules

Open-source modules (`org.jbax.publishing-conventions` or `ext["isOss"] = true`) get numbered versions (`1.0.14` or git tag versions like `1.2.0`), join `releaseManifest` and `publicExport`, and populate BOMs. Private modules (`org.jbax.internal-conventions`) get date-based versions like `2026.11.25` when `internal-release = "AUTO"` in [gradle/release.versions.toml](../gradle/release.versions.toml). See [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).

## Part 3: Declarative open-source and build properties

Every property lives in [gradle/reactor.properties](../gradle/reactor.properties) and accepts CLI overrides via `-P<key>=<value>`:

| Property | Default | What it controls |
|---|---|---|
| `reactor.target.jdk` | catalog `java` / `27` | Target bytecode release (`--release`), test launcher, Groovy, and Kotlin JVM target |
| `reactor.baseline.jdk` | configured `reactor.target.jdk` | Baseline JDK before `-PtargetJdk` overrides; backport suffixes (`-jdk17`, `-jdk21`) activate when `effectiveTargetJdk < baselineJdk` |
| `reactor.catalog.file` | auto (`gradle/libs.versions.toml` or `<modulesDir>/gradle/libs.versions.toml`) | Explicit path to the shared version catalog |
| `reactor.java.automatic-module-name` | `none` (`none` or `auto`) | Computes `<reactor.base.package>.<sanitizedSuffix>` (handling leading digits and Java keywords) for modules without `module-info.java` |
| `reactor.javadoc.strict` | `true` | Set `false` to allow javadoc warnings during `javadocJar` |
| `reactor.osgi.enabled` | `false` | Enables `biz.aQute.bnd.builder` on published OSS modules with reproducible OSGi headers |
| `reactor.osgi.export` | `!*.internal,!*.internal.*,*;-noimport:=true` | Custom `-exportcontents` directive for OSGi bundles |
| `reactor.osgi.import` | `*` | Custom `Import-Package` directive for OSGi bundles |
| `reactor.osgi.description` | module/pom description | `Bundle-Description` written to OSGi manifests |
| `reactor.dependencies.api` / `.implementation` / `.compile-only` / `.test-implementation` / `.test-runtime-only` | blank | Comma-separated catalog aliases (`slf4j`, `bundle:testing`, `platform:bom`) applied across all Java modules |
| `reactor.developers` | falls back to `reactor.developer.*` | Multi-maintainer pom `<developers>` entries formatted as `id:Name[:email]; id2:Name2[:email2]` |
| `reactor.scm.monorepo` | `auto` (`auto`, `true`, `false`) | Omits `/<module>` and `/<module>.git` suffixes from pom `<url>` and `<scm>` when modules share one git repo |
| `reactor.bom.auto-include` | `true` | Auto-populates `org.jbax.bom-conventions` constraints for all published OSS sibling modules |
| `reactor.publish.test-fixtures` | `false` | Set `true` to publish `testFixtures` variants into maven poms |
| `reactor.publish.internal-local` | `true` | Set `false` to skip `publishToMavenLocal` on `internal-conventions` modules |
| `reactor.publish.pom-optional` | `false` | Set `true` to emit `<optional>true</optional>` in published maven poms for `optionalImplementation` / `optionalApi` external dependencies |
| `reactor.jmh.enabled` | `true` | Enables auto-detected `src/jmh` source sets and `jmh` `JavaExec` tasks |
| `reactor.jmh.extend-test-classpath` | `false` | Extends `jmh` compile and runtime classpaths with `test` outputs and dependencies |
| `reactor.test.framework` | `testng` (`testng`, `junit`, `none`) | Wires TestNG or JUnit Platform across `test` and `testFixtures` |
| `reactor.test.max-heap` | blank | Default `maxHeapSize` (for example `2g`) on `Test` tasks unless overridden by `-Xmx` in `reactor.test.jvm-args` |
| `reactor.test.jvm-args` | blank | Scoped `Test` JVM flags (`reactor.test.jvm-args.<module>[.<task>]`); see below |
| `reactor.test.max-parallel-forks` | blank (gradle default `1`) | Scoped `Test` worker JVM count (`reactor.test.max-parallel-forks.<module>[.<task>]`); see below |
| `reactor.module.forbid-custom-tasks` | `false` | Fails module builds that register custom gradle tasks in `build.gradle.kts`, including delegated `registering`/`creating`, `tasks { ... }`, and local `apply(from = ...)` scripts (CLI overrides fail with `PROFILE_LOCKED` under a locked profile) |
| `reactor.module.allow-custom-tasks.<module>` | blank | Per-module allowlist for `reactor.module.forbid-custom-tasks`: comma-separated task names or `true` (CLI overrides fail with `PROFILE_LOCKED` under a locked profile) |

### Scoped test JVM flags and parallel forks

`reactor.test.jvm-args` and `reactor.test.max-parallel-forks` resolve by precedence: active profile override, then `<key>.<module>.<task>`, then `<key>.<module>`, then global `<key>` (a more specific entry replaces inherited values).

- `reactor.test.jvm-args`: `none` or blank clears inherited flags; `-Xms<size>` and `-Xmx<size>` set `minHeapSize` and `maxHeapSize` (overriding `reactor.test.max-heap`), and remaining tokens pass through as JVM flags
- `reactor.test.max-parallel-forks`: `none` or blank leaves gradle's default `1`; non-positive or non-integer values fail configuration

```properties
reactor.test.jvm-args=--add-opens=java.base/java.lang=ALL-UNNAMED
reactor.test.jvm-args.app=-Xmx64m
reactor.test.suites.app.stress=stress
reactor.test.jvm-args.app.testSuiteStress=-XX:+UseSerialGC -Xmx16m
reactor.test.jvm-args.core=none

reactor.test.max-parallel-forks=2
reactor.test.max-parallel-forks.app=4
reactor.test.max-parallel-forks.app.allTests=2
reactor.test.max-parallel-forks.core=none
```

See [Running all tests (allTests), opt-in suites (testSuite*), and group runs (-PtestGroups)](fast-builds-and-profiles.md#running-all-tests-alltests-opt-in-suites-testsuite-and-group-runs--ptestgroups) for how parallel forks behave across JUnit 5, TestNG class-discovery tasks, and TestNG xml suites.

## Part 4: Module Kotlin DSL reference

[ReactorDsl.kt](../build-logic/src/main/kotlin/org/gradle/kotlin/dsl/ReactorDsl.kt) exposes module helpers inside `build.gradle.kts`. Each `*Modules(...)` helper resolves `<token>` as `:<token>` when that sibling folder exists, or `:<baseReactorName>-<token>` when prefixed. [ReactorViewPlanner](../build-logic/src/main/kotlin/org/jbax/plan/ReactorViewPlan.kt) and [CouplingReportTask.kt](../build-logic/src/main/kotlin/org/jbax/CouplingReportTask.kt) trace the same edges:

| Helper | Scope | Behavior |
|---|---|---|
| `apiModules("core", ...)` | `dependencies {}` | Adds sibling modules to `api` |
| `implementationModules("core", ...)` | `dependencies {}` | Adds sibling modules to `implementation` |
| `compileOnlyModules("core", ...)` | `dependencies {}` | Adds sibling modules to `compileOnly` |
| `optionalModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to `compileOnly` and `testImplementation` |
| `optionalApiModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to `compileOnlyApi` and `testImplementation` |
| `testModules("test", ...)` | `dependencies {}` | Adds sibling modules to `testImplementation` |
| `testFixturesModules("micrometer", ...)` | `dependencies {}` | Wires `testImplementation(testFixtures(project(...)))` |
| `jmhModules("core", ...)` | `dependencies {}` | Adds sibling modules to `jmhImplementation` (no-op when `reactor.jmh.enabled=false`) |
| `optionalImplementation(libs.a, libs.b)` | `dependencies {}` | Adds external dependencies to `compileOnly` and `testImplementation` (supports `ProviderConvertible` group accessors) |
| `optionalApi(libs.a, ...)` | `dependencies {}` | Adds external dependencies to `compileOnlyApi` and `testImplementation` |
| `jmhImplementation(libs.a, ...)` | `dependencies {}` | Adds dependencies to `jmhImplementation` (no-op when JMH is disabled) |
| `bomPlatform(libs.micronaut.platform)` | `dependencies {}` | Applies `platform(...)` across `implementation`, `compileOnly`, `testImplementation`, `annotationProcessor`, `testAnnotationProcessor`, and `testFixturesImplementation` |
| `testArtifacts(":base")` | `dependencies {}` | Resolves the `testArtifacts` configuration of another reactor module |
| `testMaxHeap("2g")` | top-level | Configures `maxHeapSize` on all `Test` tasks in the module |
| `automaticModuleName("com.acme.core")` | top-level | Overrides `Automatic-Module-Name` on a non-JPMS module |
| `bomExcludes("skip", ...)` | top-level | Excludes exact or short-name sibling modules from auto-populated BOM constraints |
| `exclusiveTestResource("port-8080")` | top-level | Serializes `Test` tasks sharing the same resource name under parallel execution |

## Part 5: Checking workspace health and saving a commit snapshot

Run workspace audits registered in [reactor-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts) after adding modules, moving folders, or upgrading gradle:

```bash
./gradlew checkReactorHealth
./gradlew auditBuildSystem
```

Record the active branch and commit hash of every git repository under `reactor.publish.manifest.dir` (for example `parent/manifests/manifest-20261125-1430.toml`):

```bash
./gradlew generateManifest
```

## Part 6: Adjusting memory and upgrading gradle

Gradle uses a 4 GB daemon heap in [gradle.properties](../gradle.properties). Override it for one command with `-Dorg.gradle.jvmargs`:

```bash
GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx8g" ./gradlew build
```

> NOTE: pass `-Dorg.gradle.jvmargs=...` inside `GRADLE_OPTS`; a bare `-Xmx8g` resizes only the launcher JVM.

Upgrade gradle across `parent/` and generated views:

```bash
./gradlew wrapper --gradle-version latest --distribution-type bin
./gradlew :wrapper
./gradlew help --warning-mode all
./gradlew --stop
```

Next up: [Fast builds, named profiles, and binary dependencies](fast-builds-and-profiles.md#fast-builds-named-profiles-and-binary-dependencies).
