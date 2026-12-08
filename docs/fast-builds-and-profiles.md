# Fast builds, named profiles, and binary dependencies

Day-to-day coding works best when compiling and running one test takes seconds instead of minutes. This guide covers four features that keep highly iterative work feedback loops fast while keeping full builds predictable:

1. Opt-in static analysis and coverage so normal `:test` runs skip bytecode instrumentation and extra scanners
2. Explicit configuration in `gradle/reactor.properties` with universal `-P` and `-D` command-line overrides
3. Named build profiles in [gradle/profiles.properties](../gradle/profiles.properties) for shorthand workflows, task guardrails, and wall-clock budgets
4. Binary jar dependency substitution via `reactor.deps.binary` so you only compile the module you're actively changing

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Opt-in static analysis and coverage

[testing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/testing-conventions.gradle.kts) and [static-analysis-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/static-analysis-conventions.gradle.kts) keep normal test runs lightweight by disabling expensive analysis unless you ask for it:

- JaCoCo bytecode instrumentation is turned off during normal `:test` runs and turns on automatically only when a `jacoco*` task is explicitly requested (such as `./gradlew :text:test :text:jacocoTestReport` or `./gradlew test jacocoRootReport`)
- SpotBugs (`spotbugsMain`) and PMD copy/paste detection (`cpdCheck`) never run during ordinary `compileJava` or `test` invocations

See [Quality, static analysis, dependencies, and coupling audits](quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits) for full static analysis and coverage commands.

## Part 2: Explicit configuration and CLI overrides

Every build option lives explicitly in [gradle/reactor.properties](../gradle/reactor.properties), [gradle/profiles.properties](../gradle/profiles.properties), or [gradle.properties](../gradle.properties). You can override any property for a single command without editing checked-in files using `-P<exact.property.name>=<value>` or `-D<exact.property.name>=<value>`:

```bash
# Tighten test timeout and skip HTML report generation for one run:
./gradlew :text:test -Preactor.test.timeout=30s -Preactor.test.reports=false

# Override a profile timeout for one command:
./gradlew :text:quickcheck --tests ParserTest -Pquickcheck.timeout=45s

# Override CPD minimum token count or coupling viewer port:
./gradlew :text:cpdCheck -Preactor.cpd.min-tokens=25
./gradlew couplingUi -Preactor.coupling.ui.port=9090
```

For machine-local defaults that git ignores, put overrides in `gradle/reactor.local.properties` (for `reactor.*` properties) or `gradle/profiles.local.properties` (for named profiles). To keep both files out of the repository entirely, place them in a `reactor.extensions.dir` folder (for example the same folder that holds your custom gradle scripts); the reactor reads `reactor.local.properties` from every extension folder and merges `profiles.local.properties` from them as well. Folders load in the order they appear in `reactor.extensions.dir`, and the same property declared in two folders with different values fails the build, so use `-P<key>=<value>` when you need a one-off override.

### Key inner-loop and runtime properties

| Property | Default | What it controls |
|---|---|---|
| `reactor.test.timeout` | `5m` | Maximum duration for one module `test` task (`ms`, `s`, `m`, or `h`; blank disables the timeout). |
| `reactor.test.reports` | `true` | Generate HTML test reports and TestNG default HTML listeners (`false` skips HTML while keeping JUnit XML). |
| `reactor.test.strict` | `true` | Fail test tasks when any test is disabled, ignored, or skipped at runtime (`TestNG` and `JUnit`). |
| `reactor.test.require-executed` | `true` | Fail executed test tasks that run 0 test cases on `TestNG` or `JUnit` (skipped `NO-SOURCE` and `UP-TO-DATE` tasks do not trip this guard). |
| `reactor.cpd.min-tokens` | `15` | Minimum duplicate token count for `cpdCheck`. |
| `reactor.coupling.ui.port` | `8080` | Loopback HTTP port for `couplingUi` (`0` picks a free port; also overridable via `--port`). |
| `reactor.notify.timeout` | `3s` | HTTP connect and read timeout for webhook conflict alerts (`ms`/`s`/`m`/`h`; blank uses JVM default). |
| `reactor.profiles.file` | `gradle/profiles.properties` | Path to named build profiles (a sibling `.local.properties` file overlays automatically if present). |
| `reactor.profile` | blank | Active profile enforced in guard mode on every gradle command (override via `-Preactor.profile=<name>`). |
| `reactor.profile.lock` | `false` | Lock `reactor.profile` against CLI overrides, bare `./gradlew`, and direct `:test` bypasses (requires `reactor.profile`). |
| `reactor.deps.binary` | blank | Upstream module dependencies resolved from pre-built jars instead of compiling their sources. |
| `reactor.deps.binary.allow-worktree-versions` | `false` | Permit worktree-qualified versions like `1.0.210-2611271430` when resolving unpinned latest binary jars. |

