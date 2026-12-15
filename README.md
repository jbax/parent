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
| Partial view (`circuitbreaker` + `retry`) | `29` modules (`18s`) | `4/29` modules | Configured in `387 ms`, all `386` tests in `9.95s` |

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

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Binary jar substitution with `quickcheck`:

![Upstream modules swap for pre-built jars and a quickcheck run returns in under a second](docs/assets/overview-part2.gif)

Backport release flow in a worktree clone:

![Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone](docs/assets/backport-release.gif)

</details>

This page was generated from [docs/templates/README.md](docs/templates/README.md) using `./gradlew :render-docs`.
