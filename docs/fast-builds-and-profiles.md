# Fast builds, named profiles, and binary dependencies

Opt-in analysis, CLI property overrides, named build profiles with guardrails and timeouts, and binary jar dependency substitution.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Opt-in static analysis and coverage

[TestingConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/TestingConventionsPlugin.kt) and [StaticAnalysisConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/StaticAnalysisConventionsPlugin.kt) keep `:test` runs lightweight:

- JaCoCo bytecode instrumentation activates only when you request a `jacoco*` task (for example `./gradlew :text:test :text:jacocoTestReport` or `./gradlew test jacocoRootReport`)
- SpotBugs (`spotbugsMain`) and PMD copy/paste detection (`cpdCheck`) run only when requested

See [Quality, static analysis, dependencies, and coupling audits](quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits) for full commands.

## Part 2: Explicit configuration and CLI overrides

Every build option lives in [gradle/reactor.properties](../gradle/reactor.properties), [gradle/profiles.properties](../gradle/profiles.properties), or [gradle.properties](../gradle.properties). Override any property for one command with `-P<exact.property.name>=<value>` or `-D<exact.property.name>=<value>`:

```bash
./gradlew :text:test -Preactor.test.timeout=30s -Preactor.test.reports=false
./gradlew :text:quickcheck --tests ParserTest -Pquickcheck.timeout=45s
./gradlew :text:cpdCheck -Preactor.cpd.min-tokens=25
./gradlew couplingUi -Preactor.coupling.ui.port=9090
```

