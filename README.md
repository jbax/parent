# Gradle reactor parent

Declarative multi-module Java build reactor and git worktree view manager built on gradle convention plugins.

- 5-to-15-line module builds with auto-discovery, Java/Kotlin/Groovy toolchains, JUnit/TestNG, `src/jmh`, OSGi manifests, maven central signing, and 1-line auto-populated BOMs
- Partial views for 20-100+ module repos that configure and test 2-4 modules in under 400 ms
- Isolated git worktree view clones for parallel feature branches, including standalone [bin/view-clone](bin/view-clone) for any git repository (maven, gradle, rust, go, python, or docs)

![Repositories beside parent become one reactor then focused views parallel clones and one atomic merge](docs/assets/overview-part1.gif)

## Before and after

Traditional multi-module gradle builds scatter manual `include(...)` lists, imperative `allprojects`/`subprojects` loops, `afterEvaluate` hooks, and 80-line manual BOMs:

```groovy
// Before: settings.gradle (34 LOC) + build.gradle (146 LOC) + publishing.gradle (108 LOC)
include("acme-core", "acme-annotations", "acme-spring6", "acme-bom") // ...25 more
allprojects { apply plugin: "jacoco"; group = "io.acme" }
configure(subprojects.findAll { !it.name.endsWith("-bom") }) {
    apply plugin: "java-library"; apply plugin: "maven-publish"; apply from: "publishing.gradle"
    afterEvaluate { jar { manifest.attributes("Automatic-Module-Name": moduleName) } }
}

// Before: acme-bom/build.gradle (80 LOC)
dependencies { constraints { api project(":acme-core"); /* ...23 more */ } }
```

With `parent`, root settings live in [gradle/reactor.properties](gradle/reactor.properties), the BOM is one line, and each module declares only its dependencies:

```properties
# After: parent/gradle/reactor.properties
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
// After: acme-bom/build.gradle.kts (1 LOC)
plugins { id("org.jbax.bom-conventions") }
```

```kotlin
// After: acme-spring6/build.gradle.kts (15 LOC, was 38 LOC)
plugins { id("org.jbax.publishing-conventions") }

dependencies {
	apiModules("annotations", "consumer", "framework-common")
	optionalModules("metrics", "reactor", "rxjava2", "rxjava3")
	optionalImplementation(libs.aspectj.rt, libs.reactor.core, libs.spring6.context)
	testFixturesModules("micrometer")
	testImplementation(libs.spring.boot3.test)
}
```

