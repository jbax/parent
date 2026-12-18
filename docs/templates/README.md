# Gradle reactor parent

A shared gradle build setup for multi-module java projects and isolated git worktrees. Put your modules beside `parent/`, keep each module build file to 5-15 lines, and run builds, tests, releases, and docs from one place.

- Auto-discovers sibling modules and configures java, kotlin, groovy, tests, benchmarks, OSGi manifests, signing, and 1-line BOMs from plain property files
- Slices 20-100+ module workspaces into small views that configure and test a few modules in under 400 ms
- Isolates parallel branch work with git worktrees, including standalone @@LINK(bin/view-clone) for any git repo (maven, gradle, rust, go, python, or docs)

@@EMBED(docs/assets/overview-part1.gif, Repositories beside parent become one reactor then focused views parallel clones and one atomic merge)

## Start from zero

Build a working 2-module workspace (`core` and `app`) from an empty folder in five minutes.

### 1. Create a workspace folder and clone `parent`

```bash
mkdir my-workspace && cd my-workspace
git clone https://github.com/jbax/parent.git
```

Your sibling modules will live beside `parent/` inside `my-workspace/`.

### 2. Set workspace identity and a shared dependency

Create `parent/gradle/reactor.local.properties` (gitignored, so you can try this without changing tracked files in `parent/`):

```properties
reactor.name=my-workspace
reactor.group=com.acme
reactor.base.package=com.acme
reactor.test.framework=testng
```

For a permanent workspace, copy the starter files from `parent/templates/` into `parent/gradle/reactor.properties` (see @@SECTION_LINK(configuration-and-audits.md, Configuration files and override order)).

Shared third-party dependencies live in @@LINK(gradle/libs.versions.toml). Add any library you want under `[versions]` and `[libraries]` (for example, `slf4j-api` is already declared there):

```toml
[versions]
slf4j = "2.1.0-alpha1"

[libraries]
slf4j-api = { group = "org.slf4j", name = "slf4j-api", version.ref = "slf4j" }
```

### 3. Create two sibling modules (`core` and `app`)

Run `initializeModule` from `parent/` to create `../core` (a public library) and `../app` (an internal module):

```bash
cd parent
./gradlew initializeModule --mode=OSS --module=core
./gradlew initializeModule --mode=INTERNAL --module=app
```

What `--mode` changes:

- `--mode=OSS`: marks the module as a public open-source library (`org.jbax.publishing-conventions`); versions come from git tags or commit counts (for example `1.0.0` on a tag or `1.0.4` after 4 commits), and the module gets sources/javadoc jars and joins BOMs, release manifests, and remote maven central publishing.
- `--mode=INTERNAL`: marks the module as private/internal (`org.jbax.internal-conventions`); uses a date-based version (`yyyy.MM.dd`, or a fixed `internal-release` value in @@LINK(gradle/release.versions.toml)), skips remote publishing and signing, and stays out of public open-source releases and BOMs.

This creates two ready-to-build folders beside `parent/`:

```text
my-workspace/
  parent/
  core/
    settings.gradle.kts        # rootProject.name = "core"
    build.gradle.kts           # plugins { id("org.jbax.publishing-conventions") }
    src/main/java/module-info.java
    src/test/resources/testng.xml
  app/
    settings.gradle.kts        # rootProject.name = "app"
    build.gradle.kts           # plugins { id("org.jbax.internal-conventions") }
    src/main/java/module-info.java
    src/test/resources/testng.xml
```

### 4. Connect `app` to `core` and a catalog library

Add a class in `../core/src/main/java/com/acme/core/Greeter.java` and export its package in `../core/src/main/java/module-info.java`:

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

In `../app/build.gradle.kts`, declare the sibling dependency on `core` (`implementationModules("core")` or `implementation(project(":core"))`) and pull `slf4j-api` from `libs.versions.toml`:

```kotlin
plugins { id("org.jbax.internal-conventions") }

dependencies {
	implementationModules("core")
	implementation(libs.slf4j.api)
}
```

Add `requires com.acme.core;` and `requires org.slf4j;` to `../app/src/main/java/module-info.java`, then add a small test in `../app/src/test/java/com/acme/app/GreeterTest.java`:

```java
package com.acme.app;

import com.acme.core.Greeter;
import org.testng.Assert;
import org.testng.annotations.Test;

public class GreeterTest {
	@Test
	public void greetsByName() {
		Assert.assertEquals(Greeter.hello("world"), "Hello, world!");
	}
}
```

