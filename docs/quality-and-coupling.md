# Quality, static analysis, dependencies, and coupling audits

Inspecting module and library dependencies, running SpotBugs, PMD CPD, and JaCoCo coverage, auditing JPMS coupling in the browser, and testing `parent/build-logic`.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Inspecting module and library dependencies

### Reactor-level module dependencies

List linked modules, verify project edges, or write a dependency-ordered JSON plan for `:app`:

```bash
cd parent
./gradlew projects
./gradlew reactorView
./gradlew reactorViewPlan -Preactor.plan.view=app -Preactor.plan.output=build/app-plan.json
```

```json
{
  "schema": 1,
  "view": "app",
  "targets": ["app"],
  "mode": "dependencies",
  "modules": ["app", "base", "text"],
  "edges": { "app": ["base", "text"], "text": ["base"], "base": [] },
  "order": ["base", "text", "app"],
  "cycles": [],
  "unversioned": [],
  "planHash": "sha256:..."
}
```

### External library dependencies

Inspect external dependency trees or trace version resolution on any module:

```bash
./gradlew :app:dependencies --configuration runtimeClasspath
./gradlew :app:dependencyInsight --dependency slf4j-api --configuration runtimeClasspath
```

## Part 2: Static analysis and coverage (SpotBugs, CPD, JaCoCo)

[static-analysis-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/static-analysis-conventions.gradle.kts) and [testing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/testing-conventions.gradle.kts) make SpotBugs, CPD, and JaCoCo **opt-in**: JaCoCo instrumentation activates only when a `jacoco*` task is requested alongside `test`.

### Running SpotBugs

```bash
./gradlew :text:spotbugsMain   # single module -> ../text/build/reports/spotbugs/main.html (.xml)
./gradlew spotbugsMain         # entire reactor
```

### Running copy/paste detection (PMD CPD)

Detect duplicated java blocks in `src/main` (default `reactor.cpd.min-tokens=15`; output in `../text/build/reports/cpd/cpdCheck.txt` and `.xml`):

```bash
./gradlew :text:cpdCheck
./gradlew :text:cpdCheck -Preactor.cpd.min-tokens=25
```

### Running JaCoCo code coverage (per-module and aggregated)

Single module (`../text/build/reports/jacoco/test/html/index.html`) or aggregated across the reactor via `jacoco-report-aggregation` in [reactor-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts) (`parent/build/reports/jacoco/jacocoRootReport/html/index.html`):

```bash
./gradlew :text:test :text:jacocoTestReport
./gradlew test jacocoRootReport
```

## Part 3: Structural JPMS coupling audit and interactive browser viewer

[CouplingReportTask.kt](../build-logic/src/main/kotlin/org/jbax/CouplingReportTask.kt) scans every module under `reactor.modules.dir` for weak direct dependencies, redundant transitive `requires`, unused declared dependencies, and single-consumer types in foundational modules.

### Step 1: Generate the coupling report

```bash
./gradlew analyzeCoupling --max-weak-types=3 --max-consumers=1
```

Optional flags:

- `--max-weak-types=3` - flag direct dependencies referencing at most this many distinct types
- `--max-consumers=1` - flag types in base/core/common/util modules consumed by at most this many modules
- `--base-keywords=base,common,core,util` - comma-separated foundational module keywords for `ACTION 4`
- `--output=/path/to/dir` - output folder (default `parent/build/reports/coupling/`)

Generated files under `parent/build/reports/coupling/`:

- `coupling_summary.txt` - human-readable audit grouped into actions 1 through 4
- `action1_weak_dependencies.dot` - Graphviz DOT of weak direct dependencies
- `action2_redundant_transitives.dot` - Graphviz DOT of redundant `requires`
- `action3_unused_dependencies.dot` - Graphviz DOT of unused declared dependencies
- `action4_module_exclusivity.dot` - Graphviz DOT of single-consumer types in base modules
- `module_hierarchy.dot` - Graphviz DOT of the full tiered dependency architecture
- `coupling_data.js` & `coupling_viewer.html` - interactive web UI

### Step 2: Reading `coupling_summary.txt`

```text
Total Discovered Modules:    6
Ignored/Resolved Pairs:      0

--- [ACTION 1: WEAK DIRECT DEPENDENCIES (<= 3 TYPES, EXPLICIT REQUIRES ONLY)] ---
[1 TYPE USAGE(S)] com.example.app -> com.example.base
    - com.example.base.Strings
  Used in 1 file(s): in com.example.app.Main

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

Start the JDK `HttpServer` via [CouplingUiTask](../build-logic/src/main/kotlin/org/jbax/CouplingReportTask.kt) (default port `reactor.coupling.ui.port=8080` in [gradle/reactor.properties](../gradle/reactor.properties); `0` picks a free port; override with `--port` or `-Preactor.coupling.ui.port`):

```bash
./gradlew couplingUi --port=8080
```

Open `http://127.0.0.1:8080/coupling_viewer.html`. Select `1. WEAK`, `2. TRANS`, `3. UNUSED`, or `4. EXCL` to inspect edges and source files, adjust `WEAK <=`, `CONS <=`, or `BASE KEYS` and click `Run` to re-run live, or click `Mark as Resolved` to persist an intentional edge in `ignored_entries.txt`:

![Coupling Viewer showing Action 1 Weak Dependencies with app -> base selected](assets/coupling-viewer-weak.png)

Select `5. TREE` (`module_hierarchy.dot`) and click any module to highlight its direct dependencies and transitive subtree:

![Coupling Viewer showing the Module Hierarchy Graph with app selected](assets/coupling-viewer-hierarchy.png)

## Part 4: Testing `parent` itself (`build-logic`)

`parent/build-logic` is verified by an offline JUnit 5, gradle TestKit, and WireMock suite:

```bash
cd parent
./gradlew :build-logic:test
```

Coverage spans java/testing/versioning/publishing/shading conventions, `initializeModule`, `publicExport`, views and git worktrees (`createView`, `viewClone`, `viewSync`, `viewMerge`, `viewFromTag`), release manifests and backports, `analyzeCoupling`, `render-docs`, and ASCII/`reactor.common.properties` hygiene.

When editing `parent/build-logic` with an IDE open, verify changes in an isolated copy or worktree with `./gradlew :build-logic:test` before syncing back so transient Kotlin compile errors keep IDE gradle sync green.

Next up: [Writing live documentation with render-docs](writing-documentation.md#writing-live-documentation-with-render-docs).