Put machine-local overrides in gitignored `gradle/reactor.local.properties`, `gradle/profiles.local.properties`, or `reactor.extensions.dir` (see [Part 1: Configuration files and layering](configuration-and-audits.md#part-1-configuration-files-and-layering)).

### Key inner-loop and runtime properties

All `reactor.*` keys below follow the scoping and merge rules (`=`, `+`, `none`/blank) in [Module and task scoping](configuration-and-audits.md#module-and-task-scoping):

| Property | Default | What it controls |
|---|---|---|
| `reactor.test.timeout` | `5m` | Per-module `test` duration limit (`ms`, `s`, `m`, `h`) |
| `reactor.test.jvm-args` | blank | `Test` JVM flags (`-Xms`/`-Xmx` override `reactor.test.max-heap`) |
| `reactor.test.max-parallel-forks` | blank (`1`) | `Test` worker JVM count (positive integer) |
| `reactor.test.suite-pattern` | `*.xml` | Comma-separated globs relative to `reactor.test.suite`'s folder registering `testSuite<Name>` tasks for matching TestNG `<suite>` xml files |
| `reactor.test.suites.<name>` | unset | Declares a `testSuite<Name>` task from TestNG groups, JUnit 5 tags, or a TestNG xml path (per-module: `reactor.test.suites.<module>.<name>`) |
| `reactor.test.exclude-groups` | blank | Comma-separated TestNG groups or JUnit 5 `@Tag` values excluded from `:test`, merged with `<exclude>` rules in `testng.xml` |
| `reactor.test.groups` | blank | Comma-separated TestNG groups or JUnit 5 tags included on `:test` (CLI shorthand: `-PtestGroups=<g1,g2>`; runs matching TestNG groups directly, or filters `-PsuiteFile` when set) |
| `reactor.test.reports` | `true` | Generates HTML test reports and TestNG HTML listeners (`false` keeps JUnit xml only) |
| `reactor.test.strict` | `true` | Fails test tasks when any test is disabled, ignored, or skipped at runtime (`TestNG` and `JUnit`) |
| `reactor.test.require-executed` | `true` | Fails executed test tasks that run 0 test cases (`NO-SOURCE` and `UP-TO-DATE` tasks are exempt) |
| `reactor.cpd.min-tokens` | `15` | Minimum duplicate token count for `cpdCheck` |
| `reactor.coupling.ui.port` | `8080` | Loopback HTTP port for `couplingUi` (`0` picks a free port; also `--port`) |
| `reactor.notify.timeout` | `3s` | HTTP connect and read timeout for webhook conflict alerts (`ms`/`s`/`m`/`h`; blank uses JVM default) |
| `reactor.profiles.file` | `gradle/profiles.properties` | Path to named build profiles (overlays a sibling `.local.properties` if present) |
| `reactor.profile` | blank | Active profile enforced in guard mode (override via `-Preactor.profile=<name>`) |
| `reactor.profile.lock` | `false` | Locks `reactor.profile` against CLI overrides, bare `./gradlew`, and direct `:test` bypasses (requires `reactor.profile`) |
| `reactor.deps.binary` | blank | Upstream module dependencies resolved from pre-built jars instead of source |
| `reactor.deps.binary.allow-worktree-versions` | `false` | Permits worktree-qualified versions like `1.0.210-2611271430` when resolving unpinned latest binary jars |

### Running all tests (`allTests`), opt-in suites (`testSuite*`), and group runs (`-PtestGroups`)

Every TestNG or JUnit 5 module also exposes `allTests` to run every group and tag (inheriting `parallel` and `thread-count` from `reactor.test.suite` on TestNG). Both `allTests` and `testSuite*` tasks write to `build/test-results/<task>`, enforce `reactor.test.strict` and `reactor.test.require-executed`, and are listed in `quickcheck.reject`:

```bash
./gradlew :app:allTests
./gradlew :app:allTests --tests SlowIntegrationTest
./gradlew :app:testSuiteIntegration
./gradlew :app:test -PtestGroups=slow,smoke --tests SlowIntegrationTest
./gradlew :app:allTests -Preactor.test.max-parallel-forks=4
```

`reactor.test.max-parallel-forks` distributes test classes across separate worker JVMs for JUnit 5 tasks and TestNG class-discovery tasks (`allTests`, `-PtestGroups`, and group-based `testSuite*`). TestNG xml-suite tasks (`:test` with `testng.xml` and xml-based `testSuite*`) run in one worker JVM and use `<suite parallel="..." thread-count="...">`.

> NOTE: each fork launches its own JVM with the configured heap and TestNG thread count.

## Part 3: Named build profiles

[ReactorProfiles.kt](../build-logic/src/main/kotlin/org/jbax/ReactorProfiles.kt) loads named profiles from [gradle/profiles.properties](../gradle/profiles.properties), with optional local overlays in `gradle/profiles.local.properties` or `reactor.extensions.dir`:

```properties
# Named build profiles (overlaid by profiles.local.properties and extension folders).
# Run via ./gradlew :mod:<profile> or enforce globally via reactor.profile=<name>.

# Fast compile and test loop with a short timeout.
quickcheck.run=compile
quickcheck.choose=test --tests *, test
quickcheck.reject=clean, cleanTest, javadoc, javadocJar, sourcesJar, shadowJar, postShadeJar, assemble, dist*, installDist, spotbugs*, cpd*, pmd*, jacoco*, check, build, publish*, render-docs, testSuite*, allTests, --rerun-tasks, --no-daemon
quickcheck.timeout=15s

# Full clean build and verification.
deployall.run=clean compile test render-docs javadoc build
deployall.timeout=30m
```

### Running shorthand profile tasks

Every profile `<name>` registers a gradle task on root and every module:

```bash
./gradlew :text:quickcheck --tests ParserTest,ScannerTest
./gradlew :text:quickcheck --tests Parser*
./gradlew :text:quickcheck --tests *
./gradlew deployall
```

For non-test choices declared in `<name>.choose`, pass `--choose=<entry>`.

### Profile fields

| Field | Example | What it does |
|---|---|---|
| `<name>.run` | `compile` or `clean compile test javadoc` | Ordered tasks run by the shorthand task (`compile` expands to `compileJava` + `compileTestJava`; `clean` runs first) |
| `<name>.choose` | `test --tests *, test` | Comma-separated required choices (`test --tests *` allows filtered `--tests`, `test` allows all tests, other entries select via `--choose=<entry>`) |
| `<name>.reject` | `javadoc, spotbugs*, --rerun-tasks, --no-daemon, --rerun` | Comma-separated task globs (`*` / `?`) or CLI flags that fail the build when present |
| `<name>.require` | `--offline, --no-build-cache, compileJava` | Comma-separated CLI flags or task globs that fail the build when absent |
| `<name>.timeout` | `15s` or `30m` | Whole-command wall-clock budget (`ms`, `s`, `m`, `h`); clamps `Test` task timeouts to remaining budget and fails with `PROFILE_TIMEOUT_EXCEEDED` and `TOP_TASKS` |
| `<name>.lock` | `true` or `false` | Locks the profile against `-P`/`-D` overrides (profile keys, `reactor.profile*`, `reactor.profiles.file`, `reactor.extensions.*`, `reactor.test.timeout*`, `reactor.module.forbid-custom-tasks`, `reactor.module.allow-custom-tasks.*`, `<name>.reactor.*`), bare `./gradlew`, and direct `:test` bypasses (`PROFILE_LOCKED`) |
| `<name>.reactor.<key>` | `quickcheck.reactor.test.reports=false` | Profile default for any `reactor.*` key (CLI `-P`/`-D` wins unless locked) |
| `<name>.<module>.<field>` | `default.heavy.reject=+cleanTest, javadoc, --no-build-cache` | Per-module override for `run`, `choose`, `reject`, `require`, `timeout`, `lock`, or `reactor.<key>` (see [Per-module profile overrides](#per-module-profile-overrides)) |

#### Per-module profile overrides

Scope any profile field to one module with `<name>.<module>.{run|choose|reject|require|timeout|lock}` or `<name>.<module>.reactor.<key>[.<task>]`:

- `run`, `choose`, `reject`, `require`, and `timeout` follow the same `=` replace, `+` append, and `none`/blank clear rules as [Module and task scoping](configuration-and-audits.md#module-and-task-scoping)
- Module-scoped task rejects apply only to that module's tasks; flag rejects, flag requires, and timeout overrides apply only when that module is targeted, leaving sibling modules unaffected

```properties
default.heavy.reject=+cleanTest, javadoc, --no-build-cache
default.heavy.timeout=2m
quickcheck.heavy.timeout=none
quickcheck.heavy.reactor.test.max-parallel-forks=2
```

### Enforcing a profile in guard mode

Pass `-Preactor.profile=<name>` on any gradle command to enforce `reject`, `choose`, `require`, `timeout`, and `reactor.*` rules:

```bash
./gradlew -Preactor.profile=quickcheck :text:test --tests ParserTest
./gradlew -Preactor.profile=quickcheck :text:javadoc   # blocked by quickcheck.reject
```

Pin `reactor.profile=quickcheck` in `gradle/reactor.local.properties` for a machine-local default, or clear it per run with `-Preactor.profile=`. To guard unprofiled commands while letting explicit profile tasks take precedence, declare a `default` profile in `gradle/profiles.properties` or `profiles.local.properties` (for example `default.reject=clean, build, check, assemble, --rerun-tasks, --no-daemon` and `default.lock=true`).

### Per-view default profiles and locking

Pin a default profile (and optional lock) in `gradle.view.properties` when creating views or clones:

```bash
./gradlew createView --module=text --profile=quickcheck --lock-profile
./gradlew viewClone --source-view=text --slug=fix-parser --profile=quickcheck --lock-profile
```

`viewClone` inherits `reactor.profile` and `reactor.profile.lock` from the source view unless overridden with `--profile=<name>` or `--no-lock-profile`. Locked views exempt intellij gradle sync (`-Didea.sync.active=true` with no build or test tasks) so IDE import still works.

## Part 4: Binary jar dependency substitution (`reactor.deps.binary`)

Setting `reactor.deps.binary` via [BinaryDependencySupport.kt](../build-logic/src/main/kotlin/org/jbax/BinaryDependencySupport.kt) swaps upstream `project(":dep")` dependencies for pre-built jars while compiling your target module from source.

### Specifying which upstream modules use binary jars

| Value | What gets substituted |
|---|---|
| `-Preactor.deps.binary=base,util` | Latest pre-built jars for `:base` and `:util` |
| `-Preactor.deps.binary=base:1.0.210` | `:base` pinned to version `1.0.210` |
| `-Preactor.deps.binary=*` | Every upstream dependency; CLI or `reactor.view` target modules stay compiled from source |
| `-Preactor.deps.binary=*,!base` | Every upstream dependency except `:base` |

### Preparing and running binary dependencies

Run `publishDepsToMavenLocal` once to install all transitive project dependencies into `mavenLocal()` (and build their `testJar` when `reactorModule { buildTestJar.set(true) }` is set):

```bash
./gradlew :text:publishDepsToMavenLocal
./gradlew :text:test -Preactor.deps.binary=*
./gradlew :text:test -Preactor.deps.binary=*,!base
```

Gradle logs each substituted module at startup:

```text
[binary-dep] :base -> base:1.0.210 (mavenLocal)
[binary-dep] :util -> util:1.0.45 (mavenLocal)
```

### Verifying source vs. binary resolution (`dependencyInsight`)

Run `dependencyInsight` against `testRuntimeClasspath` to confirm whether an upstream module resolves from source (`project ':mid'`) or a jar (`selected by rule`):

```bash
./gradlew :text:dependencyInsight --configuration testRuntimeClasspath --dependency mid -Preactor.deps.binary=*
```

```text
[binary-dep] :base -> base:1.0.210 (mavenLocal)
[binary-dep] :mid -> mid:1.0.210 (mavenLocal)

com.example:mid:1.0.210 (selected by rule)
project ':mid' -> com.example:mid:1.0.210
\--- testRuntimeClasspath
```

Transitive dependencies pulled through a published pom appear as plain module edges without `(selected by rule)`. Excluding `:mid` (`-Preactor.deps.binary=*,!mid`) restores `project ':mid'` and shifts `(selected by rule)` onto `:base`.

> NOTE: when a module falls back to a local `build/libs/` jar instead of `mavenLocal()`, gradle attaches it as a `FileCollection` (`files(...)`); `dependencyInsight` reports no matching coordinates and the `[binary-dep] :base -> base:1.0.210 (/path/to/modules/base/build/libs)` log line confirms the active jar.

### How two-tier jar resolution works

For each substituted module, [BinaryDependencySupport.kt](../build-logic/src/main/kotlin/org/jbax/BinaryDependencySupport.kt) checks:

1. `mavenLocal()` (`~/.m2/repository` or `-Dmaven.repo.local`), requiring both `<artifactId>-<version>.jar` and `<artifactId>-<version>.pom`
2. Sibling `build/libs/` directories (plus the backing main workspace's `<module>/build/libs/` inside views or clones), reading `<artifactId>-<version>.reactor-artifact.properties` emitted alongside `jar`, `shadowJar`, and `testJar` to resolve transitive jars
3. For `testArtifacts` (`reactorModule { buildTestJar.set(true) }`), `<artifactId>-<version>-tests.jar` from `build/libs/` or `mavenLocal()`

Missing jars fail fast with the exact `./gradlew :<dep>:jar` or `./gradlew :<dep>:publishToMavenLocal` command.

### Worktree versions and release safety

- `reactor.deps.binary.allow-worktree-versions=false` (default) skips worktree-qualified versions (`1.0.210-2611271430`) for unpinned resolution; set `true` or pin `base:1.0.210-2611271430` to use a clone-built jar
- Remote `publish` and `prepareRelease` refuse to run while `reactor.deps.binary` is non-empty

Next up: [Focused mini-reactor views and isolated git worktree clones](views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones).