## Part 3: Named build profiles

Named profiles live in [gradle/profiles.properties](../gradle/profiles.properties) (with optional local overrides in `gradle/profiles.local.properties` or in any `reactor.extensions.dir` folder) and are wired by [ReactorProfiles.kt](../build-logic/src/main/kotlin/org/jbax/ReactorProfiles.kt). Here is the starter file checked into `parent/`:

```properties
# Named reactor execution profiles loaded via reactor.profiles.file (optional local overrides in gradle/profiles.local.properties or in any reactor.extensions.dir folder).
# Each profile <name> registers a shorthand Gradle task (e.g. ./gradlew :module:quickcheck --tests FooTest or ./gradlew deployall)
# and can also guard arbitrary invocations via -Preactor.profile=<name> or reactor.profile=<name> in gradle/reactor.local.properties or gradle.view.properties
# (views can set a default profile with `./gradlew createView --profile=<name>` / `./gradlew viewClone --profile=<name>` and `--lock-profile`).
# Any profile entry can be overridden from the command line via -P<profile>.<key>=<value> (e.g. -Pquickcheck.timeout=30s)
# unless `<profile>.lock=true` or `reactor.profile.lock=true` is set, which forbids CLI overrides, bare `./gradlew`, and direct `:test` bypasses.

# Fast inner-loop compile and targeted/full test check with strict guardrails and timeout.
quickcheck.run=compile
quickcheck.choose=test --tests *, test
quickcheck.reject=clean, cleanTest, javadoc, javadocJar, sourcesJar, shadowJar, postShadeJar, assemble, dist*, installDist, spotbugs*, cpd*, pmd*, jacoco*, check, build, publish*, render-docs, --rerun-tasks, --no-daemon
quickcheck.timeout=15s

# Full clean verification and build pipeline.
deployall.run=clean compile test render-docs javadoc build
deployall.timeout=30m
```

### Running shorthand profile tasks

Every profile `<name>` automatically registers a gradle task with that exact name on root and every module:

```bash
# Run quickcheck on one module with specific tests:
./gradlew :text:quickcheck --tests FooTest,BarTest

# Run quickcheck with a wildcard pattern:
./gradlew :text:quickcheck --tests Foo*

# Run quickcheck with all tests in that module:
./gradlew :text:quickcheck --tests *

# Run the full clean verification pipeline across the workspace:
./gradlew deployall
```

When a profile's `<name>.choose` lists non-test task choices instead of tests, pick one with `--choose=<entry>`.

### Profile fields

Each profile supports seven property types:

| Field | Example | What it does |
|---|---|---|
| `<name>.run` | `compile` or `clean compile test javadoc` | Ordered tasks executed when the shorthand task runs. `compile` expands to `compileJava` and `compileTestJava`, and `clean` always runs before later tasks. |
| `<name>.choose` | `test --tests *, test` | Comma-separated choices the caller must pick from (`test --tests *` allows filtered `--tests`, `test` allows `--tests *` / all tests, and other entries name task sets chosen via `--choose=<entry>`). |
| `<name>.reject` | `javadoc, spotbugs*, --rerun-tasks, --no-daemon, --rerun` | Comma-separated task name globs (`*` / `?`) or CLI flags (global gradle flags or any task `--<option>`) that fail the build when present while the profile is active. |
| `<name>.require` | `--offline, --no-build-cache, compileJava` | Comma-separated CLI flags (global gradle flags or any task `--<option>`) or task name globs that fail the build when absent while the profile is active. |
| `<name>.timeout` | `15s` or `30m` | Wall-clock budget for the whole command (`ms`, `s`, `m`, or `h`). Clamps every `Test` task's `timeout` to the remaining budget and fails with `PROFILE_TIMEOUT_EXCEEDED` plus a `TOP_TASKS` timing list if exceeded. |
| `<name>.lock` | `true` or `false` | Locks the profile against `-P`/`-D` CLI tampering (profile keys, `reactor.test.timeout`, profile overrides, and profile source paths), bare `./gradlew`, and direct `:test` bypasses. |
| `<name>.reactor.<key>` | `quickcheck.reactor.test.reports=false` | Profile-specific override for any `reactor.*` property. Explicit `-P` / `-D` CLI flags win over profile defaults unless the profile is locked. |

