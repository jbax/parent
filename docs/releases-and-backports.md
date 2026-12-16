# Versioning, releases, backports, and publishing

Version calculation, `prepareRelease` tagging, reproducible `release-dependencies.toml` manifests, `viewFromTag` rebuilds, `-PtargetJdk` backports, PGP signing, and external secrets.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Open-source vs. private modules and version numbers

[VersionFormat.kt](../build-logic/src/main/kotlin/org/jbax/VersionFormat.kt) computes versions from `reactorModule { isOss.set(true) }` (or `org.jbax.publishing-conventions`) in `build.gradle.kts` and `reactor.version.tag-based` in [gradle/reactor.properties](../gradle/reactor.properties).

### Private / internal modules

Modules without `isOss.set(true)` use `internal-release` from [gradle/release.versions.toml](../gradle/release.versions.toml):

- `internal-release = "AUTO"` applies `reactor.version.format.internal` (default `{date:yyyy.MM.dd}`, producing `2026.11.25`)
- Set a literal or custom template directly, such as `2.4.0-SNAPSHOT` or `{date:yyyyMMdd}-{sha}`

### Open-source modules

Mark published libraries with `org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }` in `build.gradle.kts`:

```kotlin
plugins { id("org.jbax.internal-conventions") }

reactorModule {
	isOss.set(true)
}
```

Open-source versioning modes in [gradle/reactor.properties](../gradle/reactor.properties):

1. Commit-count mode (`reactor.version.tag-based=false`): applies `reactor.version.format.revision` (default `{revision}.{distance}`, producing `1.0.14` at 14 commits after a tag, or `1.0.0` on an exact tag). Default `revision` lives in [gradle/release.versions.toml](../gradle/release.versions.toml); override per module with `reactorModule { revision.set("2.0") }`.
2. Tag-based mode (`reactor.version.tag-based=true`): matches git tags against `reactor.release.tag.format` (for example `v{version}` -> `v1.2.0`, or `{module}_jdk{jdk}.{version}` / blank -> `text_jdk27.1.2.0` on java 27 or `text_jdk21.1.2.0` on java 21):
   - Exact matching tag at `HEAD`: `reactor.version.format.tag` (default `{tag}` -> `1.2.0`)
   - Commits after a tag: `reactor.version.format.untagged` (default `{tag}.{distance}` -> `1.2.0.3`)
   - Before any tag: `{tag}` falls back to `reactor.version.initial` (`1.0.0` -> `1.0.0.5`)

Inside a git worktree clone, `reactor.version.qualifier` appends a `yyMMddHHmm` timestamp via `reactor.version.format.qualified` (default `{base}-{qualifier}` -> `1.2.0.3-2611251430`). When `HEAD` sits on an exact matching release tag, [VersionFormat.kt](../build-logic/src/main/kotlin/org/jbax/VersionFormat.kt) suppresses the qualifier automatically (`5.5.0`).

### Customizing version patterns

[VersionFormat.kt](../build-logic/src/main/kotlin/org/jbax/VersionFormat.kt) evaluates templates on demand and fails fast on unknown placeholders:

| Format property | Default |
|---|---|
| `reactor.version.format.revision` | `{revision}.{distance}` |
| `reactor.version.format.tag` | `{tag}` |
| `reactor.version.format.untagged` | `{tag}.{distance}` |
| `reactor.version.format.internal` | `{date:yyyy.MM.dd}` |
| `reactor.version.format.qualified` | `{base}-{qualifier}` |

Git and version placeholders: `{revision}` (`reactorModule { revision.set(...) }` or `release.versions.toml`), `{tag}` (nearest matching git tag or `reactor.version.initial`), `{initial}` (`reactor.version.initial`), `{distance}` (commits since tag or total commits), `{commits}` (total commits), `{sha}` (short hash), and `{branch}` (sanitized branch or `detached`). Build and formatting placeholders: `{jdk}` (target java version, currently 27), `{module}` (module name), `{date}` / `{date:<pattern>}` (`DateTimeFormatter`), `{qualifier}` (`reactor.version.qualifier`), and `{base}` (unqualified version).

