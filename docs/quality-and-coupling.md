# Quality, static analysis, dependencies, and coupling audits

This guide shows how to inspect module dependencies, run SpotBugs, PMD copy/paste detection (CPD), and JaCoCo coverage, audit JPMS module coupling in your browser, and test the `parent` build logic itself.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Inspecting module and library dependencies

### Reactor-level module dependencies

To list every module currently linked into the reactor (or active view) and verify that no `project(":...")` dependency is missing:

```bash
cd parent
./gradlew projects
./gradlew reactorView
```

To save the full list of dependencies, how they connect, any cycles, and the dependency-first build order for a single module (`:app`) as JSON:

```bash
./gradlew reactorViewPlan -Preactor.plan.view=app -Preactor.plan.output=build/app-plan.json
cat build/app-plan.json
```

```json
{
  "schema": 1,
  "view": "app",
  "targets": ["app"],
  "mode": "dependencies",
  "modules": ["app", "base", "csv", "http", "io", "text"],
  "edges": {
    "app": ["base", "csv", "http", "io"],
    "base": [],
    "csv": ["base", "http", "io", "text"],
    "http": ["base", "io", "text"],
    "io": ["base"],
    "text": ["base"]
  },
  "order": ["base", "io", "text", "http", "csv", "app"],
  "cycles": [],
  "unversioned": [],
  "planHash": "sha256:..."
}
```

### External library dependencies

For detailed maven/library dependency trees or version conflict investigation on any module:

```bash
# Full compile and runtime dependency tree for :app
./gradlew :app:dependencies --configuration runtimeClasspath

# Trace why a specific library version was selected
./gradlew :app:dependencyInsight --dependency slf4j-api --configuration runtimeClasspath
```

## Part 2: Static analysis and coverage (SpotBugs, CPD, JaCoCo)

[static-analysis-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/static-analysis-conventions.gradle.kts) and [testing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/testing-conventions.gradle.kts) keep normal compile/test loops fast by making spotbugs, CPD, and jacoco coverage **opt-in**: none of them run during a normal `:test` invocation. JaCoCo bytecode instrumentation is disabled by default on `:test` and turns on automatically only when a `jacoco*` task is requested (for example `:text:test :text:jacocoTestReport` or `test jacocoRootReport`).

### Running SpotBugs

Analyze main or test bytecode for bug patterns in one module or across the whole reactor:

```bash
# Single module
./gradlew :text:spotbugsMain

# Entire reactor
./gradlew spotbugsMain
```

Open the generated HTML report at `../text/build/reports/spotbugs/main.html` (xml is written alongside it at `main.xml` for CI tools).

### Running copy/paste detection (PMD CPD)

Detect duplicated java code blocks in `src/main`:

```bash
# Uses reactor.cpd.min-tokens from gradle/reactor.properties (default 15 tokens)
./gradlew :text:cpdCheck

# Tighten or loosen the duplicate threshold for one run
./gradlew :text:cpdCheck -Preactor.cpd.min-tokens=25
```

Inspect `../text/build/reports/cpd/cpdCheck.txt` (and `cpdCheck.xml`).

### Running JaCoCo code coverage (per-module and aggregated)

Because jacoco instrumentation stays off during normal test runs, request a `jacoco*` task alongside `test` whenever you want coverage reports.

Generate coverage for a single module:

```bash
./gradlew :text:test :text:jacocoTestReport
# Open ../text/build/reports/jacoco/test/html/index.html
```

Generate one unified coverage report aggregating every module in the reactor (or active view) using `jacoco-report-aggregation` wired in [reactor-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts):

```bash
./gradlew test jacocoRootReport
# Open parent/build/reports/jacoco/jacocoRootReport/html/index.html
```

## Part 3: Structural JPMS coupling audit and interactive browser viewer

In a large multi-module codebase, `module-info.java` and `build.gradle.kts` gradually accumulate accidental coupling: a module pulls in an entire dependency just to use one helper class, repeats a `requires` that is already `requires transitive` upstream, keeps a dead dependency after a refactor, or dumps single-consumer utilities into `base`.

[CouplingReportTask.kt](../build-logic/src/main/kotlin/org/jbax/CouplingReportTask.kt) scans every JPMS module under `reactor.modules.dir` in pure Kotlin/JVM and produces a complete structural audit.

### Step 1: Generate the coupling report

Run `analyzeCoupling` from `parent/`:

```bash
./gradlew analyzeCoupling --max-weak-types=3 --max-consumers=1
```

Optional CLI flags:

- `--max-weak-types=3` - flag any direct dependency where the consumer references at most this many distinct types
- `--max-consumers=1` - flag any type in a base/core/common/util module consumed by at most this many other modules
- `--base-keywords=base,common,core,util` - comma-separated keywords identifying foundational modules for `ACTION 4`
- `--output=/path/to/dir` - custom output folder (defaults to `parent/build/reports/coupling/`)

This generates seven files under `parent/build/reports/coupling/`:

