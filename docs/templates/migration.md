# Migrating existing gradle, maven, and monorepo projects

Starting a new workspace, migrating multi-module gradle or maven repos incrementally, and wiring single-repo monorepos or nested multi-project gradle builds.

Back to @@SECTION_LINK(README.md, Gradle reactor parent).

## Part 1: Creating a new workspace from scratch

### Step 1: Create your workspace folder and clone `parent`

Place `parent/` beside the projects you want to build together:

```text
my-workspace/
  parent/            # shared build plugins, versions, wrapper
  core/              # project 1 (plain folder or its own git repo)
  app/               # project 2 that uses :core
  reports/           # optional: existing multi-project gradle build
```

```bash
mkdir my-workspace && cd my-workspace
git clone <url-to-this-repo> parent
cd parent
```

To use another folder name such as `build-parent/`, set `reactor.build.dir=build-parent` in @@LINK(gradle/reactor.properties).

### Step 2: Copy starter profiles and configure project settings

`parent/templates/` includes three starter profiles:

- @@LINK(templates/reactor.properties.common): shared defaults (package prefix, maven group, JDK, versioning, release settings, test framework)
- @@LINK(templates/reactor.properties.public): public open-source repo overrides
- @@LINK(templates/reactor.properties.private): private multi-repo workspace overrides

Copy `common` plus either `private` or `public` into `parent/gradle/`:

```bash
# Private multi-repo workspace:
cp templates/reactor.properties.common gradle/reactor.common.properties
cp templates/reactor.properties.private gradle/reactor.properties

# Single public open-source repo:
# cp templates/reactor.properties.common gradle/reactor.common.properties
# cp templates/reactor.properties.public gradle/reactor.properties
```

Configure identity, JDK, test framework (`testng`, `junit`, or `none`), and release tasks:

```properties
# gradle/reactor.properties
reactor.name=acme-reactor

# gradle/reactor.common.properties
reactor.group=com.acme
reactor.base.package=com.acme
reactor.target.jdk=27
reactor.test.framework=junit
reactor.release.tag.format=v{version}
reactor.release.prepare.tasks=render-docs,test,javadoc
reactor.release.prepare.tasks.root=render-docs
```

Put machine-local overrides (`reactor.views.root`, `reactor.secrets.file`, `reactor.extensions.dir`, `reactor.profile`) in gitignored `gradle/reactor.local.properties`. The main JDK version (Java @@PROPERTY(libs.versions.java)) and libraries live in @@LINK(gradle/libs.versions.toml); default versions live in @@LINK(gradle/release.versions.toml).

### Step 3: Scaffold your first modules

Run @@LINK(ReactorRootTasks.kt, initializeModule) from `parent/`:

```bash
./gradlew initializeModule --mode=OSS --module=core
./gradlew initializeModule --mode=INTERNAL --module=app
```

Generated layout inside `../core/`:

```text
../core/
  .gitignore
  build.gradle.kts
  settings.gradle.kts
  src/
    main/java/
      module-info.java
      com/acme/core/.gitkeep
    main/resources/.gitkeep
    test/java/com/acme/core/.gitkeep
```

- `settings.gradle.kts` sets `rootProject.name = "core"`
- `OSS` modules apply `org.jbax.publishing-conventions` (or set `reactorModule { isOss.set(true) }`); `INTERNAL` modules stay private
- Generates `src/test/resources/testng.xml` automatically when `reactor.test.framework=testng`
- Run `git -C ../core init` for per-module git history, or pass `--target=/path/to/folder` to scaffold elsewhere

### Step 4: Connect modules, verify health, and run tests

Add `../core/src/main/java/com/acme/core/Greeter.java` and export it in `../core/src/main/java/module-info.java`:

```java
package com.acme.core;

public class Greeter {
	public static String hello(String name) {
		return "Hello, " + name + "!";
	}
}
```

```java
open module com.acme.core {
	exports com.acme.core;
}
```

Declare the dependency in `../app/build.gradle.kts` and add `requires com.acme.core;` to `../app/src/main/java/module-info.java`:

```kotlin
plugins { id("org.jbax.internal-conventions") }

dependencies {
	apiModules("core")
}
```

Verify from `parent/` (or open `parent/` in intellij, VS Code, or eclipse):

```bash
./gradlew projects
./gradlew checkReactorHealth
./gradlew test
```

## Part 2: Migrating an existing multi-module gradle repository

1. Place `parent/` beside your repo (or at repo root) and set `reactor.modules.dir` in @@LINK(gradle/reactor.properties) (for example `reactor.modules.dir=../my-repo`); list non-module folders in `reactor.ignored.dirs`
2. Keep `gradle/libs.versions.toml` in your repo. Whenever `parent` owns `build-logic/` (or inside a zero-copy view with `reactor.view.parent.dir`), @@LINK(Helpers.kt, SharedCatalogsSettingsPlugin) gives `<modulesDir>/gradle/libs.versions.toml` precedence over `parent/gradle/libs.versions.toml` automatically, so you don't have to delete `parent/gradle/libs.versions.toml` (set `reactor.catalog.file` to override explicitly); `build-logic` keeps its isolated catalog in `build-logic/gradle/libs.versions.toml`
3. Move root imperative blocks (`allprojects`, `subprojects`, `configure(...)`, `afterEvaluate`, `publishing.gradle`) into `gradle/reactor.properties`: `reactor.target.jdk`, `reactor.test.framework`, `reactor.java.automatic-module-name=auto`, `reactor.osgi.enabled=true`, `reactor.dependencies.*`, `reactor.developers`, `reactor.javadoc.strict`, `reactor.scm.monorepo=auto`, and `reactor.bom.auto-include=true`
4. Convert modules wave by wave (core pure-Java modules first, then framework adapters and BOM) to `org.jbax.publishing-conventions`, `org.jbax.bom-conventions`, or `org.jbax.internal-conventions` with `apiModules(...)`, `optionalModules(...)`, `optionalImplementation(...)`, `testFixturesModules(...)`, and `bomPlatform(...)` from @@LINK(ReactorDsl.kt)
5. Remove legacy root `settings.gradle`, `build.gradle`, and helper `.gradle` scripts, then verify with `./gradlew test`, `./gradlew compileJmhJava`, `./gradlew analyzeCoupling`, and `./gradlew publishToMavenLocal`

