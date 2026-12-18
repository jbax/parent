# Gradle reactor parent

Declarative multi-module Java build reactor and git worktree view manager built on gradle convention plugins.

- 5-to-15-line module builds with auto-discovery, Java/Kotlin/Groovy toolchains, JUnit/TestNG, `src/jmh`, OSGi manifests, maven central signing, and 1-line auto-populated BOMs
- Partial views for 20-100+ module repos that configure and test 2-4 modules in under 400 ms
- Isolated git worktree view clones for parallel feature branches, including standalone [bin/view-clone](bin/view-clone) for any git repository (maven, gradle, rust, go, python, or docs)

![Repositories beside parent become one reactor then focused views parallel clones and one atomic merge](docs/assets/overview-part1.gif)

## Case study: Resilience4j

The [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) fork ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) migrates all `29` modules of [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) (`27` published jars, `1` BOM, `1` internal helper) onto `parent` with full maven, OSGi, and JMH parity. Read the full scorecard, snippets, and reproduction commands in [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent).

| Metric | Upstream | With `parent` | Result |
|---|---:|---:|---|
| Total build scripts (`29` modules) | `855` LOC | `323` LOC | `-62.2%` |
| Root scripts / imperative blocks | `288` LOC / `37` | `0` LOC / `0` | `-100%` |
| `resilience4j-bom` | `80` LOC | `1` LOC | Auto-populated BOM |
| Full test suite | `4m 46s` | `48s` | `3.9x-5.9x` faster (`2,611/2,611` pass, `+74` Micronaut tests fixed) |
| JMH benchmarks (`src/jmh`) | Third-party plugin | Built-in | `5/5` modules (`29` benchmarks) |
| Partial view (`circuitbreaker` + `retry`) | `29` modules (`18s`) | `4/29` modules | Configured in `326 ms` (configuration cache reuse), all `386` tests in `9.95s` |

## Three adoption paths

