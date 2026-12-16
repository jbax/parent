# Gradle reactor parent

Declarative multi-module Java build reactor and git worktree view manager built on gradle convention plugins.

- 5-to-15-line module builds with auto-discovery, Java/Kotlin/Groovy toolchains, JUnit/TestNG, `src/jmh`, OSGi manifests, maven central signing, and 1-line auto-populated BOMs
- Partial views for 20-100+ module repos that configure and test 2-4 modules in under 400 ms
- Isolated git worktree view clones for parallel feature branches, including standalone @@LINK(bin/view-clone) for any git repository (maven, gradle, rust, go, python, or docs)

@@EMBED(docs/assets/overview-part1.gif, Repositories beside parent become one reactor then focused views parallel clones and one atomic merge)

## Case study: Resilience4j

The [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) fork ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) migrates all `29` modules of [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) (`27` published jars, `1` BOM, `1` internal helper) onto `parent` with full maven, OSGi, and JMH parity. Read the full scorecard, snippets, and reproduction commands in @@SECTION_LINK(case-study-resilience4j.md, Case study: migrating resilience4j onto parent).

| Metric | Upstream | With `parent` | Result |
|---|---:|---:|---|
| Total build scripts (`29` modules) | `855` LOC | `323` LOC | `-62.2%` |
| Root scripts / imperative blocks | `288` LOC / `37` | `0` LOC / `0` | `-100%` |
| `resilience4j-bom` | `80` LOC | `1` LOC | Auto-populated BOM |
| Full test suite | `4m 46s` | `48s` | `3.9x-5.9x` faster (`2,611/2,611` pass, `+74` Micronaut tests fixed) |
| JMH benchmarks (`src/jmh`) | Third-party plugin | Built-in | `5/5` modules (`29` benchmarks) |
| Partial view (`circuitbreaker` + `retry`) | `29` modules (`18s`) | `4/29` modules | Configured in `326 ms` (configuration cache reuse), all `386` tests in `9.95s` |

## Three adoption paths

1. Standalone parallel git worktrees: run @@LINK(bin/view-clone) (POSIX `sh`) or @@LINK(bin/view-clone.cmd) (Windows) in any git repository, nested subdirectory, or multi-repo folder to clone, verify, and merge worktree sessions. See @@SECTION_LINK(views-and-worktrees.md, Part 5: Standalone git worktree sessions).
2. Existing multi-module gradle or maven repo: place `parent/` beside your repo, configure `reactor.modules.dir` and `reactor.group` in @@LINK(gradle/reactor.properties), keep `gradle/libs.versions.toml` in place, and migrate modules wave by wave to `org.jbax.publishing-conventions` and `org.jbax.bom-conventions`. See @@SECTION_LINK(migration.md, Migrating existing gradle, maven, and monorepo projects).
3. Multi-repo library ecosystems: keep each library in its own git repository beside `parent/`, resolve siblings live with `apiModules(...)` or `project(":core")`, slice workspaces into IDE views, and audit edges with `analyzeCoupling` and `couplingUi`. See @@SECTION_LINK(configuration-and-audits.md, Configuration, module DSL, and workspace audits).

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

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Binary jar substitution with `quickcheck`:

@@EMBED(docs/assets/overview-part2.gif, Upstream modules swap for pre-built jars and a quickcheck run returns in under a second)

Backport release flow in a worktree clone:

@@EMBED(docs/assets/backport-release.gif, Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone)

</details>

## Documentation