### Enforcing a profile in guard mode

You don't have to invoke the shorthand task name to benefit from a profile's `reject`, `choose`, `timeout`, and `reactor.*` rules. Pass `-Preactor.profile=<name>` on any ordinary gradle command:

```bash
# Allowed: compiles and runs a filtered test under quickcheck's 15s budget
./gradlew -Preactor.profile=quickcheck :text:test --tests ParserTest

# Blocked: quickcheck rejects javadoc, spotbugs*, and --rerun-tasks
./gradlew -Preactor.profile=quickcheck :text:javadoc
```

If you want guard mode active by default on your machine, pin `reactor.profile=quickcheck` in `gradle/reactor.local.properties` (and override it per run with `-Preactor.profile=` when you need a full build). Alternatively, declare a profile named `default` in `gradle/profiles.properties` or `profiles.local.properties` (for example `default.reject=clean, build, check, assemble, --rerun-tasks, --no-daemon` and `default.lock=true`): it guards unprofiled commands automatically without extra `reactor.*` parameters, while explicit profile tasks (`quickcheck`, `deployall`, etc.) still take precedence and enforce their own `<name>.reject` rules.

### Per-view default profiles and locking

When creating a shared view or worktree clone, you can pin a default profile (and optionally lock it) in `gradle.view.properties`:

```bash
./gradlew createView --module=text --profile=quickcheck --lock-profile
./gradlew viewClone --source-view=text --slug=fix-parser --profile=quickcheck --lock-profile
```

`viewClone` inherits the source view's `reactor.profile` and `reactor.profile.lock` automatically unless overridden with `--profile=<name>` or `--no-lock-profile`. When a profile is locked (via `reactor.profile.lock=true` or `<name>.lock=true`), CLI tampering with profile fields, `reactor.profile*`, `reactor.profiles.file`, `reactor.extensions.*`, `reactor.test.timeout`, or any `<name>.reactor.*` override fails with `PROFILE_LOCKED`, alongside bare `./gradlew` and direct `:test` bypasses. IntelliJ gradle import/sync (`-Didea.sync.active=true` with no build or test tasks) is exempted automatically so locked views still open cleanly in the IDE without allowing test or timeout bypasses.

## Part 4: Binary jar dependency substitution (`reactor.deps.binary`)

In a workspace with dozens of modules, editing `:text` shouldn't make gradle recompile `:base` and `:reflection` from source if you haven't touched them. Setting `reactor.deps.binary` via [BinaryDependencySupport.kt](../build-logic/src/main/kotlin/org/jbax/BinaryDependencySupport.kt) swaps upstream `project(":dep")` dependencies for pre-built jars while keeping your target module compiled from source.

### Specifying which upstream modules use binary jars

| Value | What gets substituted |
|---|---|
| `-Preactor.deps.binary=base,reflection` | Substitute `:base` and `:reflection` with their latest pre-built jars |
| `-Preactor.deps.binary=base:1.0.210` | Substitute `:base` pinned strictly to version `1.0.210` |
| `-Preactor.deps.binary=*` | Substitute every upstream dependency while keeping the target module(s) requested on the command line (or active `reactor.view` targets) compiled from source |
| `-Preactor.deps.binary=*,!base` | Substitute every upstream dependency except `:base`, which stays compiled from source alongside your target module |

### Preparing and running binary dependencies

Every module gets a `publishDepsToMavenLocal` helper task that installs all of its transitive project dependencies into `mavenLocal()` (and builds their `testJar` when `ext["buildTestJar"] = true`):

```bash
# One-time setup: publish all upstream dependencies of :text to ~/.m2/repository
./gradlew :text:publishDepsToMavenLocal

# Fast loop: compile and test only :text while resolving all upstream deps from jars
./gradlew :text:test -Preactor.deps.binary=*

# Or edit :base and :text together while substituting everything else:
./gradlew :text:test -Preactor.deps.binary=*,!base
```

Gradle logs every substituted dependency at the start of the build:

```text
[binary-dep] :base -> base:1.0.210 (mavenLocal)
[binary-dep] :conversions -> conversions:1.0.45 (mavenLocal)
```

### Verifying source vs. binary resolution (`dependencyInsight`)

