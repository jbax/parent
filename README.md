# Gradle reactor parent

Zero-boilerplate multi-module Java build reactor and Git worktree view manager built on gradle convention plugins.

- 5-to-15-line declarative module builds with auto-discovery, Java/Kotlin/Groovy toolchains, JUnit/TestNG, zero-config `src/jmh`, OSGi manifests, maven central signing, and 1-line auto-populated BOMs -- zero `allprojects`/`subprojects` scripts or 200-line maven poms
- Instant partial views for 20-100+ module repos that open and test 2-4 modules in under 400 ms configuration time instead of loading the entire codebase
- Isolated Git worktree view clones for parallel feature branches and automated coding workflows, including standalone [bin/view-clone](bin/view-clone) usable today on any Git repository (maven, gradle, rust, go, python, or plain docs) with zero build changes

![Repositories beside parent become one reactor then focused views parallel clones and one atomic merge](docs/assets/overview-part1.gif)

## Before and after

Typical multi-module gradle builds scatter manual `include(...)` lists, imperative `allprojects`/`subprojects` loops, `afterEvaluate` hooks, and 80-line manual BOMs across the repository:

```groovy
// Before: settings.gradle (34 LOC) + build.gradle (146 LOC) + publishing.gradle (108 LOC)
include("acme-core", "acme-annotations", "acme-spring6", "acme-bom") // ...25 more
allprojects { apply plugin: "jacoco"; group = "io.acme" }
configure(subprojects.findAll { !it.name.endsWith("-bom") }) {
    apply plugin: "java-library"; apply plugin: "maven-publish"; apply from: "publishing.gradle"
    afterEvaluate { jar { manifest.attributes("Automatic-Module-Name": moduleName) } }
}

// Before: acme-bom/build.gradle (80 LOC) -- manual list of every published sibling module
dependencies { constraints { api project(":acme-core"); /* ...23 more */ } }
```

With `parent`, root settings live declaratively in [gradle/reactor.properties](gradle/reactor.properties), the BOM is one line, and each module lists only its dependencies:

```properties
# After: parent/gradle/reactor.properties (zero custom root build scripts)
reactor.name=acme
reactor.group=io.acme
reactor.base.package=io.acme
reactor.modules.dir=../acme
reactor.target.jdk=21
reactor.test.framework=junit
reactor.java.automatic-module-name=auto
reactor.osgi.enabled=true
reactor.bom.auto-include=true
```

```kotlin
// After: acme-bom/build.gradle.kts (1 LOC -- auto-populates every published sibling module)
plugins { id("org.jbax.bom-conventions") }
```

```kotlin
// After: acme-spring6/build.gradle.kts (15 LOC -- was 38 LOC)
plugins { id("org.jbax.publishing-conventions") }

dependencies {
	apiModules("annotations", "consumer", "framework-common")
	optionalModules("metrics", "reactor", "rxjava2", "rxjava3")
	optionalImplementation(libs.aspectj.rt, libs.reactor.core, libs.spring6.context)
	testFixturesModules("micrometer")
	testImplementation(libs.spring.boot3.test)
}
```