| Guide | Key sections |
|---|---|
| @@SECTION_LINK(case-study-resilience4j.md, Case study: migrating resilience4j onto parent) | @@SECTION_LINK(case-study-resilience4j.md, Reproduce this case study); @@SECTION_LINK(case-study-resilience4j.md, Scorecard: upstream vs. parent); @@SECTION_LINK(case-study-resilience4j.md, Side-by-side before vs. after snippets) |
| @@SECTION_LINK(migration.md, Migrating existing gradle, maven, and monorepo projects) | @@SECTION_LINK(migration.md, Part 1: Creating a new workspace from scratch); @@SECTION_LINK(migration.md, Part 2: Migrating an existing multi-module gradle repository); @@SECTION_LINK(migration.md, Part 3: Migrating from maven); @@SECTION_LINK(migration.md, Part 4: Monorepos and nested multi-project gradle builds) |
| @@SECTION_LINK(configuration-and-audits.md, Configuration, module DSL, and workspace audits) | @@SECTION_LINK(configuration-and-audits.md, Part 1: Configuration files and layering); @@SECTION_LINK(configuration-and-audits.md, Part 3: Declarative open-source and build properties); @@SECTION_LINK(configuration-and-audits.md, Part 4: Module Kotlin DSL reference); @@SECTION_LINK(configuration-and-audits.md, Part 5: Checking workspace health and saving a commit snapshot) |
| @@SECTION_LINK(fast-builds-and-profiles.md, Fast builds, named profiles, and binary dependencies) | @@SECTION_LINK(fast-builds-and-profiles.md, Part 2: Explicit configuration and CLI overrides); @@SECTION_LINK(fast-builds-and-profiles.md, Part 3: Named build profiles); @@SECTION_LINK(fast-builds-and-profiles.md, Part 4: Binary jar dependency substitution (reactor.deps.binary)) |
| @@SECTION_LINK(views-and-worktrees.md, Focused mini-reactor views and isolated git worktree clones) | @@SECTION_LINK(views-and-worktrees.md, Part 2: Creating a smaller workspace folder); @@SECTION_LINK(views-and-worktrees.md, Part 3: Full end-to-end isolated git worktree workflow); @@SECTION_LINK(views-and-worktrees.md, Part 4: Structural refactors (splitting and retiring modules)); @@SECTION_LINK(views-and-worktrees.md, Part 5: Standalone git worktree sessions) |
| @@SECTION_LINK(releases-and-backports.md, Versioning, releases, backports, and publishing) | @@SECTION_LINK(releases-and-backports.md, Part 2: Preparing and tagging releases with prepareRelease); @@SECTION_LINK(releases-and-backports.md, Part 3: Reproducible releases); @@SECTION_LINK(releases-and-backports.md, Part 4: Building and publishing older java versions); @@SECTION_LINK(releases-and-backports.md, Part 5: Publish safety checks, maven central, private servers, and secrets) |
| @@SECTION_LINK(shading-and-jpms.md, Shading and non-modular dependencies) | @@SECTION_LINK(shading-and-jpms.md, Strategy 1: Embed and relocate a non-JPMS library inside your module (shadeEmbed)); @@SECTION_LINK(shading-and-jpms.md, Strategy 2: Build an SPI bridge module keeping original packages (shadeBundle)); @@SECTION_LINK(shading-and-jpms.md, Strategy 3: Executable CLI and Java agent fat jars (reactorModule { shade.set(true) })) |
| @@SECTION_LINK(quality-and-coupling.md, Quality, static analysis, dependencies, and coupling audits) | @@SECTION_LINK(quality-and-coupling.md, Part 1: Inspecting module and library dependencies); @@SECTION_LINK(quality-and-coupling.md, Part 2: Static analysis and coverage (SpotBugs, CPD, JaCoCo)); @@SECTION_LINK(quality-and-coupling.md, Part 3: Structural JPMS coupling audit and interactive browser viewer) |
| @@SECTION_LINK(writing-documentation.md, Writing live documentation with render-docs) | @@SECTION_LINK(writing-documentation.md, Step 1: Organize your module's templates); @@SECTION_LINK(writing-documentation.md, Step 4: Injecting live code and config snippets); @@SECTION_LINK(writing-documentation.md, Step 6: Build-failure guarantees); @@SECTION_LINK(writing-documentation.md, Step 7: Direct-edit protection, --check mode, and optional release checks) |

This page was generated from @@LINK(docs/templates/README.md) using `./gradlew :render-docs`.
