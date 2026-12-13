# Migrating existing gradle, maven, and monorepo projects

This guide walks through starting a workspace from scratch, migrating an existing multi-module gradle or maven repository incrementally, and wiring single-repo monorepos or nested multi-project gradle builds.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Creating a new workspace from scratch

Starting a new multi-repo Java workspace from zero takes four steps:

### Step 1: Create your workspace folder and clone `parent`

Place `parent/` next to the Java projects you want to build together:

```text
my-workspace/
  parent/            # shared build plugins, versions, wrapper
  core/              # project 1 (plain folder or its own git repo)
  app/               # project 2 that uses :core
  reports/           # optional: an existing multi-project gradle build
```

Create the folder and clone `parent` into it:

```bash
mkdir my-workspace
cd my-workspace
git clone <url-to-this-repo> parent
cd parent
```

If you prefer a different folder name such as `build-parent/`, set `reactor.build.dir=build-parent` in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.build.dir=build-parent
```

### Step 2: Copy starter profiles and configure project settings

`parent/templates/` provides ready-to-copy starter files:

- [templates/reactor.properties.common](../templates/reactor.properties.common): shared defaults (package prefix, maven group, JDK, versioning, release settings, test framework)
- [templates/reactor.properties.public](../templates/reactor.properties.public): overrides for a public open-source repo
- [templates/reactor.properties.private](../templates/reactor.properties.private): overrides for a private multi-repo workspace

Copy the shared defaults plus either the private or public profile into `parent/gradle/`:

```bash
# For a private multi-repo workspace:
cp templates/reactor.properties.common gradle/reactor.common.properties
cp templates/reactor.properties.private gradle/reactor.properties

# Or for a single public open-source repository:
# cp templates/reactor.properties.common gradle/reactor.common.properties
# cp templates/reactor.properties.public gradle/reactor.properties
```

Gradle loads `gradle/reactor.common.properties` first and layers `gradle/reactor.properties` on top. Edit your reactor name, maven group, base Java package, target JDK, test framework, and release settings:

```properties
# gradle/reactor.properties
reactor.name=acme-reactor

# gradle/reactor.common.properties
reactor.group=com.acme
reactor.base.package=com.acme
reactor.target.jdk=27

# testng -> adds TestNG and runs TestNG suites
# junit  -> adds JUnit 5/6 and runs JUnit Platform tests
# none   -> leaves test libraries and runners up to each module
reactor.test.framework=junit

# Release tagging and pre-release task checks used by prepareRelease
reactor.release.tag.format=v{version}
reactor.release.prepare.tasks=render-docs,test,javadoc
reactor.release.prepare.tasks.root=render-docs
```

Put machine-local settings (`reactor.views.root`, `reactor.secrets.file`, `reactor.extensions.dir`, or a personal `reactor.profile`) in `gradle/reactor.local.properties` so Git ignores them. The main JDK version (currently Java 27) and third-party libraries live in [gradle/libs.versions.toml](../gradle/libs.versions.toml), while default version settings live in [gradle/release.versions.toml](../gradle/release.versions.toml).

### Step 3: Scaffold your first modules

Run [initializeModule](../build-logic/src/main/kotlin/org/jbax/ReactorRootTasks.kt) from `parent/` to scaffold an open-source library (`core`) and a private application (`app`):

```bash
./gradlew initializeModule --mode=OSS --module=core
./gradlew initializeModule --mode=INTERNAL --module=app
```

Gradle prints where both modules were created:

```text
initialized OSS module core at /path/to/my-workspace/core
initialized INTERNAL module app at /path/to/my-workspace/app
```

Generated layout inside `../core/`:

```text
../core/
  .gitignore
  build.gradle.kts
  settings.gradle.kts
  src/
    main/
      java/
        module-info.java
        com/acme/core/.gitkeep
      resources/.gitkeep
    test/
      java/
        com/acme/core/.gitkeep