### 5. Build and test from `parent/`

```bash
cd parent
./gradlew projects
./gradlew :app:test
./gradlew test
```

What happens:
- `./gradlew projects` discovers `:core` and `:app` automatically with no manual `include(...)` lines.
- `./gradlew :app:test` wires the configured JDK and TestNG automatically, compiles `:core` before `:app`, and runs `GreeterTest`.
- `./gradlew test` builds and tests every module in the workspace, failing if any test is skipped or if a test task runs zero tests (add a test in `core`, or set `reactor.test.require-executed=false`).

### 6. Grow from here

Once your 2-module workspace builds, add features as you need them:

- Add a 1-line BOM module (`plugins { id("org.jbax.bom-conventions") }`) that tracks every published sibling automatically: @@SECTION_LINK(configuration-and-audits.md, Module plugins and automatic conventions)
- Slice a large workspace into a smaller IDE view or an isolated git worktree clone (`createView`, `viewClone`, `viewMerge`): @@SECTION_LINK(views-and-worktrees.md, Partial views and isolated git worktrees)
- Publish locally (`./gradlew publishToMavenLocal`) or tag and publish releases (`./gradlew :core:prepareRelease --minor`): @@SECTION_LINK(releases-and-backports.md, Versioning, releases, and publishing)
- Generate verified docs and markdown API catalogs (`./gradlew render-docs`, `./gradlew generateApiCatalog`): @@SECTION_LINK(writing-documentation.md, Live documentation and API catalogs)
- Migrate an existing multi-module gradle, maven, or monorepo codebase: @@SECTION_LINK(migration.md, Migrating existing projects)
- Use standalone @@LINK(bin/view-clone) (or @@LINK(bin/view-clone.cmd) on Windows) for parallel git worktrees in any repository: @@SECTION_LINK(views-and-worktrees.md, Standalone git worktrees for any repo)

## Case study: Resilience4j

The [jbax/case-study-resilience4j](https://github.com/jbax/case-study-resilience4j/tree/case-study-resilience4j) fork ([compare diff](https://github.com/jbax/case-study-resilience4j/compare/87b88b1bcc26f3b89b9804fdf838c0eb42c2158d...92f494378fd6b322c1755bcd2a30f6fc3a02e8ad)) migrates all `29` modules of [resilience4j/resilience4j](https://github.com/resilience4j/resilience4j) (`27` published jars, `1` BOM, `1` internal helper) onto `parent` with full maven, OSGi, and JMH parity. Read the full scorecard, build-file diffs, and reproduction steps in @@SECTION_LINK(case-study-resilience4j.md, Case study: migrating Resilience4j onto parent).

| Metric | Upstream | With `parent` | Result |
|---|---:|---:|---|
| Total build scripts (`29` modules) | `855` LOC | `323` LOC | `-62.2%` |
| Root scripts / shared hooks | `288` LOC / `37` | `0` LOC / `0` | `-100%` |
| `resilience4j-bom` | `80` LOC | `1` LOC | Auto-populated BOM |
| Full test suite | `4m 46s` | `48s` | `3.9x-5.9x` faster (`2,611/2,611` pass, `+74` Micronaut tests fixed) |
| JMH benchmarks (`src/jmh`) | Third-party plugin | Built-in | `5/5` modules (`29` benchmarks) |
| Partial view (`circuitbreaker` + `retry`) | `29` modules (`18s`) | `4/29` modules | Configured in `326 ms` (configuration cache reuse), all `386` tests in `9.95s` |

<details>
<summary>More demos: fast profiles, binary substitution, and JDK backport releases</summary>

Binary jar substitution with `quickcheck`:

@@EMBED(docs/assets/overview-part2.gif, Upstream modules swap for pre-built jars and a quickcheck run returns in under a second)

Backport release flow in a worktree clone:

@@EMBED(docs/assets/backport-release.gif, Backport flow in a worktree clone from a JDK 21 fix to the cleanup of the clone)

</details>

## Documentation

@@TOC(case-study-resilience4j.md, migration.md, configuration-and-audits.md, fast-builds-and-profiles.md, views-and-worktrees.md, releases-and-backports.md, shading-and-jpms.md, quality-and-coupling.md, writing-documentation.md)

This page was generated from @@LINK(docs/templates/README.md) using `./gradlew :render-docs`.
