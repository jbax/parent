# Configuration, module DSL, and workspace audits

This guide documents `parent`'s configuration layering, module conventions, declarative open-source build properties, Kotlin DSL helpers, workspace audit tasks, daemon memory tuning, and gradle upgrades.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Configuration files and layering

Settings load in deterministic order so later layers override earlier ones:

```text
reactor.common.properties
  -> reactor.properties
  -> reactor.local.properties
  -> reactor.extensions.dir local overlays
  -> gradle.properties
  -> gradle.view.properties
  -> -D / -P command-line properties
```

Files you edit after cloning `parent/`:

| File | Required? | Purpose |
|---|---|---|
| [gradle/reactor.properties](../gradle/reactor.properties) | Yes | Project identity (`reactor.name`, `reactor.group`, `reactor.base.package`), `reactor.target.jdk`, `reactor.test.framework`, vendor/developer/SCM metadata, OSGi, shared dependencies, and publishing rules; starter profiles live in `templates/reactor.properties.*` |
| [gradle/libs.versions.toml](../gradle/libs.versions.toml) | Optional if `<modulesDir>/gradle/libs.versions.toml` exists | Shared dependency, bundle, plugin, and JDK (`java`) version catalog; when omitted in `parent/`, [ReactorViewSettingsPlugin](../build-logic/src/main/kotlin/org/jbax/Helpers.kt) automatically reads `<modulesDir>/gradle/libs.versions.toml` (or the path in `reactor.catalog.file`) |
| `gradle/reactor.local.properties` | Optional (gitignored) | Machine-local overrides (`reactor.views.root`, `reactor.secrets.file`, `reactor.extensions.dir`, personal `reactor.profile`); a `reactor.local.properties` and optional `profiles.local.properties` inside any `reactor.extensions.dir` folder layer on top (conflicting values across extension folders fail fast) |
| [gradle/profiles.properties](../gradle/profiles.properties) | Optional | Named build profiles such as `quickcheck` and `deployall` with task guardrails and wall-clock timeouts |
| [gradle/release.versions.toml](../gradle/release.versions.toml) | Optional | Default `revision` and `internal-release` version settings |
| [gradle.properties](../gradle.properties) | Optional | Daemon heap (`org.gradle.jvmargs`), parallel execution, and build-cache flags |

## Part 2: Module structure and built-in conventions

Place each module folder beside `parent/` (or under `reactor.modules.dir`):

```text
my-workspace/
  parent/                            # clone of this repo
  my-module/
    settings.gradle.kts              # rootProject.name = "my-module"
    build.gradle.kts                 # applies publishing-conventions, bom-conventions, or internal-conventions
    src/main/java/                   # Java sources (plus optional src/testFixtures, src/jmh, src/*/groovy)
```

Three top-level module plugins cover every module role:

- `org.jbax.publishing-conventions`: public open-source library (`isOss = true` by default) with sources jar, javadoc jar, reproducible archives, optional OSGi manifest via `bnd`, bundled root `LICENSE*`/`COPYRIGHT*`/`NOTICE*`, maven pom metadata, and publishing tasks
- `org.jbax.bom-conventions`: `java-platform` BOM module that auto-populates `api` constraints for every published OSS sibling module (respecting multi-repo versions and sliced partial views)
- `org.jbax.internal-conventions`: private or helper module (`isOss = false` unless explicitly set to `ext["isOss"] = true`); remote `PublishToMavenRepository` tasks stay disabled, and setting `reactor.publish.internal-local=false` also skips `publishToMavenLocal`

Automatic module conventions wired by [java-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/java-conventions.gradle.kts) with zero per-module boilerplate:

- Auto-detected `src/testFixtures`: applies `java-test-fixtures`, wires the configured `reactor.test.framework` and `reactor.dependencies.*` onto `testFixturesImplementation`, and suppresses `testFixturesApiElements`/`testFixturesRuntimeElements` from published maven poms unless `reactor.publish.test-fixtures=true`
- Auto-detected `src/jmh`: registers a `jmh` source set extending `main`, wires `jmh-core` and `jmh-generator-annprocess` (catalog `jmh` version or `1.37` fallback), and registers a lazy `jmh` `JavaExec` task accepting `-PjmhIncludes=<regex>` and `-PjmhArgs=<args>`
- Auto-detected `src/main/groovy` or `src/test/groovy`: applies gradle's bundled `groovy` plugin and propagates `reactor.target.jdk` to `GroovyCompile`
- Kotlin JVM coexistence: when a module applies `org.jetbrains.kotlin.jvm` (in any order relative to `publishing-conventions`), `java-conventions` propagates `reactor.target.jdk` to the Kotlin JVM toolchain automatically
- Annotation-processor resource ordering: lazily wires `compileJava` to depend on `processResources` whenever `annotationProcessor` has dependencies
- Reproducible archives: sets `isPreserveFileTimestamps = false` and `isReproducibleFileOrder = true` on all `AbstractArchiveTask` tasks