To confirm whether `:text:test` is exercising your local edits or a published jar, run `dependencyInsight` against `testRuntimeClasspath`. The examples below use a reactor where `:text` depends on `:mid`, and `:mid` depends on `:base`.

Without `reactor.deps.binary`, both modules resolve as live project dependencies:

```bash
./gradlew :text:dependencyInsight --configuration testRuntimeClasspath --dependency mid
```

```text
project ':mid'
  Variant runtimeElements:
    ...

project ':mid'
\--- testRuntimeClasspath
```

A module reached through another module prints the project chain, in this case `:base` behind `:mid`:

```text
project ':base'
  Variant runtimeElements:
    ...

project ':base'
\--- project ':mid'
     \--- testRuntimeClasspath
```

With `-Preactor.deps.binary=*` (after `./gradlew :text:publishDepsToMavenLocal`), gradle substitutes the project dependency with the `mavenLocal()` artifact and logs the jar it picked:

```bash
./gradlew :text:dependencyInsight --configuration testRuntimeClasspath --dependency mid -Preactor.deps.binary=*
```

```text
[binary-dep] :base -> base:1.0.210 (mavenLocal)
[binary-dep] :mid -> mid:1.0.210 (mavenLocal)

com.example:mid:1.0.210 (selected by rule)
  Variant runtimeElements:
    ...

project ':mid' -> com.example:mid:1.0.210
\--- testRuntimeClasspath
```

The `(selected by rule)` reason only appears on the edge the rule rewrote. A module reached through another module's published pom is already a plain module dependency, so it prints no selection reason:

```text
com.example:base:1.0.210
  Variant runtimeElements:
    ...

com.example:base:1.0.210
\--- com.example:mid:1.0.210
     \--- testRuntimeClasspath (requested project ':mid')
```

Excluding `:mid` (`-Preactor.deps.binary=*,!mid`) switches it right back to `project ':mid'` while `:base` stays on its `mavenLocal()` jar, and the rule reason returns to the `:base` edge:

```text
com.example:base:1.0.210 (selected by rule)
  Variant runtimeElements:
    ...

project ':base' -> com.example:base:1.0.210
\--- project ':mid'
     \--- testRuntimeClasspath
```

> NOTE: gradle's `dependencyInsight` only tracks project and maven module coordinates. When a module falls back to a local `build/libs/` jar instead of `mavenLocal()`, it is attached as a `FileCollection` (`files(...)`), so `dependencyInsight` prints `No dependencies matching given input were found in configuration ':text:testRuntimeClasspath'` and only the `[binary-dep] :base -> base:1.0.210 (/path/to/modules/base/build/libs)` log line confirms which jar is in use.

### How two-tier jar resolution works

For each substituted module, [BinaryDependencySupport.kt](../build-logic/src/main/kotlin/org/jbax/BinaryDependencySupport.kt) checks two locations in order:

1. `mavenLocal()` first (`~/.m2/repository`, or `-Dmaven.repo.local`), requiring both `<artifactId>-<version>.jar` and `<artifactId>-<version>.pom`
2. Sibling module `build/libs/` directories as a fallback (inside a view or clone, gradle also checks the backing main workspace's `<module>/build/libs/`). Whenever a module builds a `jar`, `shadowJar`, or `testJar`, it writes a small `<artifactId>-<version>.reactor-artifact.properties` file alongside the jar recording its own dependency metadata so transitive module jars resolve cleanly without compiling upstream sources
3. For `testArtifacts` dependencies (`ext["buildTestJar"] = true`), gradle resolves `<artifactId>-<version>-tests.jar` from `build/libs/` or `mavenLocal()`

If a requested binary jar isn't found in either location, gradle fails loudly with the exact `./gradlew :<dep>:jar` or `./gradlew :<dep>:publishToMavenLocal` command to build it.

### Worktree versions and release safety

- By default, `reactor.deps.binary.allow-worktree-versions=false` skips worktree-qualified jar versions (like `1.0.210-2611271430`) when selecting the latest unpinned version. Set `-Preactor.deps.binary.allow-worktree-versions=true` (or pin the exact version via `base:1.0.210-2611271430`) if you intentionally want a clone-built jar
- Binary dependency substitution is strictly for local development and testing. Both remote `publish` and `prepareRelease` refuse to run while `reactor.deps.binary` is non-empty so every tagged or published release is built and verified from source

Next up: [Focused mini-reactor views and isolated git worktree clones](views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones).