## Part 3: Migrating from maven

### Maven to `parent` quick reference

| Maven | `parent` |
|---|---|
| `<parent>` `pom.xml` | `plugins { id("org.jbax.publishing-conventions") }` (or `org.jbax.internal-conventions`) + @@LINK(gradle/reactor.properties) |
| Aggregator `<modules>` | Folders under `reactor.modules.dir`, linked via `apiModules("core")` or `project(":core")` |
| `<dependencyManagement>` / external BOM | @@LINK(gradle/libs.versions.toml) (`libs.<alias>`) and `bomPlatform(...)` |
| Published project BOM `pom.xml` | `plugins { id("org.jbax.bom-conventions") }` |
| `<profiles>` / `-Pprofile` | Layered `reactor.*.properties`, `reactor.extensions.dir`, and `-P<key>=<value>` |
| `maven-enforcer-plugin` | `--release` target JDK checks, `checkReactorHealth`, `auditBuildSystem`, clean-tree/tag publish checks |
| `maven-shade-plugin` | `shadeEmbed`, `shadeBundle`, and `postShadeJar` in @@LINK(ShadingSupport.kt) |
| `mvn install` | `./gradlew publishToMavenLocal` |
| `mvn deploy` | `./gradlew publish` (clean-tree, tag check, in-memory PGP signing) |
| `mvn release:prepare` | `./gradlew prepareRelease` (`--patch`, `--minor`, `--major`, `--release-version`, `--release-dry-run`, `--push`) |
| `mvn -pl text -am test` | `./gradlew -Preactor.view=text test`, or @@LINK(CreateViewTask.kt, createView) / @@LINK(ViewCloneTask.kt, viewClone) |

### Migrating maven modules one at a time

1. Set `reactor.group` in @@LINK(gradle/reactor.properties) to your `<groupId>`. Each folder name becomes `<artifactId>`, with `-jdk<N>` appended only when `-PtargetJdk` is below `reactor.baseline.jdk`
2. Add `settings.gradle.kts` (`rootProject.name = "core"`) and `build.gradle.kts` (`plugins { id("org.jbax.publishing-conventions") }`) beside existing `src/main/java` and `src/test/java`
3. Inspect the generated pom via @@LINK(PublishingSupport.kt):
   ```bash
   ./gradlew :core:generatePomFileForMavenPublication
   ```
4. Publish converted modules locally with `./gradlew :core:publishToMavenLocal` so remaining maven modules resolve them from `~/.m2/repository`, then configure `reactor.publish.central.url` or `reactor.publish.backport.url` for remote deployment

## Part 4: Monorepos and nested multi-project gradle builds

### Option A: All modules in one git repository

Place `parent` files at the repo root with `reactor.modules.dir=modules`, or keep `parent/` beside the monorepo with `reactor.modules.dir=../my-monorepo`:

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

- Every folder under `reactor.modules.dir` is discovered automatically; `-Preactor.view=app` and `createView` slice monorepos the same way as multi-repo workspaces
- With `reactor.scm.monorepo=auto` (default), @@LINK(PublishingSupport.kt) omits `/<module>` suffixes from pom `<url>` and `<scm>` fields
- @@LINK(ViewCloneTask.kt, viewClone) provisions one shared monorepo git worktree while keeping `reactor.view=<targets>` so only sliced modules configure and test; see @@SECTION_LINK(views-and-worktrees.md, Focused mini-reactor views and isolated git worktree clones)
- @@LINK(ReactorRootTasks.kt, initializeModule) scaffolds new modules into `<reactor.modules.dir>/<module>`

### Option B: An existing multi-project gradle build

With `reactor.nested.builds=true` (default), any sibling folder whose `settings.gradle.kts` calls `include(...)` or `includeBuild(...)` attaches as a composite build:

```text
my-workspace/
  parent/
  core/                    # flat module
  reports/
    settings.gradle.kts    # include(":reports-api", ":reports-cli")
    reports-api/
    reports-cli/
```

Subprojects inside `reports/` opt into `parent` conventions via `pluginManagement` and can apply @@LINK(Helpers.kt, the shared catalog plugin) for `libs.<alias>` and Foojay toolchains:

```kotlin
pluginManagement { includeBuild("../parent/build-logic") }
plugins { id("org.jbax.shared-catalogs") }

rootProject.name = "reports"
include(":reports-api", ":reports-cli")
```

Run `./gradlew buildNestedBuilds` to build all nested builds together, or pass `-Preactor.nested.builds=false` to skip them. Keep nested subproject names distinct from top-level module names.

For a full 29-module gradle monorepo walkthrough, see @@SECTION_LINK(case-study-resilience4j.md, Case study: migrating resilience4j onto parent).

Next up: @@SECTION_LINK(configuration-and-audits.md, Configuration, module DSL, and workspace audits).