Custom examples in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.version.format.untagged={tag}-SNAPSHOT
reactor.version.format.untagged={tag}.{distance}+{sha}
reactor.version.format.revision={revision}.{commits}
reactor.version.format.qualified={base}.{qualifier}
```

Per-module override: `reactorModule { versionFormat.set("{revision}.{date:yyyyMMdd}") }`. Built jars record `Implementation-Title`, `Implementation-Version`, `Build-Time`, and `Build-Number` in `META-INF/MANIFEST.MF`.

## Part 2: Preparing and tagging releases with `prepareRelease`

[prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt) runs configured pre-release tasks, checks git cleanliness, computes the next semantic version, and creates an annotated git tag on a module or root:

```bash
./gradlew :text:prepareRelease --minor --release-dry-run
./gradlew :text:prepareRelease --patch --push
./gradlew :text:prepareRelease --major
./gradlew :text:prepareRelease --release-version=2.0.0
./gradlew :prepareRelease --patch
```

| Flag | Behavior |
|---|---|
| `--patch` | Increment patch (`1.2.0` -> `1.2.1`); default when a matching tag exists and no bump flag is passed |
| `--minor` | Increment minor (`1.2.0` -> `1.3.0`) |
| `--major` | Increment major (`1.2.1` -> `2.0.0`) |
| `--release-version=<X.Y.Z>` | Tag an explicit numeric semantic version (exclusive with bump flags) |
| `--release-dry-run` | Run configured tasks and print planned version and tag without creating a tag |
| `--push` | Push the annotated tag with `git push origin <tag>` |

When no matching tag exists and you omit `--release-version`, omitting a bump flag tags `reactor.version.initial` as-is (`1.0.0`), while `--patch`, `--minor`, and `--major` increment from `reactor.version.initial` (`1.0.1`, `1.1.0`, `2.0.0`).

### Fail-loud configuration contract

Declare all required release properties explicitly in [gradle/reactor.properties](../gradle/reactor.properties) (or `-P`):

```properties
reactor.release.tag.format=v{version}
reactor.version.initial=1.0.0
reactor.release.prepare.tasks=render-docs,test,javadoc
reactor.release.prepare.tasks.root=render-docs
```

`prepareRelease` fails fast if:

- `reactor.release.tag.format` is missing or omits `{version}` (supports `{version}`, `{module}`, `{jdk}`)
- `{jdk}` is used without a positive integer JDK from `-PtargetJdk`, `reactor.target.jdk`, or `libs.versions.java`
- `reactor.version.initial` is missing or non-`X.Y.Z` when no prior tag exists and `--release-version` is unset
- `reactor.release.prepare.tasks` (module) or `reactor.release.prepare.tasks.root` (root) is undeclared or names an unknown task (set blank to run zero tasks)
- invoked from a `shared` or `release-tag` view (run in a `worktree` clone, main reactor, or standalone repo)
- `reactor.deps.binary` is non-empty
- the target is not a git repo, has an active merge/rebase or uncommitted edits, or the tag already exists

If `reactor.release.prepare.tasks*` includes `render-docs`, gradle runs it in `--check` mode automatically.

### How `v{version}` aligns across versioning and publishing

One `reactor.release.tag.format` value drives all three layers:

- Tagging (`prepareRelease`): `v{version}` creates annotated tag `v1.2.0`
- Versioning ([VersionFormat.kt](../build-logic/src/main/kotlin/org/jbax/VersionFormat.kt)): with `reactor.version.tag-based=true`, `{tag}` strips `v` to resolve `1.2.0` (and `1.2.0.3` three commits later)
- Publishing ([PublishingSupport.kt](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt)): with `reactor.publish.require-tag=true`, remote `publish` accepts `HEAD` on `v1.2.0`

For multi-JDK backports from one repository, set `reactor.release.tag.format={module}_jdk{jdk}.{version}` so `text_jdk27.1.2.0` and `text_jdk21.1.2.0` stay distinct.

## Part 3: Reproducible releases

Examples below use `reactor.release.tag.format={module}_jdk{jdk}.{version}` on Java 27 (with `v{version}`, `releaseManifest` emits `v1.2.0` tags instead).

### Step 1: Generate the release manifest

Run [releaseManifest](../build-logic/src/main/kotlin/org/jbax/ReactorRootTasks.kt) from `parent/`:

```bash
./gradlew releaseManifest \
  -Preactor.release.module=text \
  -Preactor.release.version=1.2.0
```

Writes `parent/build/release/text/release-plan.json` (dependency-first order) and `release-dependencies.toml`:

```toml
[release]
module = "text"
version = "1.2.0"
jdk = 27
tag = "text_jdk27.1.2.0"
parent = "481e2a5c9f..."

[dependencies]
base = "base_jdk27.1.2.0"
conversions = "conversions_jdk27.1.2.0"

