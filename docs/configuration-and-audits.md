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
| [gradle/libs.versions.toml](../gradle/libs.versions.toml) | Optional if `<modulesDir>/gradle/libs.versions.toml` exists | Shared dependency, bundle, plugin, and JDK (`java`) version catalog; `<modulesDir>/gradle/libs.versions.toml` takes precedence over `parent/gradle/libs.versions.toml` automatically when `parent` owns `build-logic/` or in zero-copy views via [SharedCatalogsSettingsPlugin](../build-logic/src/main/kotlin/org/jbax/Helpers.kt) (or set `reactor.catalog.file`) |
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
- `org.jbax.internal-conventions`: private or helper module (`isOss = false` unless configured with `reactorModule { isOss.set(true) }`); remote `PublishToMavenRepository` tasks stay disabled, and `reactor.publish.internal-local=false` also skips `publishToMavenLocal`

Automatic conventions wired by [JavaConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/JavaConventionsPlugin.kt):

- `src/testFixtures`: applies `java-test-fixtures`, wires `reactor.test.framework` and `reactor.dependencies.*` onto `testFixturesImplementation`, and omits `testFixturesApiElements`/`testFixturesRuntimeElements` from published maven poms unless `reactor.publish.test-fixtures=true`
- `src/jmh`: registers a `jmh` source set extending `main`, wires `jmh-core` and `jmh-generator-annprocess` (catalog `jmh` version or `1.37` fallback), and adds a lazy `jmh` `JavaExec` task accepting `-PjmhIncludes=<regex>` and `-PjmhArgs=<args>`
- `src/main/groovy` or `src/test/groovy`: applies gradle's `groovy` plugin and sets `reactor.target.jdk` on `GroovyCompile`
- Kotlin JVM: propagates `reactor.target.jdk` to the Kotlin JVM toolchain when a module applies `org.jetbrains.kotlin.jvm`
- Annotation processors: orders `compileJava` after `processResources` whenever `annotationProcessor` has dependencies
- Reproducible archives: sets `isPreserveFileTimestamps = false` and `isReproducibleFileOrder = true` on all `AbstractArchiveTask` tasks
- API catalogs: registers `generateApiCatalog` to emit per-module markdown API summaries from compiled bytecode and `///` javadoc (see [Generating bytecode markdown API catalogs (generateApiCatalog)](writing-documentation.md#generating-bytecode-markdown-api-catalogs-generateapicatalog))

### Open-source vs. private modules

Open-source modules (`org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }`) get numbered versions (`1.0.14` or git tag versions like `1.2.0`), join `releaseManifest` and `publicExport`, and populate BOMs. Private modules (`org.jbax.internal-conventions`) get date-based versions like `2026.11.25` when `internal-release = "AUTO"` in [gradle/release.versions.toml](../gradle/release.versions.toml). See [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).

## Part 3: Declarative open-source and build properties

Every property lives in [gradle/reactor.properties](../gradle/reactor.properties), accepts `-P<key>=<value>` overrides, and supports `.<module>` and `.<module>.<task>` scoping (see [Module and task scoping](#module-and-task-scoping)):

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
| `reactor.test.max-heap` | blank | Default `maxHeapSize` (for example `2g`) on `Test` tasks unless `-Xmx` is set in `reactor.test.jvm-args` |
| `reactor.test.jvm-args` | blank | `Test` JVM flags (`-Xms`/`-Xmx` override `reactor.test.max-heap`) |
| `reactor.test.max-parallel-forks` | blank (`1`) | `Test` worker JVM count (positive integer) |
| `reactor.module.forbid-custom-tasks` | `false` | Fails module builds that register custom gradle tasks in `build.gradle.kts` (including `registering`/`creating`, `tasks { ... }`, and local `apply(from = ...)`) |
| `reactor.module.allow-custom-tasks.<module>` | blank | Per-module allowlist for `reactor.module.forbid-custom-tasks` (comma-separated task names or `true`); locked profiles reject CLI overrides to either custom-task key with `PROFILE_LOCKED` |

### Module and task scoping

Any `reactor.<key>` can be scoped to a module (`reactor.<key>.<module>`) or, on `Test` tasks (`reactor.test.timeout`, `reactor.test.max-heap`, `reactor.test.jvm-args`, `reactor.test.max-parallel-forks`), to a specific task (`reactor.<key>.<module>.<task>`). Resolution is specificity-first, with `CLI > profile > file` inside each scope (locked profiles reject CLI overrides):

```text
module + task:  reactor.<key>.<module>.<task>   (CLI > profile > file)
module:         reactor.<key>.<module>          (CLI > profile > file)
global:         reactor.<key>                   (CLI > profile > file)
```

In named profiles, module-scoped properties accept `<profile>.<module>.reactor.<key>[.<task>]` (checked first) or `<profile>.reactor.<key>.<module>[.<task>]`, and global defaults use `<profile>.reactor.<key>`.

- List keys (`reactor.test.exclude-groups`, `reactor.test.jvm-args`, `reactor.java.compiler.args`, `reactor.test.suite-pattern`, `reactor.dependencies.*`, and other list properties): bare `=` replaces the inherited list, leading `+` appends (deduplicated), and `none` or blank clears it
- Clearable optional scalars (`reactor.test.timeout`, `reactor.test.max-parallel-forks`, and similar optional keys): `none` or blank clears the inherited value
- `reactor.test.jvm-args`: `-Xms<size>` and `-Xmx<size>` set `minHeapSize` and `maxHeapSize` (overriding `reactor.test.max-heap`); remaining tokens pass through as JVM flags
- `reactor.test.max-parallel-forks`: `none` or blank leaves gradle's default `1`; non-positive or non-integer values fail configuration

```properties
reactor.test.exclude-groups=slow
reactor.test.exclude-groups.app=+flaky
reactor.test.exclude-groups.core=none

reactor.test.jvm-args=--add-opens=java.base/java.lang=ALL-UNNAMED
reactor.test.jvm-args.app=+-Xmx64m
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
| `testArtifacts(":core")` | `dependencies {}` | Resolves the `testArtifacts` configuration of another reactor module |
| `reactorModule { ... }` | top-level | Configures typed module settings on [ReactorModuleExtension.kt](../build-logic/src/main/kotlin/org/jbax/ReactorModuleExtension.kt) |
| `testMaxHeap("2g")` | top-level | Configures `maxHeapSize` on all `Test` tasks in the module |
| `automaticModuleName("com.acme.core")` | top-level | Overrides `Automatic-Module-Name` on a non-JPMS module |
| `bomExcludes("skip", ...)` | top-level | Excludes exact or short-name sibling modules from auto-populated BOM constraints |
| `exclusiveTestResource("port-8080")` | top-level | Serializes `Test` tasks sharing the same resource name under parallel execution |

### Typed module settings (`reactorModule { ... }`)

Configure per-module open-source status, versioning, JPMS, test jars, and shading in `build.gradle.kts` with `reactorModule { ... }` (backed by [ReactorModuleExtension.kt](../build-logic/src/main/kotlin/org/jbax/ReactorModuleExtension.kt) and [ReactorDsl.kt](../build-logic/src/main/kotlin/org/gradle/kotlin/dsl/ReactorDsl.kt)):

```kotlin
reactorModule {
	isOss.set(true)
	revision.set("2.0")
	versionFormat.set("{revision}.{date:yyyyMMdd}")
	automaticModuleName.set("com.acme.core")
	forceModulePath.set(false)
	buildTestJar.set(true)
}
```

Shading and bundled-license settings live on the same block: `shade`, `shadedJarName`, `mainClass`, `agentClass`, `canRetransform`, `canRedefine`, `relocationPrefix`, `bundledLicenseName`, `bundledLicenseUrl`, and `bundledLicenseComments` (see [Shading and non-modular dependencies](shading-and-jpms.md#shading-and-non-modular-dependencies)).

> NOTE: legacy `ext["..."]` assignments (such as `ext["isOss"] = true` or `ext["shade"] = true`) remain supported as lazy fallbacks behind `reactorModule { ... }`.

## Part 5: Checking workspace health and saving a commit snapshot

Run workspace audits registered in [ReactorConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/ReactorConventionsPlugin.kt) after adding modules, moving folders, or upgrading gradle:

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