> Verified on [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) at [87b88b1b](https://github.com/resilience4j/resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) (29 modules: 27 published jars, 1 BOM, 1 internal test helper). See the migrated fork at [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) ([92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad), [compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) and the full walkthrough in [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent):
> - Build scripts shrank from `855 -> 323 LOC (-62.2%)`, cutting imperative blocks from `37 -> 0` and `resilience4j-bom` from `80 -> 1 LOC`
> - Full test suite dropped from `4m 46s -> 48s` (`2,611/2,611` tests passing, `+74` micronaut tests fixed), and `5/5` JMH modules (`29` benchmarks) compiled with zero third-party JMH plugin
> - Partial view (`circuitbreaker` + `retry`) configured `4/29` modules in `387 ms` and ran all `386` tests in `9.95s`

## Three adoption paths

Pick the entry point that fits your repository today:

1. Standalone parallel Git worktrees (zero build migration)
   - Run [bin/view-clone](bin/view-clone) (POSIX `sh`) or [bin/view-clone.cmd](bin/view-clone.cmd) (Windows) inside any Git repository, nested subdirectory, or multi-repo folder to spin up isolated worktree sessions, verify them, and merge atomically without touching your existing build tool
   - See [Part 5: Standalone Git worktree sessions](docs/views-and-worktrees.md#part-5-standalone-git-worktree-sessions)
2. Simplifying an existing multi-module gradle or maven repo
   - Place `parent/` beside your repo (or at repo root), set `reactor.modules.dir` and `reactor.group` in [gradle/reactor.properties](gradle/reactor.properties), keep your existing `gradle/libs.versions.toml` in place, and convert modules wave by wave to `org.jbax.publishing-conventions` and `org.jbax.bom-conventions`
   - See [Migrating existing gradle, maven, and monorepo projects](docs/migration.md#migrating-existing-gradle-maven-and-monorepo-projects)
3. Multi-repo library ecosystems
   - Keep each library in its own independent Git repository beside `parent/`, build them together live with `apiModules(...)` or `project(":core")`, slice large workspaces into focused IDE views, and inspect cross-module edges with `analyzeCoupling` and `couplingUi`
   - See [Configuration, module DSL, and workspace audits](docs/configuration-and-audits.md#configuration-module-dsl-and-workspace-audits)

## 60-second quickstart

Build, test, audit module coupling, and inspect published maven artifacts from `parent/`:

```bash
cd parent
./gradlew projects
./gradlew checkReactorHealth
./gradlew test
./gradlew analyzeCoupling
./gradlew couplingUi
./gradlew publishToMavenLocal
```

Slice a large reactor into a focused partial view and an isolated Git worktree clone (works for both multi-repo workspaces and single-repo monorepos):

```bash
./gradlew createView --module=circuitbreaker,retry --view-name=cb-retry
./gradlew viewClone --source-view=cb-retry --slug=cb-fix
./gradlew viewVerify --view=cb-fix
./gradlew viewMerge --view=cb-fix --verify
```

Or use standalone `bin/view-clone` directly in any Git repo without gradle build migration:

```bash
export GIT_VIEW_ROOT="$HOME/git-views"
view-clone clone --session wave-1 --count 3
view-clone status
view-clone verify
view-clone merge --verify
view-clone destroy --session wave-1 --force
```

## Guides and reference docs

Deep configuration tables, migration steps, and walkthroughs live in the dedicated guides:

| Guide | What it covers |
|---|---|
| [Migrating existing gradle, maven, and monorepo projects](docs/migration.md#migrating-existing-gradle-maven-and-monorepo-projects) | Starting from scratch with `initializeModule`, wave-by-wave gradle and maven migration, monorepo setups, and nested multi-project composite builds |
| [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent) | Before/after migration scorecard, code snippets, and reproduction commands for [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) ([87b88b1b](https://github.com/jbax/case-study-resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) to [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad), [compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) |
| [Focused mini-reactor views and isolated git worktree clones](docs/views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones) | Filtering with `-Preactor.view`, shared IDE views, multi-repo and monorepo `viewClone` workflows, atomic `viewMerge`, structural refactors, and standalone `bin/view-clone` |
| [Configuration, module DSL, and workspace audits](docs/configuration-and-audits.md#configuration-module-dsl-and-workspace-audits) | Layered `reactor.properties` keys (OSGi, JMH, auto-BOM, shared dependencies, multi-developer poms), `ReactorDsl` helpers (`apiModules`, `optionalImplementation`, `bomPlatform`), `checkReactorHealth`, `auditBuildSystem`, memory tuning, and upgrading gradle |
| [Fast builds, named profiles, and binary dependencies](docs/fast-builds-and-profiles.md#fast-builds-named-profiles-and-binary-dependencies) | Opt-in JaCoCo/SpotBugs/CPD, universal `-P`/`-D` overrides, named profiles (`quickcheck`, `deployall`) with timeouts, and binary jar substitution (`reactor.deps.binary`) |
| [Versioning, releases, backports, and publishing](docs/releases-and-backports.md#versioning-releases-backports-and-publishing) | Open-source vs. private versioning, `prepareRelease`, tag-based `viewFromTag` rebuilds, `-PtargetJdk` backports, PGP signing, and private test repos |
| [Shading and non-modular dependencies](docs/shading-and-jpms.md#shading-and-non-modular-dependencies) | Embedding and relocating non-JPMS jars with `shadeEmbed`, runnable bundles with `shadeBundle`, and `postShadeJar` |
| [Quality, static analysis, dependencies, and coupling audits](docs/quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits) | Dependency reports, SpotBugs, PMD CPD, JaCoCo coverage, `analyzeCoupling` / `couplingUi`, and running `parent` self-tests |
| [Writing live documentation with render-docs](docs/writing-documentation.md#writing-live-documentation-with-render-docs) | Verified `@@LINK`, `@@SECTION_LINK`, `@@INCLUDE_*`, `@@PROPERTY`, and `@@EMBED` templates with drift detection |

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Fast profiles and binary jar substitution via `quickcheck`:

![Upstream modules swap for pre-built jars and a quickcheck run returns in under a second](docs/assets/overview-part2.gif)

Backport release workflow in an isolated worktree clone:

![Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone](docs/assets/backport-release.gif)

</details>

This page was generated from [docs/templates/README.md](docs/templates/README.md) using `./gradlew :render-docs`.