[test-dependencies]
benchmark = "benchmark_jdk27.1.0.0"
```

### Main dependencies vs. test-only dependencies

- `[dependencies]`: `api`, `implementation`, and `runtimeOnly` project dependencies published in the maven pom. Must be acyclic, git repos, and open-source (`org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }`; pass `-Preactor.release.require-oss=false` for internal releases).
- `[test-dependencies]`: test-only project dependencies (cycles allowed; omitted from published poms). Resolved in order: `-Preactor.release.tags.file=...`, exact `<dep>_jdk<N>.*` tag at `HEAD`, or current `HEAD` commit hash.

Every listed project must exist in the workspace with a `.git` folder.

### Reusing older tags for unchanged dependencies

Pass `-Preactor.release.tags.file=reused.properties` containing `base=base_jdk27.1.1.0`; gradle validates the JDK segment and records the reused tag in `[dependencies]` or `[test-dependencies]`.

### Step 2: Commit the manifest, tag, and verify in an isolated checkout

Commit each module's `release-dependencies.toml` at its repo root, tag each repo, then rebuild strictly from tags with [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt):

```bash
./gradlew viewFromTag --tag=text_jdk27.1.2.0 --slug=verify-text-1.2.0
# For short tags like v5.5.0, pass --module:
./gradlew viewFromTag --tag=v5.5.0 --module=text --slug=verify-text-5.5.0
```

`viewFromTag`:

1. Reads `release-dependencies.toml` directly from the git tag
2. Checks out `parent` at the recorded commit with auto-refresh disabled
3. Checks out `text`, `[dependencies]`, and `[test-dependencies]` at their pinned tags or commits (cloning missing repos from `reactor.scm.url`)
4. Records participant roles (`owner`, `dependency`, `test-dependency`) and tags in `.view.json`
5. Writes `reactor.view.kind=release-tag`, `reactor.target.jdk`, `reactor.version.tag-based=true`, and `reactor.release.tag.format` into `gradle.view.properties`

Inspect, build, publish, and clean up:

```bash
./gradlew viewStatus --view=verify-text-1.2.0
cd build/views/verify-text-1.2.0
./gradlew :text:build
./gradlew :text:publish
cd /path/to/my-workspace/parent
./gradlew viewDestroy --view=verify-text-1.2.0
```

## Part 4: Building and publishing older java versions

Builds compile with the JDK in [gradle/libs.versions.toml](../gradle/libs.versions.toml) (Java 27). Target an older JDK with `-PtargetJdk=21` or `reactor.target.jdk` in [gradle/reactor.properties](../gradle/reactor.properties):

```bash
./gradlew :text:build -PtargetJdk=21
```

When `targetJdk` is below `reactor.baseline.jdk`:

1. `compileJava` passes `--release 21` (keep syntax backports on a `backport/jdk21` branch if needed)
2. [TestingConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/TestingConventionsPlugin.kt) runs `test` on a JDK 21 toolchain (pass `-Preactor.test.use-build-jdk=true` to run tests on the build JDK)
3. `javadoc` stays on the latest build JDK for Java 23+ markdown javadoc (`///`)
4. Published artifacts append `-jdk21` (`text-jdk21`, `text-jdk21-shaded.jar` when `reactorModule { shade.set(true) }` is set), rewrite same-group internal pom dependencies to `*-jdk21`, and disable `.module` metadata (inspect with `./gradlew -PtargetJdk=21 :text:generatePomFileForMavenPublication`)

### End-to-end backport release flow

Prepare and tag a backport (for example `text` `5.5.0` on JDK 17) in a worktree clone, then publish from a detached `viewFromTag` checkout:

```bash
# 1. Create view and worktree clone from parent/
./gradlew createView --module=text
./gradlew viewClone --source-view=text --slug=backport-text-jdk17

# 2. Edit, verify, generate manifest, and commit inside the clone
cd build/views/backport-text-jdk17
./gradlew :text:build -PtargetJdk=17
./gradlew releaseManifest -PtargetJdk=17 -Preactor.release.module=text -Preactor.release.version=5.5.0
git -C modules/text add -A
git -C modules/text commit -m "Backport text 5.5.0 to JDK 17"

# 3. Tag inside the clone (exact tag suppresses the worktree timestamp qualifier)
./gradlew :text:prepareRelease --release-version=5.5.0 -PtargetJdk=17 \
  -Preactor.release.tag.format="{module}_jdk{jdk}.{version}"

# 4. Publish from a detached release-tag view and clean up
cd /path/to/my-workspace/parent
./gradlew viewFromTag --tag=text_jdk17.5.5.0 --slug=release-text-5.5.0-jdk17
cd build/views/release-text-5.5.0-jdk17
./gradlew :text:build :text:publish
cd /path/to/my-workspace/parent
./gradlew viewDestroy --view=release-text-5.5.0-jdk17
./gradlew viewDestroy --view=backport-text-jdk17 --force
```

## Part 5: Publish safety checks, maven central, private servers, and secrets

### Safety checks before publishing

[PublishingSupport.kt](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt) enforces view and git guards before reading secrets or opening network connections, and blocks remote `publish` whenever `reactor.deps.binary` is active:

