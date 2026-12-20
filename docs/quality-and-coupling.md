# Dependencies, static analysis, and coupling audits

Inspect module and third-party dependency graphs, run opt-in SpotBugs, copy-paste detection, and JaCoCo coverage, audit unnecessary coupling between modules in a browser viewer, and test `parent` itself.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Inspecting module and library dependencies

Problem: you want to see which modules depend on each other, verify no links are missing, or trace why a third-party jar version was chosen.

Tasks:
- `./gradlew projects` and `./gradlew reactorView`
- `./gradlew reactorViewPlan -Preactor.plan.view=<mod> -Preactor.plan.output=<path>`
- `./gradlew :<mod>:dependencies` and `./gradlew :<mod>:dependencyInsight`

Examples:

```bash
cd parent
./gradlew projects
./gradlew reactorView
./gradlew reactorViewPlan -Preactor.plan.view=app -Preactor.plan.output=build/app-plan.json
./gradlew :app:dependencies --configuration runtimeClasspath
./gradlew :app:dependencyInsight --dependency slf4j-api --configuration runtimeClasspath
```

What happens: `reactorViewPlan` writes a dependency-ordered JSON plan showing targets, edges, build order, cycles, unversioned folders, and a SHA-256 `planHash`:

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

## Running SpotBugs, copy-paste checks, and coverage

Problem: you want bug scanning, duplicate-code detection, and code coverage available on demand without slowing down everyday `:test` runs.

Tasks and properties (in [gradle/reactor/quality.properties](../gradle/reactor/quality.properties), all overridable per module via `<key>.<module>`):
- `spotbugsMain`: scans compiled classes for common bug patterns (`reactor.spotbugs.enabled`, `reactor.spotbugs.excludes`); `spotbugsJmh` is always skipped
- `cpdCheck`: finds duplicated java blocks in hand-written `src/main` sources (`reactor.cpd.enabled`, `reactor.cpd.min-tokens`, `reactor.cpd.ignore-literals`, `reactor.cpd.excludes`)
- `jacocoTestReport` / `jacocoRootReport`: activates JaCoCo coverage only when requested alongside `test` (`reactor.jacoco.enabled`, `reactor.jacoco.excludes`)

Examples:

```bash
./gradlew :text:spotbugsMain
./gradlew spotbugsMain

./gradlew :text:cpdCheck
./gradlew :text:cpdCheck -Preactor.cpd.min-tokens=25

./gradlew :text:test :text:jacocoTestReport
./gradlew test jacocoRootReport
```

Example module-specific overrides in `gradle/reactor/quality.properties` (or `reactor.local.properties`):

```properties
reactor.cpd.min-tokens.benchmark=60
reactor.cpd.ignore-literals.benchmark=false
reactor.cpd.excludes.benchmark=**/internal/jmh/*Template.java,**/internal/jmh/*Product.java
reactor.jacoco.enabled.benchmark=false
```

What happens:
- JMH (`src/jmh`, `jmh_generated`, `*_jmhType*`, `org.openjdk.jmh.*`) and `build/generated/**` sources and classes are excluded automatically from SpotBugs, CPD, and JaCoCo
- Setting `reactor.jacoco.enabled.<mod>=false` turns off the JaCoCo agent, skips `:<mod>:jacocoTestReport`, and omits the module from `jacocoRootReport`
- SpotBugs writes HTML and xml reports to `../<mod>/build/reports/spotbugs/main.html` (`.xml`)
- CPD writes reports to `../<mod>/build/reports/cpd/cpdCheck.txt` (`.xml`)
- JaCoCo writes per-module HTML reports to `../<mod>/build/reports/jacoco/test/html/index.html` and workspace-wide aggregated coverage to `parent/build/reports/jacoco/jacocoRootReport/html/index.html`

## Auditing module coupling and viewing the graph

Problem: as a multi-module codebase grows, modules accumulate unused dependencies, redundant `requires` statements, weak edges used for only 1-2 classes, and helper classes parked in `base` that only one module actually uses.

Tasks and property:
- `analyzeCoupling`: scans all modules under `reactor.modules.dir` and writes reports under `parent/build/reports/coupling/` (override with `--output=<dir>`)
- `couplingUi`: serves an interactive browser viewer on `reactor.coupling.ui.port` (default `8080`, `0` picks a free port; override with `--port`)

### 1. Run the coupling audit

```bash
./gradlew analyzeCoupling --max-weak-types=3 --max-consumers=1
```

Optional flags:
- `--max-weak-types=3`: flag direct dependencies using at most this many distinct types
- `--max-consumers=1`: flag types in foundational modules used by at most this many modules
- `--base-keywords=base,common,core,util`: module name keywords treated as foundational for `ACTION 4`
- `--output=/path/to/dir`: custom report folder

What happens: writes `coupling_summary.txt`, five Graphviz `.dot` graphs (`action1_weak_dependencies.dot` through `action4_module_exclusivity.dot` and `module_hierarchy.dot`), plus `coupling_data.js` and `coupling_viewer.html`.

Sample `coupling_summary.txt`:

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

### 2. Explore the graph in your browser (`couplingUi`)

```bash
./gradlew couplingUi --port=8080
```

Open `http://127.0.0.1:8080/coupling_viewer.html`. Pick `1. WEAK`, `2. TRANS`, `3. UNUSED`, or `4. EXCL` to inspect edges and source files, change thresholds and click `Run` to re-scan live, or click `Mark as Resolved` to record an intentional edge in `ignored_entries.txt`:

![Coupling Viewer showing Action 1 Weak Dependencies with app -> base selected](assets/coupling-viewer-weak.png)

Pick `5. TREE` and click any module to highlight its direct dependencies and full transitive subtree:

![Coupling Viewer showing the Module Hierarchy Graph with app selected](assets/coupling-viewer-hierarchy.png)

## Testing parent itself

Problem: you modified `parent/build-logic` and want to verify every convention, view workflow, release guard, and documentation check offline before applying changes.

Run from `parent/`:

```bash
./gradlew :build-logic:test
```

What happens: runs the offline JUnit 5, gradle TestKit, and WireMock test suite covering conventions, `initializeModule`, `publicExport`, views and worktrees, release manifests and backports, `analyzeCoupling`, `render-docs`, and property hygiene.

> NOTE: if an IDE is open on your workspace while editing `parent/build-logic`, test changes in a separate copy or worktree first so temporary Kotlin compile errors don't break IDE gradle sync.

Next up: [Live documentation and API catalogs](writing-documentation.md#live-documentation-and-api-catalogs).