```

Key details of the generated scaffold:

- `../core/settings.gradle.kts` contains `rootProject.name = "core"` so `parent` links it directly as a subproject
- `../core/build.gradle.kts` applies `org.jbax.internal-conventions` and sets `ext["isOss"] = true` (or apply `org.jbax.publishing-conventions` directly for published libraries); `../app/build.gradle.kts` stays private
- When `reactor.test.framework=testng`, `initializeModule` also generates `src/test/resources/testng.xml` pointing to `com.acme.core.*`
- Initialize each module folder as its own Git repo (`git -C ../core init`) whenever you want independent commit history, or pass `--target=/path/to/folder` to place it elsewhere

### Step 4: Connect modules, verify health, and run tests

Add a class in `../core/src/main/java/com/acme/core/Greeter.java`:

```java
package com.acme.core;

public class Greeter {
	public static String hello(String name) {
		return "Hello, " + name + "!";
	}
}
```

Export its package in `../core/src/main/java/module-info.java`:

```java
open module com.acme.core {
	exports com.acme.core;
}
```

Declare the dependency in `../app/build.gradle.kts`:

```kotlin
plugins { id("org.jbax.internal-conventions") }

dependencies {
	apiModules("core")
}
```

And add `requires com.acme.core;` in `../app/src/main/java/module-info.java`. From `parent/`, verify discovery, workspace health, and tests:

```bash
./gradlew projects
./gradlew checkReactorHealth
./gradlew test
```

Output shows `:core` and `:app` linked cleanly:

```text
Reactor: linking core
Reactor: linking app
...
--- Reactor Health Check ---
[OK] [app]: Reactor module settings OK.
[OK] [core]: Reactor module settings OK.
```

Open `parent/` in intellij, VS Code, or eclipse to load all sibling modules together with one Java toolchain and one dependency catalog.

## Part 2: Migrating an existing multi-module gradle repository

You can migrate an existing multi-module gradle repository without moving any `src/` directories or duplicating your version catalog:

1. Place `parent/` beside your repository (or at the repository root) and point `reactor.modules.dir` in [gradle/reactor.properties](../gradle/reactor.properties) at your module folder (for example `reactor.modules.dir=../my-repo`). Set `reactor.ignored.dirs` to skip non-module directories such as `docs` or `scripts`
2. Keep your existing `gradle/libs.versions.toml` inside your repository. When `parent/gradle/libs.versions.toml` is absent (or when `reactor.catalog.file` is set), [ReactorViewSettingsPlugin](../build-logic/src/main/kotlin/org/jbax/Helpers.kt) automatically loads `<modulesDir>/gradle/libs.versions.toml` into `libs` across the main reactor and all generated views; `build-logic` keeps its own isolated catalog in `build-logic/gradle/libs.versions.toml` so consumer library upgrades never break `build-logic`
3. Move root imperative settings (`allprojects`, `subprojects`, `configure(...)`, `afterEvaluate`, `publishing.gradle`) into declarative keys in `gradle/reactor.properties`: `reactor.target.jdk`, `reactor.test.framework`, `reactor.java.automatic-module-name=auto`, `reactor.osgi.enabled=true`, `reactor.dependencies.*`, `reactor.developers`, `reactor.javadoc.strict`, `reactor.scm.monorepo=auto`, and `reactor.bom.auto-include=true`
4. Convert modules wave by wave (core pure-Java modules first, then framework adapters and BOM): replace each module's `build.gradle` with a declarative `build.gradle.kts` applying `org.jbax.publishing-conventions` (published jars), `org.jbax.bom-conventions` (1-line auto-populated BOM), or `org.jbax.internal-conventions` (unpublished test/internal helpers). Use `apiModules(...)`, `optionalModules(...)`, `optionalImplementation(...)`, `testFixturesModules(...)`, and `bomPlatform(...)` from [ReactorDsl.kt](../build-logic/src/main/kotlin/org/gradle/kotlin/dsl/ReactorDsl.kt)
5. Delete the legacy root `settings.gradle`, `build.gradle`, and helper `.gradle` scripts once `parent` auto-discovery owns every module, then verify with `./gradlew test`, `./gradlew compileJmhJava`, `./gradlew analyzeCoupling`, and `./gradlew publishToMavenLocal`

## Part 3: Migrating from maven

Maven splits multi-module builds across a parent pom (shared compiler settings, plugins, `<dependencyManagement>`) and an aggregator `pom.xml` (`<modules>`). That usually forces either one giant Git repository or repeated `mvn install` loops when testing changes across libraries.

`parent/` gives you shared declarative configuration and live multi-module resolution while keeping each module in its own folder or Git repository:

### Maven to `parent` quick reference

| If you use this in maven | Use this in `parent` |
|---|---|
| `<parent>` `pom.xml` with shared plugins and compiler config | `plugins { id("org.jbax.publishing-conventions") }` (or `org.jbax.internal-conventions`) plus [gradle/reactor.properties](../gradle/reactor.properties) |
| Aggregator `pom.xml` with `<modules>` | Drop module folders under `reactor.modules.dir`; gradle discovers them automatically and links them via `apiModules("core")` or `project(":core")` |
| `<dependencyManagement>` / external BOM | [gradle/libs.versions.toml](../gradle/libs.versions.toml) shared version catalog (`libs.<alias>`) and `bomPlatform(...)` |
| Published project BOM `pom.xml` | `plugins { id("org.jbax.bom-conventions") }` (auto-populates constraints for every published sibling module) |
| Maven profiles (`<profiles>` / `-Pprofile`) | Layered `reactor.common.properties`, `reactor.properties`, `reactor.local.properties`, `reactor.extensions.dir`, and `-P<key>=<value>` overrides |
| `maven-enforcer-plugin` | Built-in `--release` target JDK checks, `checkReactorHealth`, `auditBuildSystem`, and clean-tree/tag publish checks |
| `maven-shade-plugin` | `shadeEmbed`, `shadeBundle`, and `postShadeJar` in [ShadingSupport.kt](../build-logic/src/main/kotlin/org/jbax/ShadingSupport.kt) |
| `mvn install` | `./gradlew publishToMavenLocal` (writes standard jars and poms into `~/.m2/repository`) |
| `mvn deploy` | `./gradlew publish` (with clean-tree check, tag check, and in-memory PGP signing) |
| `mvn release:prepare` | `./gradlew prepareRelease` (`--patch`, `--minor`, `--major`, `--release-version`, `--release-dry-run`, `--push`) |
| `mvn -pl text -am test` | `./gradlew -Preactor.view=text test` for one command, or [createView](../build-logic/src/main/kotlin/org/jbax/view/CreateViewTask.kt) / [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt) for a focused IDE workspace |

### Migrating maven modules one at a time

You can migrate off maven incrementally without breaking downstream maven builds:

1. Keep your exact maven coordinates by setting `reactor.group` in [gradle/reactor.properties](../gradle/reactor.properties) to your existing `<groupId>`. Each module's folder name becomes its `<artifactId>` (or `<artifactId>-jdk21` only when overriding `-PtargetJdk` below `reactor.baseline.jdk`), and its version comes from your Git tag or version pattern
2. Convert one module at a time by adding `settings.gradle.kts` (`rootProject.name = "core"`) and `build.gradle.kts` (`plugins { id("org.jbax.publishing-conventions") }`) next to your existing `src/main/java` and `src/test/java` folders -- gradle uses the same directory layout as maven
3. Inspect the generated maven pom anytime before publishing:
   ```bash
   ./gradlew :core:generatePomFileForMavenPublication
   ```
   [PublishingSupport.kt](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt) wires `maven-publish` automatically with `<name>`, `<description>`, `<licenses>`, `<developers>`, `<scm>`, bundled root `LICENSE*`/`COPYRIGHT*`/`NOTICE*` files, clean test-fixtures filtering, and resolved dependencies
4. Keep remaining maven projects working during migration by running `./gradlew :core:publishToMavenLocal` so they resolve `core` straight from `~/.m2/repository`. When ready to deploy remotely, configure `reactor.publish.central.url` or `reactor.publish.backport.url`

## Part 4: Monorepos and nested multi-project gradle builds

Pick the layout that matches how your repositories are organized:

### Option A: All modules in one Git repository

When every module lives in one Git repository, you do not need manual `include(...)` lists or composite builds. Either put `parent` files at the repository root with `reactor.modules.dir=modules`, or keep `parent/` beside the monorepo with `reactor.modules.dir=../my-monorepo`:

```text
my-monorepo/               # one git repository
  settings.gradle.kts      # parent files at the root
  build.gradle.kts
  build-logic/
  gradle/                  # reactor.properties sets reactor.modules.dir=modules
  modules/
    core/                  # settings.gradle.kts + build.gradle.kts + src/
    app/                   # build.gradle.kts declares apiModules("core")