| View kind | `publishToMavenLocal` | Remote `publish` | `prepareRelease` | Notes |
|---|---|---|---|---|
| `release-tag` (`viewFromTag`) | Allowed | Allowed | Blocked | Runs `reactor.publish.tasks` (default `render-docs` in `--check` mode); requires clean tree, exact tag when `reactor.publish.require-tag=true`, and final version unless `reactor.publish.allow-prerelease=true` |
| `reactor` (main workspace) | Allowed | Allowed by default | Allowed | Controlled by `reactor.publish.require-release-tag-view=false` in [gradle/reactor.properties](../gradle/reactor.properties) and [templates/reactor.properties.common](../templates/reactor.properties.common); set `true` to require `viewFromTag` |
| `worktree` (`viewClone`) | Allowed | Blocked | Allowed | Uses timestamped version on untagged commits and clean tag version on exact tags |
| `shared` (`createView`) | Blocked | Blocked | Blocked | Partial workspace safety guard |

### Publishing to maven central with built-in PGP signing

Configure `reactor.publish.central.url` in [gradle/reactor.properties](../gradle/reactor.properties) (or `-P`):

```properties
reactor.publish.central.url=https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/
```

Run `./gradlew :text:publish`. [PublishingSupport.kt](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt) executes four steps:

1. Verifies clean working tree and exact release tag before reading secrets
2. Enables `reactor.publish.sign` automatically for remote central publishes and signs in memory with `useInMemoryPgpKeys` (override with `reactor.publish.sign=true|false`; `publishToMavenLocal` skips signing)
3. Parses and unlocks `signing.key` with `signing.password` before uploading, redacting secret text (`<redacted>`) on error
4. Uploads `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom`, and `.asc` files with `central.portal.username` and `central.portal.password`

### Publishing backports to a private maven server

Set `reactor.publish.backport.url` in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.publish.backport.url=https://repo.acme.com/releases
```

### Keeping passwords outside git

Store credentials in a `chmod 600` `.properties` file outside any `.git` repository and point `reactor.secrets.file` to it via [ReactorSecrets](../build-logic/src/main/kotlin/org/jbax/PublishingSupport.kt):

```properties
# gradle/reactor.local.properties (gitignored)
reactor.secrets.file=~/secure/reactor/#{env}/credentials.properties
reactor.secrets.env=prod
```

```properties
# credentials.properties
reactor.publish.backport.username=ci-publisher
reactor.publish.backport.password=secret-token
central.portal.username=portal-user
central.portal.password=portal-token
signing.key=-----BEGIN PGP PRIVATE KEY BLOCK-----\n...
signing.password=pgp-passphrase
```

`reactor.secrets.file` supports plain paths, `~/...`, `${ENV_VAR}`, `#{env}`, and `env:VAR_NAME`. `reactor.secrets.env` accepts a plain name, `sys:<prop>`, or `env:<VAR>`. Gradle walks parent directories to reject any path inside a `.git` repository and loads the file only after publish safety checks pass.

## Part 6: Keeping private tests separate, public exports, and CI

Place private test suites in a sibling `<module>-tests` folder with `src/test/java` and `src/test/resources`. [TestingConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/TestingConventionsPlugin.kt) attaches them during test runs while excluding them from published jars. Customize locations with `reactor.test.private.root`, `reactor.test.private.suffix`, or `reactor.test.private.dir.<module>`.

### Exporting a clean public folder

Copy an open-source (`org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }`) module stripped of `src/test`, `.git`, `build/`, `.gradle/`, `.idea/`, `.env`, and `*.secrets.properties` with [publicExport](../build-logic/src/main/kotlin/org/jbax/ReactorRootTasks.kt):

```bash
./gradlew publicExport --module=text --output=/tmp/export/text
```

With `reactor.export.check-docs=true` in [gradle/reactor.properties](../gradle/reactor.properties), `publicExport` runs `render-docs --check` first (set `false` to skip).

### Profile templates and github actions workflows

- Starter configs: [templates/reactor.properties.common](../templates/reactor.properties.common), [templates/reactor.properties.public](../templates/reactor.properties.public), [templates/reactor.properties.private](../templates/reactor.properties.private)
- CI workflows: [templates/github/publish.yml](../templates/github/publish.yml) and [templates/github/publish-backport.yml](../templates/github/publish-backport.yml) read the build JDK from [gradle/libs.versions.toml](../gradle/libs.versions.toml), enable `-Preactor.version.tag-based=true`, write credentials into `$RUNNER_TEMP`, and require repository variable `PARENT_REPOSITORY=<org>/parent`

Next up: [Shading and non-modular dependencies](shading-and-jpms.md#shading-and-non-modular-dependencies).