### Open-source vs. private modules

Open-source modules (`org.jbax.publishing-conventions` or `ext["isOss"] = true`) receive numbered versions (`1.0.14` or Git tag versions like `1.2.0`), participate in `releaseManifest` and `publicExport`, and auto-populate BOMs. Private modules (`org.jbax.internal-conventions` without `isOss = true`) receive date-based versions like `2026.11.25` when `internal-release = "AUTO"` in [gradle/release.versions.toml](../gradle/release.versions.toml) and cannot slip into public releases. See [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).

## Part 3: Declarative open-source and build properties

Every property below lives in [gradle/reactor.properties](../gradle/reactor.properties) and can be overridden on the command line via `-P<key>=<value>`:

| Property | Default | What it controls |
|---|---|---|
| `reactor.target.jdk` | catalog `java` / `27` | Target bytecode release (`--release`), test launcher, Groovy, and Kotlin JVM target |
| `reactor.baseline.jdk` | configured `reactor.target.jdk` | Baseline JDK before `-PtargetJdk` overrides; backport artifact suffixes (`-jdk17`, `-jdk21`) activate only when `effectiveTargetJdk < baselineJdk` |
| `reactor.catalog.file` | auto (`gradle/libs.versions.toml` or `<modulesDir>/gradle/libs.versions.toml`) | Explicit path to the shared version catalog file |
| `reactor.java.automatic-module-name` | `none` (`none` or `auto`) | When `auto`, computes `<reactor.base.package>.<sanitizedSuffix>` (handling leading digits and Java keywords) for modules without `module-info.java` |
| `reactor.javadoc.strict` | `true` | Set `false` for legacy codebases whose javadoc warnings should not fail `javadocJar` |
| `reactor.osgi.enabled` | `false` | Enables `biz.aQute.bnd.builder` on published OSS modules with reproducible OSGi manifest headers |
| `reactor.osgi.export` | `!*.internal,!*.internal.*,*;-noimport:=true` | Custom `-exportcontents` directive for OSGi bundles |
| `reactor.osgi.import` | `*` | Custom `Import-Package` directive for OSGi bundles |
| `reactor.osgi.description` | module/POM description | `Bundle-Description` written to OSGi manifests |
| `reactor.dependencies.api` / `.implementation` / `.compile-only` / `.test-implementation` / `.test-runtime-only` | blank | Comma-separated catalog aliases (`slf4j`, `bundle:testing`, `platform:bom`) applied across all Java modules |
| `reactor.developers` | falls back to `reactor.developer.*` | Multi-maintainer POM `<developers>` entries formatted as `id:Name[:email]; id2:Name2[:email2]` |
| `reactor.scm.monorepo` | `auto` (`auto`, `true`, `false`) | Omits `/<module>` and `/<module>.git` suffixes from POM `<url>` and `<scm>` when modules share one Git repo |
| `reactor.bom.auto-include` | `true` | Auto-populates `org.jbax.bom-conventions` constraints for all published OSS sibling modules |
| `reactor.publish.test-fixtures` | `false` | Keeps `testFixtures` variants out of published maven poms unless explicitly set `true` |
| `reactor.publish.internal-local` | `true` | Set `false` to skip `publishToMavenLocal` on unpublished `internal-conventions` modules |
| `reactor.publish.pom-optional` | `false` | Set `true` to emit `<optional>true</optional>` in published maven poms for `optionalImplementation` / `optionalApi` external dependencies |
| `reactor.jmh.enabled` | `true` | Enables auto-detected `src/jmh` source sets and `jmh` `JavaExec` tasks |
| `reactor.jmh.extend-test-classpath` | `false` | Extends `jmh` compile and runtime classpaths with `test` outputs and dependencies |
| `reactor.test.framework` | `testng` (`testng`, `junit`, `none`) | Wires TestNG or JUnit Platform automatically across `test` and `testFixtures` |
| `reactor.test.max-heap` | blank | Sets `maxHeapSize` (for example `2g`) on all `Test` tasks across modules |
| `reactor.test.jvm-args` | blank | Extra JVM flags forwarded to every `Test` task (such as `--add-opens=...`) |