```

How single-repo monorepos behave:

- Every folder under `reactor.modules.dir` is discovered automatically; `-Preactor.view=app` and `createView` slice the reactor identically to multi-repo workspaces
- With `reactor.scm.monorepo=auto` (default), [PublishingSupport.kt](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt) detects that module directories share one parent Git repo and omits `/<module>` suffixes from generated pom `<url>` and `<scm>` fields
- [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt) detects single-repo monorepos automatically and provisions one shared Git worktree on the view branch while keeping `reactor.view=<targets>` so only the sliced modules configure and test; see [Focused mini-reactor views and isolated git worktree clones](views-and-worktrees.md#focused-mini-reactor-views-and-isolated-git-worktree-clones)
- [initializeModule](../build-logic/src/main/kotlin/org/jbax/ReactorRootTasks.kt) scaffolds new modules straight into `<reactor.modules.dir>/<module>`

### Option B: An existing multi-project gradle build

With `reactor.nested.builds=true` (the default), any sibling folder whose `settings.gradle.kts` calls `include(...)` or `includeBuild(...)` is attached as a gradle composite build so it continues building on its own:

```text
my-workspace/
  parent/
  core/                    # flat module, discovered the usual way
  reports/
    settings.gradle.kts    # include(":reports-api", ":reports-cli")
    reports-api/
    reports-cli/
