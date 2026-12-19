# Configuring your workspace and modules

All workspace behavior is controlled by plain `.properties` files and short Kotlin DSL helpers inside each module's `build.gradle.kts`.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Configuration files and override order

Goal: set team defaults in git while keeping machine-local paths, secrets, and one-off CLI overrides separate.

Settings load in a fixed order where later layers override earlier ones:

```text
reactor.common.properties
  -> reactor.properties + reactor/*.properties
  -> reactor/*.local.properties
  -> reactor.local.properties
  -> reactor.extensions.dir local overlays
  -> gradle.properties
  -> gradle.view.properties
  -> -D / -P command-line properties
```

| File | Required? | Purpose |
|---|---|---|
| [gradle/reactor.properties](../gradle/reactor.properties) | Yes | Core workspace identity, maven group, base package, target JDK, POM metadata, profiles, and extensions; starter profiles live in [templates/reactor.properties.common](../templates/reactor.properties.common), [templates/reactor.properties.public](../templates/reactor.properties.public), and [templates/reactor.properties.private](../templates/reactor.properties.private) |
| `gradle/reactor/*.properties` | Optional | Split category files (`api-catalog.properties`, `docs.properties`, `publish.properties`, `quality.properties`, `test.properties`, `version.properties`, `views.properties`) using full `reactor.*` keys |
| `gradle/reactor/*.local.properties` and `gradle/reactor.local.properties` | Optional (gitignored) | Machine-local overrides (`reactor.views.root`, `reactor.secrets.file`, `reactor.extensions.dir`, `reactor.profile`); extra folders in `reactor.extensions.dir` layer on top and fail fast if two folders define conflicting values |
| [gradle/libs.versions.toml](../gradle/libs.versions.toml) | Optional if your modules folder has one | Shared dependency, bundle, plugin, and JDK (`java`) versions; `<modulesDir>/gradle/libs.versions.toml` wins automatically (or set `reactor.catalog.file`) |
| [gradle/profiles.properties](../gradle/profiles.properties) | Optional | Named build profiles (`quickcheck`, `deployall`) with task rules and timeouts |
| [gradle/release.versions.toml](../gradle/release.versions.toml) | Optional | Default `revision` and `internal-release` version settings |
| [gradle.properties](../gradle.properties) | Optional | Daemon heap (`org.gradle.jvmargs`), parallel execution, and build cache |

Example for starting a new workspace from starter templates:

```bash
cd parent
cp templates/reactor.properties.common gradle/reactor.common.properties
cp templates/reactor.properties.private gradle/reactor.properties
```

What happens: shared defaults stay in `reactor.common.properties`, repo-specific settings live in `reactor.properties` (and optional `gradle/reactor/*.properties` category files), and personal overrides stay untracked in `gradle/reactor/*.local.properties` and `gradle/reactor.local.properties`.

### Splitting settings into category files

Problem: keeping test, publishing, versioning, view, quality, doc, and API-catalog settings in one long `gradle/reactor.properties` file gets hard to scan as a workspace grows.

Files:
- Tracked category defaults: `gradle/reactor/*.properties` (for example `api-catalog.properties`, `docs.properties`, `publish.properties`, `quality.properties`, `test.properties`, `version.properties`, `views.properties`), using full `reactor.*` keys in every file.
- Machine-local category overrides (gitignored): `gradle/reactor/*.local.properties`.

Example:

```properties
# gradle/reactor/test.properties (tracked in git)
reactor.test.framework=testng
reactor.test.timeout=5m
reactor.test.jvm-args=-Xmx512m
```

```properties
# gradle/reactor/test.local.properties (gitignored)
reactor.test.timeout=45s
```

What happens: gradle loads `gradle/reactor.properties` and all `gradle/reactor/*.properties` files together as one tracked layer, failing fast if the same key is declared in more than one of those files. Gitignored `gradle/reactor/*.local.properties` files override tracked files, and `gradle/reactor.local.properties` overrides them both.

### Reusing and extending properties

Problem: you want one property to reuse a shared base value or append to a lower layer (such as adding a JVM flag in `reactor.local.properties`) without duplicating long values across files.

Syntax (works in reactor property files and profile files):
- `$(other.key)`: inserts another key's value (profile files can reference both profile keys and `reactor.*` keys).
- `$(same.key)` in a higher layer: extends the value from the lower layer.
- `$(other.key:-default)`: falls back to `default` when `other.key` is unset.
- `$$(`: emits a literal `$(` without expanding it (other placeholders like `{tag}` and `${ENV}` stay untouched).

Example:

```properties
# gradle/reactor.properties
reactor.vendor.url=https://github.com/acme
reactor.scm.url=$(reactor.vendor.url)
reactor.scm.connection=scm:git:$(reactor.scm.url)
reactor.version.initial=$(reactor.custom.initial:-2.0.0)
```

```properties
# gradle/reactor.local.properties (extends the lower layer)
reactor.test.jvm-args=$(reactor.test.jvm-args) -XX:+UseSerialGC
```

What happens: gradle resolves references transitively across layers. Missing keys without a fallback default and circular references fail fast with the offending key name. In locked profiles, CLI overrides are also rejected for any key referenced transitively by the profile.

## Module plugins and automatic conventions

Goal: keep each module's `build.gradle.kts` short while getting consistent builds, tests, archives, and publishing.

Place each module folder beside `parent/` (or under `reactor.modules.dir`):

```text
my-workspace/
  parent/
  my-module/
    settings.gradle.kts              # rootProject.name = "my-module"
    build.gradle.kts                 # one plugin + dependencies
    src/main/java/                   # plus optional src/testFixtures, src/jmh, src/*/groovy
```

Apply one of three plugins in `build.gradle.kts`:

- `org.jbax.publishing-conventions`: public open-source library (`isOss = true`) with sources jar, javadoc jar, reproducible archives, optional OSGi manifest, bundled root `LICENSE*`/`COPYRIGHT*`/`NOTICE*`, maven pom metadata, and publishing tasks
- `org.jbax.bom-conventions`: a 1-line BOM module that automatically adds version constraints for every published open-source sibling module
- `org.jbax.internal-conventions`: private or helper module (`isOss = false` by default); remote publishing stays disabled, and setting `reactor.publish.internal-local=false` also skips `publishToMavenLocal`

What happens automatically when a module has standard folders or plugins:

- `src/testFixtures`: enables gradle's `java-test-fixtures` plugin, wires the configured test framework and shared dependencies, and keeps test fixtures out of published poms unless `reactor.publish.test-fixtures=true`
- `src/jmh`: wires JMH dependencies and adds a `jmh` task (pass `-PjmhIncludes=<regex>` and `-PjmhArgs=<args>`)
- `src/main/groovy` or `src/test/groovy`: enables groovy compilation targeting `reactor.target.jdk`
- Kotlin JVM (`org.jetbrains.kotlin.jvm`): matches the Kotlin JVM target to `reactor.target.jdk`
- Annotation processors: runs `processResources` before `compileJava` whenever `annotationProcessor` has dependencies
- Reproducible jars: strips timestamps and sorts zip entries on every archive so identical inputs produce identical bytes
- API catalogs: adds `generateApiCatalog` to write per-module markdown API summaries (see [Generating markdown API catalogs](writing-documentation.md#generating-markdown-api-catalogs))

### Open-source vs. private modules

Open-source modules (`org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }`) get numbered versions (`1.0.14` or git tags like `1.2.0`), join `releaseManifest` and `publicExport`, and appear in BOMs. Private modules (`org.jbax.internal-conventions`) get date-based versions like `2026.11.25` when `internal-release = "AUTO"` in [gradle/release.versions.toml](../gradle/release.versions.toml). See [How module versions are calculated](releases-and-backports.md#how-module-versions-are-calculated).

## Build properties reference

Goal: tune JDK targets, dependencies, OSGi, publishing, testing, and guardrails in [gradle/reactor.properties](../gradle/reactor.properties) without writing gradle code.

Every property below accepts `-P<key>=<value>` on the command line and can be scoped per module (see [Scoping properties to a module or test task](#scoping-properties-to-a-module-or-test-task)):

| Property | Default | What it controls |
|---|---|---|
| `reactor.target.jdk` | catalog `java` / `27` | Target java release (`--release`), test JDK, groovy, and kotlin JVM target |
| `reactor.baseline.jdk` | configured `reactor.target.jdk` | Baseline JDK before `-PtargetJdk` overrides; backport suffixes (`-jdk17`, `-jdk21`) activate when building below this version |
| `reactor.catalog.file` | auto | Explicit path to the shared `libs.versions.toml` catalog |
| `reactor.java.automatic-module-name` | `none` (`none` or `auto`) | Sets `Automatic-Module-Name` to `<reactor.base.package>.<module>` for modules without `module-info.java` |
| `reactor.javadoc.strict` | `true` | Set `false` to allow javadoc warnings during `javadocJar` |
| `reactor.osgi.enabled` | `false` | Generates reproducible OSGi manifest headers on published modules |
| `reactor.osgi.export` | `!*.internal,!*.internal.*,*;-noimport:=true` | OSGi `-exportcontents` header |
| `reactor.osgi.import` | `*` | OSGi `Import-Package` header |
| `reactor.osgi.description` | module/pom description | OSGi `Bundle-Description` header |
| `reactor.dependencies.api` / `.implementation` / `.compile-only` / `.test-implementation` / `.test-runtime-only` | blank | Comma-separated catalog aliases (`slf4j`, `bundle:testing`, `platform:bom`) added to every java module |
| `reactor.developers` | falls back to `reactor.developer.*` | Multiple pom `<developers>` entries formatted as `id:Name[:email]; id2:Name2[:email2]` |
| `reactor.scm.monorepo` | `auto` (`auto`, `true`, `false`) | Omits `/<module>` and `/<module>.git` from pom URLs when modules share one git repo |
| `reactor.bom.auto-include` | `true` | Auto-adds all published open-source siblings to `org.jbax.bom-conventions` modules |
| `reactor.publish.test-fixtures` | `false` | Set `true` to publish `testFixtures` variants into maven poms |
| `reactor.publish.internal-local` | `true` | Set `false` to skip `publishToMavenLocal` on `internal-conventions` modules |
| `reactor.publish.pom-optional` | `false` | Set `true` to mark `optionalImplementation` / `optionalApi` external dependencies as `<optional>true</optional>` in published poms |
| `reactor.jmh.enabled` | `true` | Enables auto-detected `src/jmh` source sets and `jmh` tasks |
| `reactor.jmh.extend-test-classpath` | `false` | Adds `test` classes and dependencies to `jmh` compile and runtime classpaths |
| `reactor.test.framework` | `testng` (`testng`, `junit`, `none`) | Wires TestNG or JUnit Platform across `test` and `testFixtures` |
| `reactor.test.max-heap` | blank | Default `maxHeapSize` (for example `2g`) on test tasks unless `-Xmx` is set in `reactor.test.jvm-args` |
| `reactor.test.jvm-args` | blank | Extra JVM flags for test runs (`-Xms`/`-Xmx` override `reactor.test.max-heap`) |
| `reactor.test.max-parallel-forks` | blank (`1`) | Number of parallel test worker JVMs (positive integer) |
| `reactor.module.forbid-custom-tasks` | `false` | Fails module builds that register custom gradle tasks in `build.gradle.kts` |
| `reactor.module.allow-custom-tasks.<module>` | blank | Comma-separated task names (or `true`) allowed when `reactor.module.forbid-custom-tasks=true` (locked profiles reject CLI overrides to either key with `PROFILE_LOCKED`) |

### Scoping properties to a module or test task

Goal: override a workspace default for one module (or one test task) without duplicating settings in `build.gradle.kts`.

Append `.<module>` to any `reactor.<key>` (and `.<task>` for `reactor.test.timeout`, `reactor.test.max-heap`, `reactor.test.jvm-args`, and `reactor.test.max-parallel-forks`). More specific scopes win, and within each scope CLI flags beat profiles, which beat property files:

```text
module + task:  reactor.<key>.<module>.<task>   (CLI > profile > file)
module:         reactor.<key>.<module>          (CLI > profile > file)
global:         reactor.<key>                   (CLI > profile > file)
```

- List keys (`reactor.test.exclude-groups`, `reactor.test.jvm-args`, `reactor.java.compiler.args`, `reactor.test.suite-pattern`, `reactor.dependencies.*`): `=` replaces the inherited list, `+` appends without duplicates, and `none` or blank clears it.
- Optional single values (`reactor.test.timeout`, `reactor.test.max-parallel-forks`): `none` or blank clears the inherited value.
- `reactor.test.jvm-args`: `-Xms<size>` and `-Xmx<size>` set test heap sizes; other flags pass straight to the test JVM.

Example:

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

What happens: `:app` inherits `slow` and adds `flaky`, `:core` clears exclusions and JVM flags, and `:app:testSuiteStress` runs with `-XX:+UseSerialGC -Xmx16m`.

## Module build-file helpers

Goal: declare sibling dependencies, optional dependencies, BOM platforms, and module metadata cleanly inside `build.gradle.kts`.

Every `*Modules(...)` helper accepts either the exact folder name (`"core"`) or the unprefixed short name (`"circuitbreaker"` when the folder is `resilience4j-circuitbreaker`). Partial views and coupling audits trace these helpers automatically:

| Helper | Where to call it | What it does |
|---|---|---|
| `apiModules("core", ...)` | `dependencies {}` | Adds sibling modules to `api` |
| `implementationModules("core", ...)` | `dependencies {}` | Adds sibling modules to `implementation` |
| `compileOnlyModules("core", ...)` | `dependencies {}` | Adds sibling modules to `compileOnly` |
| `optionalModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to `compileOnly` and `testImplementation` |
| `optionalApiModules("metrics", ...)` | `dependencies {}` | Adds sibling modules to `compileOnlyApi` and `testImplementation` |
| `testModules("test", ...)` | `dependencies {}` | Adds sibling modules to `testImplementation` |
| `testFixturesModules("micrometer", ...)` | `dependencies {}` | Adds sibling modules' `testFixtures` to `testImplementation` |
| `jmhModules("core", ...)` | `dependencies {}` | Adds sibling modules to `jmhImplementation` (ignored when JMH is off) |
| `optionalImplementation(libs.a, libs.b)` | `dependencies {}` | Adds external libraries to `compileOnly` and `testImplementation` |
| `optionalApi(libs.a, ...)` | `dependencies {}` | Adds external libraries to `compileOnlyApi` and `testImplementation` |
| `jmhImplementation(libs.a, ...)` | `dependencies {}` | Adds external libraries to `jmhImplementation` (ignored when JMH is off) |
| `bomPlatform(libs.micronaut.platform)` | `dependencies {}` | Applies `platform(...)` across implementation, compileOnly, test, annotation processor, and testFixtures |
| `testArtifacts(":core")` | `dependencies {}` | Pulls another module's shared test jar (when `buildTestJar` is enabled) |
| `reactorModule { ... }` | top-level | Configures per-module versioning, JPMS, test jars, and shading |
| `testMaxHeap("2g")` | top-level | Sets `maxHeapSize` on all test tasks in the module |
| `automaticModuleName("com.acme.core")` | top-level | Sets `Automatic-Module-Name` on a non-JPMS module |
| `bomExcludes("skip", ...)` | top-level | Excludes sibling modules from an auto-populated BOM |
| `exclusiveTestResource("port-8080")` | top-level | Prevents parallel test tasks claiming the same resource name from running at the same time |

### Per-module settings (`reactorModule { ... }`)

Use `reactorModule { ... }` at the top level of `build.gradle.kts` when a single module needs custom settings:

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

Shading and bundled-license options (`shade`, `shadedJarName`, `mainClass`, `agentClass`, `canRetransform`, `canRedefine`, `relocationPrefix`, `bundledLicenseName`, `bundledLicenseUrl`, `bundledLicenseComments`) live in the same block; see [Packaging non-modular dependencies and fat jars](shading-and-jpms.md#packaging-non-modular-dependencies-and-fat-jars).

> NOTE: older `ext["isOss"] = true` style assignments still work as fallbacks behind `reactorModule { ... }`.

## Health checks, git snapshots, memory, and gradle upgrades

### Checking workspace health

Problem: after adding modules, moving folders, or upgrading gradle, you want to verify every module's `settings.gradle.kts` and catalog link before running a full build.

Run from `parent/`:

```bash
./gradlew checkReactorHealth
./gradlew auditBuildSystem
```

What happens: `checkReactorHealth` reports `[OK]`, `[WARN]`, or `[ERROR]` for every discovered module folder; `auditBuildSystem` also prints the active gradle version and checks that the `libs` version catalog resolved cleanly.

### Saving a git commit snapshot

Problem: you want a record of the exact branch and commit hash of every git repo in your workspace.

Run from `parent/`:

```bash
./gradlew generateManifest
```

What happens: writes a timestamped TOML snapshot under `reactor.publish.manifest.dir` (for example `parent/manifests/manifest-20261125-1430.toml`).

### Raising daemon memory for one run

Problem: a large build or analysis task needs more than the 4 GB heap configured in [gradle.properties](../gradle.properties).

Run with `GRADLE_OPTS`:

```bash
GRADLE_OPTS="-Dorg.gradle.jvmargs=-Xmx8g" ./gradlew build
```

> NOTE: pass `-Dorg.gradle.jvmargs=...` inside `GRADLE_OPTS`; a bare `-Xmx8g` resizes only the short-lived launcher JVM, not the gradle daemon.

### Upgrading gradle

Run from `parent/` to update the wrapper across `parent/` and then refresh any views:

```bash
./gradlew wrapper --gradle-version latest --distribution-type bin
./gradlew :wrapper
./gradlew help --warning-mode all
./gradlew --stop
```

What happens: updates `gradle-wrapper.properties` and the wrapper jar, surfaces any deprecation warnings with `--warning-mode all`, and stops old daemons so the next run picks up the new version.

Next up: [Fast builds, profiles, and test gates](fast-builds-and-profiles.md#fast-builds-profiles-and-test-gates).