## Part 4: Module Kotlin DSL reference

[ReactorDsl.kt](../build-logic/src/main/kotlin/org/gradle/kotlin/dsl/ReactorDsl.kt) adds concise dependency and module helpers available directly inside any module's `build.gradle.kts`. Every `*Modules(...)` helper resolves each token as `:<token>` when that sibling directory exists, or `:<baseReactorName>-<token>` when prefixed (and [ReactorViewPlanner](../build-logic/src/main/kotlin/org/jbax/plan/ReactorViewPlan.kt) plus [CouplingReportTask.kt](../build-logic/src/main/kotlin/org/jbax/CouplingReportTask.kt) trace the exact same edges):

| Helper | Scope | Behavior |
|---|---|---|
| `apiModules("core", ...)` | `dependencies {}` | Adds sibling modules to `api` |
| `implementationModules("core", ...)` | `dependencies {}` | Adds sibling modules to `implementation` |
| `compileOnlyModules("core", ...)` | `dependencies {}` | Adds sibling modules to `compileOnly` |
| `optionalModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to both `compileOnly` and `testImplementation` |
| `optionalApiModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to both `compileOnlyApi` and `testImplementation` |
| `testModules("test", ...)` | `dependencies {}` | Adds sibling modules to `testImplementation` |
| `testFixturesModules("micrometer", ...)` | `dependencies {}` | Wires `testImplementation(testFixtures(project(...)))` |
| `jmhModules("core", ...)` | `dependencies {}` | Adds sibling modules to `jmhImplementation` (no-op when `reactor.jmh.enabled=false`) |
| `optionalImplementation(libs.a, libs.b)` | `dependencies {}` | Adds one or more external dependencies to `compileOnly` and `testImplementation` (supports `ProviderConvertible` group accessors) |
| `optionalApi(libs.a, ...)` | `dependencies {}` | Adds one or more external dependencies to `compileOnlyApi` and `testImplementation` |
| `jmhImplementation(libs.a, ...)` | `dependencies {}` | Adds dependencies to `jmhImplementation` (no-op when JMH is disabled) |
| `bomPlatform(libs.micronaut.platform)` | `dependencies {}` | Applies `platform(...)` across `implementation`, `compileOnly`, `testImplementation`, `annotationProcessor`, `testAnnotationProcessor`, and `testFixturesImplementation` |
| `testArtifacts(":base")` | `dependencies {}` | Resolves the `testArtifacts` configuration of another reactor module |
| `testMaxHeap("2g")` | top-level | Configures `maxHeapSize` on all `Test` tasks in the module |
| `automaticModuleName("com.acme.core")` | top-level | Overrides the `Automatic-Module-Name` manifest entry on a non-JPMS module |
| `bomExcludes("skip", ...)` | top-level | Excludes exact or short-name sibling modules from auto-populated BOM constraints |
| `exclusiveTestResource("port-8080")` | top-level | Serializes `Test` tasks sharing the same resource name under parallel execution |

## Part 5: Checking workspace health and saving a commit snapshot

After adding modules, reorganizing folders, or upgrading gradle, run the audit tasks registered in [reactor-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts):

```bash
./gradlew checkReactorHealth
./gradlew auditBuildSystem
```

Sample output:

```text
--- Build System Audit Result ---
Active Gradle Version: 9.9.3
[OK] 'libs' Catalog: Resolved (4 libraries)

[OK] All modules have healthy infrastructure links!
-----------------------------------
```

When your projects live in separate Git repositories and you want a snapshot file recording the current branch and commit hash of every repo, run:

```bash
./gradlew generateManifest
```

This writes a timestamped TOML file under `reactor.publish.manifest.dir`, such as `parent/manifests/manifest-20261125-1430.toml`.

## Part 6: Adjusting memory and upgrading gradle

Gradle runs with a 4 GB heap configured in [gradle.properties](../gradle.properties). To allocate more memory for a heavy build without editing checked-in files:

```bash
GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx8g" ./gradlew build
```

> NOTE: always pass `-Dorg.gradle.jvmargs=...` here. A plain `-Xmx8g` in `GRADLE_OPTS` only resizes the tiny launcher JVM and leaves the gradle daemon heap unchanged.

To upgrade gradle across `parent/` and all generated views:

```bash
./gradlew wrapper --gradle-version latest --distribution-type bin
./gradlew :wrapper
./gradlew help --warning-mode all
./gradlew --stop
```

Next up: [Fast builds, named profiles, and binary dependencies](fast-builds-and-profiles.md#fast-builds-named-profiles-and-binary-dependencies).