```

`./gradlew projects` from `parent/` prints:

```text
Reactor: linking nested build reports
Reactor: linking core
```

Subprojects inside `reports/` opt into `parent` conventions by applying `id("org.jbax.internal-conventions")` or `id("org.jbax.publishing-conventions")` with one `pluginManagement` line in `reports/settings.gradle.kts`. Add [the shared catalog plugin](../build-logic/src/main/kotlin/org/jbax/Helpers.kt) when the nested build also wants `libs.<alias>` and Foojay toolchain resolution:

```kotlin
pluginManagement { includeBuild("../parent/build-logic") }
plugins { id("org.jbax.shared-catalogs") }

rootProject.name = "reports"
include(":reports-api", ":reports-cli")
```

Run `./gradlew buildNestedBuilds` to build every nested build together, or pass `-Preactor.nested.builds=false` to skip them. Keep subproject names inside a nested build distinct from top-level module names so IDEs do not show duplicate names.

For a complete 29-module gradle monorepo migration with clone and build commands against [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) ([87b88b1b](https://github.com/jbax/case-study-resilience4j/commit/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d) to [92f49437](https://github.com/jbax/case-study-resilience4j/commit/92f494378fd6b322c1755bcd2a30f6fc3a02e8ad), [compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)), see [Case study: migrating resilience4j onto parent](case-study-resilience4j.md#case-study-migrating-resilience4j-onto-parent).

Next up: [Configuration, module DSL, and workspace audits](configuration-and-audits.md#configuration-module-dsl-and-workspace-audits).