1. Standalone parallel git worktrees: run [bin/view-clone](bin/view-clone) (POSIX `sh`) or [bin/view-clone.cmd](bin/view-clone.cmd) (Windows) in any git repository, nested subdirectory, or multi-repo folder to clone, verify, and merge worktree sessions. See [Part 5: Standalone git worktree sessions](docs/views-and-worktrees.md#part-5-standalone-git-worktree-sessions).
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

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Binary jar substitution with `quickcheck`:

![Upstream modules swap for pre-built jars and a quickcheck run returns in under a second](docs/assets/overview-part2.gif)

Backport release flow in a worktree clone:

![Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone](docs/assets/backport-release.gif)

</details>

## Documentation

- [Case study: migrating resilience4j onto parent](docs/case-study-resilience4j.md)
  - [Reproduce this case study](docs/case-study-resilience4j.md#reproduce-this-case-study)
  - [Scorecard: upstream vs. parent](docs/case-study-resilience4j.md#scorecard-upstream-vs-parent)
  - [Side-by-side before vs. after snippets](docs/case-study-resilience4j.md#side-by-side-before-vs-after-snippets)
  - [Capabilities verified on Resilience4j](docs/case-study-resilience4j.md#capabilities-verified-on-resilience4j)
- [Migrating existing gradle, maven, and monorepo projects](docs/migration.md)
  - [Part 1: Creating a new workspace from scratch](docs/migration.md#part-1-creating-a-new-workspace-from-scratch)
  - [Part 2: Migrating an existing multi-module gradle repository](docs/migration.md#part-2-migrating-an-existing-multi-module-gradle-repository)
  - [Part 3: Migrating from maven](docs/migration.md#part-3-migrating-from-maven)
  - [Part 4: Monorepos and nested multi-project gradle builds](docs/migration.md#part-4-monorepos-and-nested-multi-project-gradle-builds)
- [Configuration, module DSL, and workspace audits](docs/configuration-and-audits.md)
  - [Part 1: Configuration files and layering](docs/configuration-and-audits.md#part-1-configuration-files-and-layering)
  - [Part 2: Module structure and built-in conventions](docs/configuration-and-audits.md#part-2-module-structure-and-built-in-conventions)
  - [Part 3: Declarative open-source and build properties](docs/configuration-and-audits.md#part-3-declarative-open-source-and-build-properties)
  - [Part 4: Module Kotlin DSL reference](docs/configuration-and-audits.md#part-4-module-kotlin-dsl-reference)
  - [Part 5: Checking workspace health and saving a commit snapshot](docs/configuration-and-audits.md#part-5-checking-workspace-health-and-saving-a-commit-snapshot)
  - [Part 6: Adjusting memory and upgrading gradle](docs/configuration-and-audits.md#part-6-adjusting-memory-and-upgrading-gradle)
- [Fast builds, named profiles, and binary dependencies](docs/fast-builds-and-profiles.md)
  - [Part 1: Opt-in static analysis and coverage](docs/fast-builds-and-profiles.md#part-1-opt-in-static-analysis-and-coverage)
  - [Part 2: Explicit configuration and CLI overrides](docs/fast-builds-and-profiles.md#part-2-explicit-configuration-and-cli-overrides)
  - [Part 3: Named build profiles](docs/fast-builds-and-profiles.md#part-3-named-build-profiles)
  - [Part 4: Binary jar dependency substitution (reactor.deps.binary)](docs/fast-builds-and-profiles.md#part-4-binary-jar-dependency-substitution-reactordepsbinary)
  - [Part 5: Opt-in test timing and attempt-log gates](docs/fast-builds-and-profiles.md#part-5-opt-in-test-timing-and-attempt-log-gates)
- [Focused mini-reactor views and isolated git worktree clones](docs/views-and-worktrees.md)
  - [Part 1: Filtering one command](docs/views-and-worktrees.md#part-1-filtering-one-command)
  - [Part 2: Creating a smaller workspace folder](docs/views-and-worktrees.md#part-2-creating-a-smaller-workspace-folder)
  - [Part 3: Full end-to-end isolated git worktree workflow](docs/views-and-worktrees.md#part-3-full-end-to-end-isolated-git-worktree-workflow)
  - [Part 4: Structural refactors (splitting and retiring modules)](docs/views-and-worktrees.md#part-4-structural-refactors-splitting-and-retiring-modules)
  - [Part 5: Standalone git worktree sessions](docs/views-and-worktrees.md#part-5-standalone-git-worktree-sessions)
- [Versioning, releases, backports, and publishing](docs/releases-and-backports.md)
  - [Part 1: Open-source vs. private modules and version numbers](docs/releases-and-backports.md#part-1-open-source-vs-private-modules-and-version-numbers)
  - [Part 2: Preparing and tagging releases with prepareRelease](docs/releases-and-backports.md#part-2-preparing-and-tagging-releases-with-preparerelease)
  - [Part 3: Reproducible releases](docs/releases-and-backports.md#part-3-reproducible-releases)
  - [Part 4: Building and publishing older java versions](docs/releases-and-backports.md#part-4-building-and-publishing-older-java-versions)
  - [Part 5: Publish safety checks, maven central, private servers, and secrets](docs/releases-and-backports.md#part-5-publish-safety-checks-maven-central-private-servers-and-secrets)
  - [Part 6: Keeping private tests separate, public exports, and CI](docs/releases-and-backports.md#part-6-keeping-private-tests-separate-public-exports-and-ci)
- [Shading and non-modular dependencies](docs/shading-and-jpms.md)
  - [Strategy 1: Embed and relocate a non-JPMS library inside your module (shadeEmbed)](docs/shading-and-jpms.md#strategy-1-embed-and-relocate-a-non-jpms-library-inside-your-module-shadeembed)
  - [Strategy 2: Build an SPI bridge module keeping original packages (shadeBundle)](docs/shading-and-jpms.md#strategy-2-build-an-spi-bridge-module-keeping-original-packages-shadebundle)
  - [Strategy 3: Executable CLI and Java agent fat jars (reactorModule { shade.set(true) })](docs/shading-and-jpms.md#strategy-3-executable-cli-and-java-agent-fat-jars-reactormodule-shadesettrue-)
  - [Additional module-path and test-artifact knobs](docs/shading-and-jpms.md#additional-module-path-and-test-artifact-knobs)
- [Quality, static analysis, dependencies, and coupling audits](docs/quality-and-coupling.md)
  - [Part 1: Inspecting module and library dependencies](docs/quality-and-coupling.md#part-1-inspecting-module-and-library-dependencies)
  - [Part 2: Static analysis and coverage (SpotBugs, CPD, JaCoCo)](docs/quality-and-coupling.md#part-2-static-analysis-and-coverage-spotbugs-cpd-jacoco)
  - [Part 3: Structural JPMS coupling audit and interactive browser viewer](docs/quality-and-coupling.md#part-3-structural-jpms-coupling-audit-and-interactive-browser-viewer)
  - [Part 4: Testing parent itself (build-logic)](docs/quality-and-coupling.md#part-4-testing-parent-itself-build-logic)
- [Writing live documentation with render-docs](docs/writing-documentation.md)
  - [Step 1: Organize your module's templates](docs/writing-documentation.md#step-1-organize-your-modules-templates)
  - [Step 2: Verified file and cross-module links (@@LINK)](docs/writing-documentation.md#step-2-verified-file-and-cross-module-links-link)
  - [Step 3: Verified section links (@@SECTION_LINK) and tables of contents (@@TOC)](docs/writing-documentation.md#step-3-verified-section-links-sectionlink-and-tables-of-contents-toc)
  - [Step 4: Injecting live code and config snippets](docs/writing-documentation.md#step-4-injecting-live-code-and-config-snippets)
  - [Step 5: Composing pages, embedding images, and live properties](docs/writing-documentation.md#step-5-composing-pages-embedding-images-and-live-properties)
  - [Step 6: Build-failure guarantees](docs/writing-documentation.md#step-6-build-failure-guarantees)
  - [Step 7: Direct-edit protection, --check mode, and optional release checks](docs/writing-documentation.md#step-7-direct-edit-protection---check-mode-and-optional-release-checks)
  - [Generating bytecode markdown API catalogs (generateApiCatalog)](docs/writing-documentation.md#generating-bytecode-markdown-api-catalogs-generateapicatalog)

This page was generated from [docs/templates/README.md](docs/templates/README.md) using `./gradlew :render-docs`.
