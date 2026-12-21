# Fast builds, profiles, and test gates

Keep day-to-day compile and test runs fast, enforce command guardrails with named profiles, swap stable upstream modules for pre-built jars, and catch test slowdowns or thrashing edits early.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Running tests, suites, and groups

Problem: you want `:test` to stay fast by default while still supporting slow groups, extra TestNG/JUnit suites, strict failure checks, and parallel forks when needed.

Static analysis (`spotbugsMain`, `cpdCheck`) and JaCoCo coverage stay off during `:test` and activate only when requested (see [Running SpotBugs, copy-paste checks, and coverage](quality-and-coupling.md#running-spotbugs-copy-paste-checks-and-coverage)).

Key test properties in [gradle/reactor.properties](../gradle/reactor.properties) (all accept `-P<key>=<value>` overrides and module/task scoping from [Scoping properties to a module or test task](configuration-and-audits.md#scoping-properties-to-a-module-or-test-task)):

| Property | Default | What it controls |
|---|---|---|
| `reactor.test.timeout` | `5m` | Max duration for one module test task (`ms`, `s`, `m`, `h`) |
| `reactor.test.jvm-args` | blank | Extra JVM flags (`-Xms`/`-Xmx` override `reactor.test.max-heap`) |
| `reactor.test.max-parallel-forks` | blank (`1`) | Number of parallel test worker JVMs |
| `reactor.test.suite-pattern` | `*.xml` | Globs next to `reactor.test.suite` auto-registered as `testSuite<Name>` tasks for TestNG xml files |
| `reactor.test.suites.<name>` | unset | Declares a `testSuite<Name>` task from TestNG groups, JUnit 5 tags, or a TestNG xml path (per-module: `reactor.test.suites.<module>.<name>`) |
| `reactor.test.exclude-groups` | blank | TestNG groups or JUnit 5 `@Tag` values skipped by `:test` (merged with `<exclude>` in `testng.xml`) |
| `reactor.test.groups` | blank | TestNG groups or JUnit 5 tags run by `:test` (CLI shorthand: `-PtestGroups=g1,g2`) |
| `reactor.test.reports` | `true` | Generates HTML test reports (`false` writes JUnit xml only) |
| `reactor.test.strict` | `true` | Fails test tasks if any test is disabled, ignored, or skipped |
| `reactor.test.require-executed` | `true` | Fails executed test tasks that run 0 tests (`NO-SOURCE` and `UP-TO-DATE` tasks are exempt) |

Examples:

```bash
./gradlew :app:test -Preactor.test.timeout=30s -Preactor.test.reports=false
./gradlew :app:allTests
./gradlew :app:allTests --tests SlowIntegrationTest
./gradlew :app:testSuiteIntegration
./gradlew :app:test -PtestGroups=slow,smoke --tests SlowIntegrationTest
./gradlew :app:allTests -Preactor.test.max-parallel-forks=4
```

What happens:
- `:test` runs default tests excluding any groups in `reactor.test.exclude-groups`, failing on any skipped test or zero-test run.
- `:allTests` runs every group and tag in the module (inheriting `parallel` and `thread-count` from `testng.xml` on TestNG).
- `testSuite<Name>` runs a specific xml suite or group/tag set and writes results to `build/test-results/<task>`.
- `reactor.test.max-parallel-forks` splits test classes across worker JVMs for JUnit 5 tasks and TestNG class-discovery tasks (`allTests`, `-PtestGroups`, group-based `testSuite*`). TestNG xml-suite tasks run in one JVM using `<suite parallel="..." thread-count="...">`.

> NOTE: each fork launches its own JVM with the configured heap and TestNG thread count.

## Named build profiles

Problem: you want repeatable shortcuts like `quickcheck` (fast compile + filtered test under a tight timeout) and `deployall` (full clean build), plus optional guardrails that block slow tasks during tight edit loops.

Properties and config file:
- `reactor.profiles.file=gradle/profiles.properties` (automatically overlays gitignored `gradle/profiles.local.properties` and any `profiles.local.properties` inside `reactor.extensions.dir`)
- `reactor.profile=<name>` enforces a profile on every command
- `reactor.profile.lock=true` blocks CLI overrides and unprofiled commands

Default [gradle/profiles.properties](../gradle/profiles.properties):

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

### Profile fields

| Field | Example | What it does |
|---|---|---|
| `<name>.run` | `compile` or `clean compile test javadoc` | Tasks run by the shorthand task (`compile` expands to `compileJava` + `compileTestJava`; `clean` runs first) |
| `<name>.choose` | `test --tests *, test` | Required choice (`test --tests *` allows filtered `--tests`, `test` allows all tests, other entries use `--choose=<entry>`) |
| `<name>.reject` | `javadoc, spotbugs*, --rerun-tasks, --no-daemon, --rerun` | Task globs or CLI flags that fail the build when present |
| `<name>.require` | `--offline, --no-build-cache, compileJava` | CLI flags or task globs that fail the build when missing |
| `<name>.timeout` | `15s` or `30m` | Whole-command wall-clock limit; clamps test timeouts to remaining time and fails with `PROFILE_TIMEOUT_EXCEEDED` and `TOP_TASKS` |
| `<name>.lock` | `true` or `false` | Blocks `-P`/`-D` overrides to profile keys, timeouts, gates, custom-task rules, and bare `./gradlew` (`PROFILE_LOCKED`) |
| `<name>.reactor.<key>` | `quickcheck.reactor.test.reports=false` | Profile default for any `reactor.*` key (CLI wins unless locked) |
| `<name>.<module>.<field>` | `default.heavy.reject=+cleanTest, javadoc` | Per-module override for any field above (`=` replaces, `+` appends, `none` clears) |

Examples:

```bash
# Run a profile shorthand task
./gradlew :text:quickcheck --tests ParserTest,ScannerTest
./gradlew :text:quickcheck --tests Parser*
./gradlew deployall

# Enforce a profile in guard mode on normal tasks
./gradlew -Preactor.profile=quickcheck :text:test --tests ParserTest
./gradlew -Preactor.profile=quickcheck :text:javadoc   # fails: blocked by quickcheck.reject

# Lock a profile onto a view or worktree clone
./gradlew createView --module=text --profile=quickcheck --lock-profile
./gradlew viewClone --source-view=text --slug=fix-parser --profile=quickcheck --lock-profile
```

Per-module profile overrides in `gradle/profiles.properties`:

```properties
default.heavy.reject=+cleanTest, javadoc, --no-build-cache
default.heavy.timeout=2m
quickcheck.heavy.timeout=none
quickcheck.heavy.reactor.test.max-parallel-forks=2
```

What happens:
- Shorthand tasks (`:text:quickcheck`, `deployall`) expand `<name>.run`, enforce `reject`/`require`/`timeout`, and stop early if the time budget runs out.
- Declaring a `default` profile guards unprofiled commands while letting explicit profile tasks take precedence.
- `viewClone` inherits `reactor.profile` and `reactor.profile.lock` from its source view unless overridden with `--profile=<name>` or `--no-lock-profile`. Locked profiles still allow intellij gradle sync (`-Didea.sync.active=true` with no build/test tasks) and intellij test or `main()` launches.

### Reusing profile rules across layers

Problem: multiple profiles share the same long `reject` list, or a local profile file needs to add one item without repeating the entire tracked rule.

Syntax: reference any profile key or `reactor.*` key with `$(key)` (fallback defaults use `$(key:-default)`; escape a literal `$(` as `$$(`). Prefix an entry with `!` (for example `!--exclude-task`) to drop an inherited item from a comma-separated list. Referencing the same key in `profiles.local.properties` extends the value from `profiles.properties` (see [Reusing and extending properties](configuration-and-audits.md#reusing-and-extending-properties)).

Example (`gradle/profiles.local.properties`):

```properties
default.reject=$(default.reject), check
quickcheck.reject=$(default.reject), other
cleanup.run=compile
cleanup.reject=$(quickcheck.reject), another
cleanup.reactor.test.timeout=$(reactor.test.timeout)
```

What happens: `default.reject` appends `check` onto the tracked list from `profiles.properties`, `quickcheck.reject` builds on `default.reject`, and `cleanup.reject` chains onto `quickcheck.reject` while pulling `reactor.test.timeout` from your reactor properties. Unknown references and cycles fail fast, and locked profiles also reject CLI `-P`/`-D` overrides to any key they reference transitively.

## Substituting pre-built jars for upstream modules

Problem: you are editing one leaf module (`:text`) and don't want gradle to recompile stable upstream modules (`:base`, `:util`) on every run.

Properties and tasks:
- `reactor.deps.binary`: which upstream modules to load from pre-built jars instead of source
- `reactor.deps.binary.allow-worktree-versions` (default `false`): set `true` to allow timestamped worktree jar versions in unpinned lookups
- `./gradlew :<module>:publishDepsToMavenLocal`: builds and installs all upstream project dependencies into `mavenLocal()` (including test jars when `buildTestJar` is enabled)

| Value | What gets substituted |
|---|---|
| `-Preactor.deps.binary=base,util` | Latest pre-built jars for `:base` and `:util` |
| `-Preactor.deps.binary=base:1.0.210` | `:base` pinned to version `1.0.210` |
| `-Preactor.deps.binary=*` | Every upstream module; your target module stays compiled from source |
| `-Preactor.deps.binary=*,!base` | Every upstream module except `:base` |

Example:

```bash
./gradlew :text:publishDepsToMavenLocal
./gradlew :text:test -Preactor.deps.binary=*
./gradlew :text:test -Preactor.deps.binary=*,!base
```

What happens:
- Gradle checks `mavenLocal()` first (requiring both `.jar` and `.pom`), then sibling `build/libs/` folders (and the main workspace's `build/libs/` when inside a view or clone). Missing jars fail fast with the exact command to build them.
- Startup logs show every substituted module:
  ```text
  [binary-dep] :base -> base:1.0.210 (mavenLocal)
  [binary-dep] :util -> util:1.0.45 (mavenLocal)
  ```
- Confirm source vs. jar resolution at any time with `dependencyInsight`:
  ```bash
  ./gradlew :text:dependencyInsight --configuration testRuntimeClasspath --dependency mid -Preactor.deps.binary=*
  ```
  ```text
  com.example:mid:1.0.210 (selected by rule)
  project ':mid' -> com.example:mid:1.0.210
  \--- testRuntimeClasspath
  ```
- Safety guard: remote `publish` and `prepareRelease` refuse to run while `reactor.deps.binary` is set.

> NOTE: when a jar comes from a local `build/libs/` fallback instead of `mavenLocal()`, `dependencyInsight` won't list maven coordinates; check the `[binary-dep]` startup line instead.

## Guarding against slow test regressions

Problem: you want `:allTests` to catch accidental slowdowns before they pile up, without breaking fast suites over tiny jitter.

Properties in [gradle/reactor.properties](../gradle/reactor.properties) (disabled by default; locked profiles block CLI overrides with `PROFILE_LOCKED`):

| Property | Default | What it controls |
|---|---|---|
| `reactor.test.timing.enabled` | `false` | Turns on the `:allTests` wall-clock regression check |
| `reactor.test.timing.dir` | blank (`<module>/build/test-timing`) | Folder for per-module `<module>.properties` baselines (a non-blank path resolves relative to `parent`, so views share one folder) |
| `reactor.test.timing.max-increase-percent` | `50` | Max allowed slowdown percentage over baseline (`>= 0`) |
| `reactor.test.timing.min-grace` | `5s` | Minimum extra window for fast suites (`none` disables grace; for example `5s`, `500ms`) |

Example:

```properties
reactor.test.timing.enabled=true
reactor.test.timing.max-increase-percent=50
reactor.test.timing.min-grace=5s
```

```bash
./gradlew :text:allTests
```

What happens:
- On an unfiltered passing `:allTests` run, gradle compares wall-clock duration against `max(ceil(baseline * (1 + maxIncreasePercent / 100)), baseline + minGrace)`.
- If the run exceeds that limit, the task fails with `ALL_TESTS_TIMING_REGRESSION`.
- Baselines update automatically on the first run, whenever a run is faster than the stored baseline, or when a slower run stays within the limit on a clean git tree at a new module commit (`allTests.git.head` changed). Runs at the same `HEAD` or on dirty trees keep the existing baseline so upstream or uncommitted slowdowns never ratchet the threshold upward.
- Filtered runs (`--tests` other than `*`), up-to-date runs, and failing suites are ignored.

## Requiring a hypothesis before dirty-tree tests

Problem: when debugging hard test failures, blind edit-and-rerun loops waste time and repeat broken patches. You want builds to require a short written hypothesis before testing uncommitted changes and stop automatically after repeated failures.

Properties in [gradle/reactor.properties](../gradle/reactor.properties) (disabled by default; locked profiles block CLI overrides with `PROFILE_LOCKED`):

| Property | Default | What it controls |
|---|---|---|
| `reactor.attempt-log.enabled` | `false` | Requires `logAttempt` before running tests on dirty git trees and turns on the failure breaker |
| `reactor.attempt-log.dir` | blank (`<module>/build/attempt-log`) | Folder for append-only `<module>.jsonl` logs (a non-blank path resolves relative to `parent`, so views share one folder) |
| `reactor.attempt-log.max-failures` | `3` | Consecutive failures allowed before stopping (minimum `2`) |

Example:

```bash
./gradlew :text:logAttempt \
  --hypothesis="Null guard missing when header row is empty" \
  --change="Check header length before indexing column map" \
  --risk="Empty CSV files now return 0 rows"
./gradlew :text:test
```

Option flags (`--hypothesis`, `--change`, `--risk`, `--reason`) also accept `-Phypothesis=...`, `-Pchange=...`, `-Prisk=...`, and `-Preason=...`.

What happens:
- Clean git trees run tests normally with no `logAttempt` required.
- On dirty trees, `logAttempt` checks that `--hypothesis` and `--change` are each at least `20` characters, hashes the live git diff (tracked edits plus untracked files, excluding `build/`, `.gradle/`, `.cleanup/`, and `.git/`), and rejects repeated text or an already-failed diff (`DUPLICATE_ATTEMPT_DIFF`).
- Running tests on a dirty tree without a matching log fails with `ATTEMPT_NOT_LOGGED`. Each test outcome is appended to `<dir>/<module>.jsonl`, and a passing run resets the active failure streak.
- When consecutive failures reach `reactor.attempt-log.max-failures` (or two failures in a row touch overlapping files/tests without reducing failures by at least `5%`), gradle stops with `ABORT_AND_ASK_USER` and prints the attempt table.
- Clear a tripped breaker without deleting history using `resetAttempts`:
  ```bash
  ./gradlew :text:resetAttempts --reason="Switched strategy after reviewing failing test output"
  ```

Next up: [Partial views and isolated git worktrees](views-and-worktrees.md#partial-views-and-isolated-git-worktrees).