- `coupling_summary.txt` - human-readable audit grouped into actions 1 through 4
- `action1_weak_dependencies.dot` - Graphviz DOT of weak direct dependencies
- `action2_redundant_transitives.dot` - Graphviz DOT of redundant `requires`
- `action3_unused_dependencies.dot` - Graphviz DOT of unused declared dependencies
- `action4_module_exclusivity.dot` - Graphviz DOT of single-consumer types inside base modules
- `module_hierarchy.dot` - Graphviz DOT of the full tiered dependency architecture
- `coupling_data.js` & `coupling_viewer.html` - self-contained interactive web UI

### Step 2: Reading `coupling_summary.txt`

On a 6-module sample workspace (`base`, `io`, `text`, `csv`, `http`, `app`), `coupling_summary.txt` pinpoints exact refactors across all four categories:

```text
================================================================================
 MODULAR TRIMMING & WEAK-EDGE AUDIT REPORT
================================================================================
Total Discovered Modules:    6
Ignored/Resolved Pairs:      0

--- [ACTION 1: WEAK DIRECT DEPENDENCIES (<= 3 TYPES, EXPLICIT REQUIRES ONLY)] ---
[1 TYPE USAGE(S)] com.example.app -> com.example.base
    - com.example.base.Strings
  Used in 1 file(s):
      in com.example.app.Main

--- [ACTION 2: REDUNDANT 'requires' IN module-info.java (ALREADY TRANSITIVE)] ---
Module 'com.example.app':
    - DROP: requires com.example.base; (Supplied by: com.example.io)

--- [ACTION 3: UNUSED DECLARED DEPENDENCIES (ZERO COMPILE-TIME USAGE)] ---
Module 'com.example.csv':
    - REMOVE: com.example.http [gradle: implementation]

--- [ACTION 4: 'BASE' MODULE EXCLUSIVITY (CONSUMED BY <= 1 MODULE(S))] ---
Base Module: com.example.base -> Consumer(s): com.example.csv
    - Migrate out: com.example.base.CsvEscaper
```

### Step 3: Launch the interactive browser viewer (`couplingUi`)

Start the built-in loopback HTTP server (pure JDK `HttpServer` via [CouplingUiTask.kt](../build-logic/src/main/kotlin/org/jbax/CouplingUiTask.kt) - zero python or node required). The default port comes from `reactor.coupling.ui.port` in [gradle/reactor.properties](../gradle/reactor.properties) (`8080`, or `0` to pick any free port) and can be overridden with `--port` or `-Preactor.coupling.ui.port=...`:

```bash
./gradlew couplingUi --port=8080
```

```text
Coupling viewer: http://127.0.0.1:8080/coupling_viewer.html
Press Ctrl-C to stop.
```

Open `http://127.0.0.1:8080/coupling_viewer.html` in your browser.

#### Inspecting weak dependencies, redundant transitives, unused deps, and base exclusivity

Select tabs `1. WEAK`, `2. TRANS`, `3. UNUSED`, or `4. EXCL` on the left sidebar and click any edge to inspect the exact referenced types, the exact source files using them, and the isolated summary record at the bottom. You can adjust `WEAK <=`, `CONS <=`, or `BASE KEYS` in the top-left bar and click `Run` to re-execute `analyzeCoupling` live, or click `Mark as Resolved` to record an intentional edge in `ignored_entries.txt` so future audits stay noise-free:

![Coupling Viewer showing Action 1 Weak Dependencies with app -> base selected](resources/coupling-viewer-weak.png)

#### Exploring the module dependency hierarchy (`5. TREE`)

Switch to the `5. TREE` tab (`module_hierarchy.dot`) and select any module to highlight its tiered dependency tree, direct dependencies, and full transitive subtree:

![Coupling Viewer showing the Module Hierarchy Graph with app selected](resources/coupling-viewer-hierarchy.png)

## Part 4: Testing `parent` itself (`build-logic`)

Everything in `parent/build-logic` is verified by a fast, 100% offline JUnit 5 + gradle TestKit + WireMock test suite (zero docker, zero external accounts).

### Running the full `build-logic` test suite

```bash
cd parent
./gradlew :build-logic:test
```

This runs unit and TestKit integration tests covering:

- java, testing (`testng`, `junit`, `none`), versioning, publishing, and shading conventions
- module scaffolding (`initializeModule`) and filtered public exports (`publicExport`)
- mini-reactor views, git worktree clones, sync, merge, conflict diffing, rename, destroy, and detached tag views (`viewFromTag`)
- release manifest validation, backport coordinate rewriting, WireMock repository publishing, and external secrets loading
- structural coupling report parity (`analyzeCoupling`) and live documentation rendering (`render-docs`)
- build hygiene (pure-ASCII enforcement and `reactor.common.properties` layering)

### Safe workflow when modifying `build-logic`

If you have the workspace open in an IDE while developing new plugins or tasks inside `parent/build-logic`, test your changes in an isolated copy of `parent/` (or a worktree) first, run `./gradlew :build-logic:test` until green, and then sync verified edits back. That way a transient Kotlin compile error in `build-logic` never interrupts an IDE background gradle sync.

Next up: [Writing live documentation with render-docs](writing-documentation.md#writing-live-documentation-with-render-docs).