> Verified on [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) at [87b88b1b](https://github.com/resilience4j/resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) (29 modules: 27 published jars, 1 BOM, 1 internal helper). See [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) ([92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad), [compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) and [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent):
> - Build scripts shrank `855 -> 323 LOC (-62.2%)`, imperative blocks `37 -> 0`, and `resilience4j-bom` `80 -> 1 LOC`
> - Full test suite dropped `4m 46s -> 48s` (`2,611/2,611` tests passing, `+74` micronaut tests fixed); `5/5` JMH modules (`29` benchmarks) compiled via built-in JMH support
> - Partial view (`circuitbreaker` + `retry`) configured `4/29` modules in `387 ms` and ran all `386` tests in `9.95s`

## Three adoption paths

1. Standalone parallel git worktrees: run [bin/view-clone](bin/view-clone) (POSIX `sh`) or [bin/view-clone.cmd](bin/view-clone.cmd) (Windows) in any git repository, nested subdirectory, or multi-repo folder to clone, verify, and merge worktree sessions. See [Part 5: Standalone Git worktree sessions](docs/views-and-worktrees.md#part-5-standalone-git-worktree-sessions).
2. Existing multi-module gradle or maven repo: place `parent/` beside your repo, configure `reactor.modules.dir` and `reactor.group` in [gradle/reactor.properties](gradle/reactor.properties), keep `gradle/libs.versions.toml` in place, and migrate modules wave by wave to `org.jbax.publishing-conventions` and `org.jbax.bom-conventions`. See [Migrating existing gradle, maven, and monorepo projects](docs/migration.md#migrating-existing-gradle-maven-and-monorepo-projects).
3. Multi-repo library ecosystems: keep each library in its own git repository beside `parent/`, resolve siblings live with `apiModules(...)` or `project(":core")`, slice workspaces into IDE views, and audit edges with `analyzeCoupling` and `couplingUi`. See [Configuration, module DSL, and workspace audits](docs/configuration-and-audits.md#configuration-module-dsl-and-workspace-audits).

## 60-second quickstart

Build, test, audit coupling, and publish locally from `parent/`:

```bash
cd parent
./gradlew projects
./gradlew checkReactorHealth
./gradlew test
./gradlew analyzeCoupling
./gradlew couplingUi
./gradlew publishToMavenLocal
```

Slice a reactor into a partial view and an isolated git worktree clone (multi-repo or monorepo):

```bash
./gradlew createView --module=circuitbreaker,retry --view-name=cb-retry
./gradlew viewClone --source-view=cb-retry --slug=cb-fix
./gradlew viewVerify --view=cb-fix
./gradlew viewMerge --view=cb-fix --verify
```

Run standalone `bin/view-clone` in any git repository:

```bash
export GIT_VIEW_ROOT="$HOME/git-views"
view-clone clone --session wave-1 --count 3
view-clone status
view-clone verify
view-clone merge --verify
view-clone destroy --session wave-1 --force
```

## Guides and reference docs

| Guide | What it covers |
|---|---|
| [Migrating existing gradle, maven, and monorepo projects](docs/migration.md#migrating-existing-gradle-maven-and-monorepo-projects) | Scaffolding with `initializeModule`, wave-by-wave gradle and maven migration, monorepos, and nested composite builds |
| [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent) | Before/after scorecard, module snippets, and reproduction commands on 29 Resilience4j modules |
| [Focused mini-reactor views and isolated git worktree clones](docs/views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones) | `-Preactor.view` filtering, shared IDE views, multi-repo and monorepo `viewClone`, atomic `viewMerge`, structural refactors, and `bin/view-clone` |
| [Configuration, module DSL, and workspace audits](docs/configuration-and-audits.md#configuration-module-dsl-and-workspace-audits) | Layered `reactor.properties` keys, `ReactorDsl` helpers, `checkReactorHealth`, `auditBuildSystem`, heap tuning, and gradle upgrades |
| [Fast builds, named profiles, and binary dependencies](docs/fast-builds-and-profiles.md#fast-builds-named-profiles-and-binary-dependencies) | Opt-in JaCoCo/SpotBugs/CPD, `-P`/`-D` overrides, named profiles (`quickcheck`, `deployall`), and binary jar substitution (`reactor.deps.binary`) |
| [Versioning, releases, backports, and publishing](docs/releases-and-backports.md#versioning-releases-backports-and-publishing) | Open-source vs. private versioning, `prepareRelease`, `viewFromTag`, `-PtargetJdk` backports, PGP signing, and private test repos |
| [Shading and non-modular dependencies](docs/shading-and-jpms.md#shading-and-non-modular-dependencies) | Relocating non-JPMS jars (`shadeEmbed`), SPI bundles (`shadeBundle`), and runnable/agent jars (`postShadeJar`) |
| [Quality, static analysis, dependencies, and coupling audits](docs/quality-and-coupling.md#quality-static-analysis-dependencies-and-coupling-audits) | Dependency reports, SpotBugs, PMD CPD, JaCoCo coverage, `analyzeCoupling` / `couplingUi`, and `build-logic` self-tests |
| [Writing live documentation with render-docs](docs/writing-documentation.md#writing-live-documentation-with-render-docs) | Verified `@@LINK`, `@@SECTION_LINK`, `@@INCLUDE_*`, `@@PROPERTY`, and `@@EMBED` templates with drift checks |

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Binary jar substitution with `quickcheck`:

![Upstream modules swap for pre-built jars and a quickcheck run returns in under a second](docs/assets/overview-part2.gif)

Backport release flow in a worktree clone:

![Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone](docs/assets/backport-release.gif)

</details>

This page was generated from [docs/templates/README.md](docs/templates/README.md) using `./gradlew :render-docs`.
