# Migrating existing projects

Move an existing multi-module gradle repo, maven project, monorepo, or nested gradle build onto `parent` without rewriting everything at once. For a brand-new workspace from an empty folder, see [Start from zero](../README.md#start-from-zero).

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Migrating a multi-module gradle repo

Goal: replace custom root scripts (`settings.gradle`, `allprojects`, `subprojects`, `publishing.gradle`) with `parent` while converting modules a few at a time.

Properties to set in [gradle/reactor.properties](../gradle/reactor.properties):
- `reactor.modules.dir=../my-repo` (points `parent` at your repo's module folders)
- `reactor.ignored.dirs=build,docs,scripts` (skips non-module folders)
- `reactor.group`, `reactor.base.package`, `reactor.target.jdk`, `reactor.test.framework`

Example steps:

1. Clone `parent/` beside your repo and point `reactor.modules.dir` at it. If your repo already has `gradle/libs.versions.toml`, leave it in place; `parent` automatically prefers `<modulesDir>/gradle/libs.versions.toml` over its own catalog (or set `reactor.catalog.file` explicitly).
2. Move shared root settings (`allprojects`, `subprojects`, `publishing.gradle`) into `gradle/reactor.properties`:
   ```properties
   reactor.name=my-lib
   reactor.group=com.acme
   reactor.base.package=com.acme
   reactor.modules.dir=../my-repo
   reactor.target.jdk=21
   reactor.test.framework=junit
   reactor.java.automatic-module-name=auto
   reactor.osgi.enabled=true
   reactor.bom.auto-include=true
   reactor.scm.monorepo=auto
   ```
3. Convert modules in waves (core Java modules first, then adapters and the BOM) to `org.jbax.publishing-conventions`, `org.jbax.bom-conventions`, or `org.jbax.internal-conventions` using the helpers in [Module build-file helpers](configuration-and-audits.md#module-build-file-helpers).
4. Delete your old root `settings.gradle`, `build.gradle`, and helper `.gradle` scripts, then run:
   ```bash
   cd parent
   ./gradlew checkReactorHealth
   ./gradlew test
   ./gradlew compileJmhJava
   ./gradlew analyzeCoupling
   ./gradlew publishToMavenLocal
   ```

What happens: `parent` discovers every module folder under `reactor.modules.dir`, reads your existing `libs.versions.toml`, runs all tests and JMH compilation, checks dependency health, and publishes matching maven artifacts locally. For a full 29-module example, see [Case study: migrating Resilience4j onto parent](case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent).

## Migrating a maven project

Goal: convert maven modules to `parent` one by one without breaking modules that still build with maven.

### Quick mapping

| Maven | `parent` |
|---|---|
| `<parent>` `pom.xml` | `plugins { id("org.jbax.publishing-conventions") }` (or `org.jbax.internal-conventions`) + [gradle/reactor.properties](../gradle/reactor.properties) |
| Aggregator `<modules>` | Folders under `reactor.modules.dir`, linked via `apiModules("core")` or `project(":core")` |
| `<dependencyManagement>` / external BOM | [gradle/libs.versions.toml](../gradle/libs.versions.toml) (`libs.<alias>`) and `bomPlatform(...)` |
| Published project BOM `pom.xml` | `plugins { id("org.jbax.bom-conventions") }` |
| `<profiles>` / `-Pprofile` | Layered `reactor.*.properties`, `reactor.extensions.dir`, and `-P<key>=<value>` |
| `maven-enforcer-plugin` | `--release` target JDK checks, `checkReactorHealth`, `auditBuildSystem`, publish safety checks |
| `maven-shade-plugin` | `shadeEmbed`, `shadeBundle`, and `reactorModule { shade.set(true) }` |
| `mvn install` | `./gradlew publishToMavenLocal` |
| `mvn deploy` | `./gradlew publish` |
| `mvn release:prepare` | `./gradlew prepareRelease` (`--patch`, `--minor`, `--major`, `--release-version`, `--release-dry-run`, `--push`) |
| `mvn -pl text -am test` | `./gradlew -Preactor.view=text test`, or `createView` / `viewClone` |

### Step-by-step conversion

Properties to set in [gradle/reactor.properties](../gradle/reactor.properties):
- `reactor.group=<your-groupId>`
- `reactor.target.jdk=<your-java-version>`
- `reactor.test.framework=junit` (or `testng`)

Example for one module (`core`):

1. Keep your existing `src/main/java` and `src/test/java` directories. Each folder name becomes the maven `<artifactId>` (a `-jdk<N>` suffix is added only when building a backport below `reactor.baseline.jdk`).
2. Add `settings.gradle.kts` (`rootProject.name = "core"`) and `build.gradle.kts` (`plugins { id("org.jbax.publishing-conventions") }`) next to `pom.xml`.
3. Generate the maven pom and install the converted module into `~/.m2/repository`:
   ```bash
   cd parent
   ./gradlew :core:generatePomFileForMavenPublication
   ./gradlew :core:publishToMavenLocal
   ```

What happens: Gradle writes the generated pom under `../core/build/publications/maven/pom-default.xml` so you can compare it with your old `pom.xml`, and `publishToMavenLocal` installs the jar into `~/.m2/repository` so remaining maven modules keep resolving it while you migrate the rest.

## Using a single-repo monorepo

Goal: keep all modules in one git repository instead of one repo per module.

Properties to set in [gradle/reactor.properties](../gradle/reactor.properties):
- `reactor.modules.dir=modules` (when `parent` files live at the repo root) or `reactor.modules.dir=../my-monorepo` (when `parent/` sits beside your repo)
- `reactor.scm.monorepo=auto` (default; omits `/<module>` suffixes from generated pom `<url>` and `<scm>` links when modules share one git repo)

Example layout with `parent` at the repo root:

```text
my-monorepo/               # one git repository
  settings.gradle.kts
  build.gradle.kts
  build-logic/
  gradle/                  # reactor.properties sets reactor.modules.dir=modules
  modules/
    core/                  # settings.gradle.kts + build.gradle.kts + src/
    app/                   # build.gradle.kts declares apiModules("core")
```

What happens:
- Every folder under `reactor.modules.dir` is discovered automatically.
- `./gradlew initializeModule --mode=OSS --module=billing` creates new modules under `<reactor.modules.dir>/billing`.
- `-Preactor.view=app` and `createView` slice monorepos the same way as multi-repo workspaces.
- `viewClone` creates one shared git worktree for the monorepo while configuring only the sliced modules (see [Isolating branch work with git worktrees](views-and-worktrees.md#isolating-branch-work-with-git-worktrees)).

## Including existing multi-project gradle builds

Goal: keep an existing multi-project gradle build (a folder whose `settings.gradle.kts` calls `include(...)` or `includeBuild(...)`) inside your workspace without flattening it.

Properties and tasks:
- `reactor.nested.builds=true` (enabled by default; pass `-Preactor.nested.builds=false` to skip nested builds)
- `./gradlew buildNestedBuilds` builds every attached nested build

Example layout:

```text
my-workspace/
  parent/
  core/                    # flat module
  reports/
    settings.gradle.kts    # include(":reports-api", ":reports-cli")
    reports-api/
    reports-cli/
```

To share `parent`'s plugins, `libs.<alias>` catalog, and java toolchains inside `reports/settings.gradle.kts`:

```kotlin
pluginManagement { includeBuild("../parent/build-logic") }
plugins { id("org.jbax.shared-catalogs") }

rootProject.name = "reports"
include(":reports-api", ":reports-cli")
```

What happens: `parent` attaches `reports/` automatically as a gradle composite build (keep nested subproject names different from top-level module names), and `./gradlew buildNestedBuilds` runs `build -x test` across every nested build.

Next up: [Configuring your workspace and modules](configuration-and-audits.md#configuring-your-workspace-and-modules).
