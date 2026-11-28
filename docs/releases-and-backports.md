# Versioning, releases, backports, and publishing

During day-to-day, projects connect directly to each other with `project(":core")`, so you never have to bump version numbers just to test a change across two folders. When you're ready to publish a release, you tag each released project in git and save a small `release-dependencies.toml` file listing those exact tags so anyone can rebuild that exact release later on.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Open-source vs. private modules and version numbers

Version numbers are calculated by [versioning-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/versioning-conventions.gradle.kts) based on two things: whether a module sets `ext["isOss"] = true` in its `build.gradle.kts`, and whether `reactor.version.tag-based` is turned on in [gradle/reactor.properties](../gradle/reactor.properties).

### Private / internal modules

By default, any module without `ext["isOss"] = true` is treated as private. Its version comes from `internal-release` in [gradle/release.versions.toml](../gradle/release.versions.toml):

- When `internal-release = "AUTO"`, gradle uses `reactor.version.format.internal`, which defaults to `{date:yyyy.MM.dd}` and gives you `2026.11.25`
- You can also set a fixed version or custom pattern directly, like `internal-release = "2.4.0-SNAPSHOT"` or `internal-release = "{date:yyyyMMdd}-{sha}"`

### Open-source modules

Mark any library you plan to publish in its `build.gradle.kts`:

```kotlin
plugins { id("org.jbax.internal-conventions") }
ext["isOss"] = true
```

Open-source modules have two versioning modes, configured in [gradle/reactor.properties](../gradle/reactor.properties):

1. **Commit-count mode** (`reactor.version.tag-based=false`):
   Uses `reactor.version.format.revision`, which defaults to `{revision}.{distance}`. With `revision = "1.0"` and 14 commits since the last git tag, you get `1.0.14`. On an exact tag it's `1.0.0`, and before any tag exists `{distance}` counts all commits in the repo. The default `revision` lives in [gradle/release.versions.toml](../gradle/release.versions.toml), and a single module can override it with `ext["revision"] = "2.0"` in its `build.gradle.kts`.
2. **Tag-based mode** (`reactor.version.tag-based=true`):
   Release tags match `reactor.release.tag.format` when it is set in [gradle/reactor.properties](../gradle/reactor.properties) - for example `v{version}` matches `v1.2.0`, while `{module}_jdk{jdk}.{version}` (or a blank setting) matches `<module>_jdk<N>.<version>` like `text_jdk27.1.2.0` for java 27 or `text_jdk21.1.2.0` for java 21.
   - When `HEAD` sits right on an exact matching tag like `v1.2.0` or `text_jdk27.1.2.0`, `reactor.version.format.tag` defaults to `{tag}` and gives you `1.2.0`
   - Three commits after that tag, `reactor.version.format.untagged` defaults to `{tag}.{distance}` and gives you `1.2.0.3`, which sorts cleanly after `1.2.0` and before `1.2.1`
   - Before any matching tag exists, `{tag}` falls back to `reactor.version.initial`, like `1.0.0`, so 5 commits produce `1.0.0.5`

Inside a git worktree clone, `reactor.version.qualifier` adds a `yyMMddHHmm` timestamp automatically through `reactor.version.format.qualified`, defaulting to `{base}-{qualifier}` and producing `1.2.0.3-2611251430`. That keeps local clone builds from colliding with your main builds. Once `HEAD` inside a worktree clone sits on an exact matching release tag (for example after tagging a backport with `prepareRelease`), [versioning-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/versioning-conventions.gradle.kts) suppresses the worktree timestamp qualifier automatically so `project.version` resolves cleanly (like `5.5.0` instead of `5.5.0-2611271420`).

### Customizing version patterns

All five templates are evaluated on demand by [VersionFormat.kt](../build-logic/src/main/kotlin/org/jbax/VersionFormat.kt). Git only runs when a pattern uses a git placeholder, and if you misspell a placeholder name the build fails right away:

- `reactor.version.format.revision` - default `{revision}.{distance}`
- `reactor.version.format.tag` - default `{tag}`
- `reactor.version.format.untagged` - default `{tag}.{distance}`
- `reactor.version.format.internal` - default `{date:yyyy.MM.dd}`
- `reactor.version.format.qualified` - default `{base}-{qualifier}`

Here are the placeholders you can use:

- `{revision}` - module `ext["revision"]` or `revision` from [gradle/release.versions.toml](../gradle/release.versions.toml)
- `{tag}` - version read from the exact or nearest matching git tag, falling back to `reactor.version.initial`
- `{initial}` - `reactor.version.initial`
- `{distance}` - commits since the last matching tag, or total commits before any tag exists
- `{commits}` - total commits in the repository
- `{sha}` - short git commit hash
- `{branch}` - cleaned git branch name, or `detached` on a detached `HEAD`
- `{jdk}` - target java version number, currently 27 or an older target like 21
- `{module}` - gradle module name
- `{date}` or `{date:<pattern>}` - current date or time using a Java `DateTimeFormatter` pattern like `{date:yyyyMMdd}`
- `{qualifier}` - `reactor.version.qualifier`
- `{base}` - base version before adding a qualifier, used inside `reactor.version.format.qualified`

A few custom examples you can drop into [gradle/reactor.properties](../gradle/reactor.properties):

```properties
# use maven SNAPSHOT versions between release tags:
reactor.version.format.untagged={tag}-SNAPSHOT

# append commit count and short git hash:
reactor.version.format.untagged={tag}.{distance}+{sha}

# count total commits instead of commits since the last tag:
reactor.version.format.revision={revision}.{commits}

# use a dot instead of a hyphen for clone timestamps:
reactor.version.format.qualified={base}.{qualifier}
```

A single module can also set its own pattern in `build.gradle.kts` with `ext["versionFormat"] = "{revision}.{date:yyyyMMdd}"`.

Every built jar also writes `Implementation-Title`, `Implementation-Version`, `Build-Time`, and `Build-Number` into its `META-INF/MANIFEST.MF`.

## Part 2: Preparing and tagging releases with `prepareRelease`

When you're ready to cut a release tag for a single library or for `parent` itself, use [prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt). It runs the pre-release tasks you configured, checks that git is clean, calculates the next semantic version, and creates an annotated git tag.

### CLI options

Run `prepareRelease` on a module (`./gradlew :text:prepareRelease ...`) or on the root repo (`./gradlew :prepareRelease ...`):

```bash
# Preview the next version and tag without creating a git tag (still runs configured tasks):
./gradlew :text:prepareRelease --minor --release-dry-run

# Tag the next patch release (1.2.0 -> 1.2.1) and push the tag to origin:
./gradlew :text:prepareRelease --patch --push

# Tag the next major release (1.2.1 -> 2.0.0):
./gradlew :text:prepareRelease --major

# Tag an explicit semantic version:
./gradlew :text:prepareRelease --release-version=2.0.0

# Tag the root parent repository:
./gradlew :prepareRelease --patch
```

| Flag | What it does |
|---|---|
| `--patch` | Increment patch segment (`1.2.0` -> `1.2.1`). Also the default when a matching tag already exists and no bump flag is passed. |
| `--minor` | Increment minor segment (`1.2.0` -> `1.3.0`). |
| `--major` | Increment major segment (`1.2.0` -> `2.0.0`). |
| `--release-version=<X.Y.Z>` | Tag an explicit numeric semantic version (cannot be combined with `--major`, `--minor`, or `--patch`). |
| `--release-dry-run` | Run all configured tasks and print the planned version and tag without creating a git tag. |
| `--push` | Push the newly created annotated tag to `origin` (`git push origin <tag>`). |

When no matching release tag exists yet and you don't pass `--release-version`:

- Without a bump flag, `prepareRelease` tags `reactor.version.initial` as-is (for example `1.0.0`)
- Passing `--patch`, `--minor`, or `--major` increments from `reactor.version.initial` (`1.0.1`, `1.1.0`, or `2.0.0`)

### Fail-loud configuration contract

`prepareRelease` never guesses missing release settings or silently runs hidden tasks. Every required setting must be declared explicitly in [gradle/reactor.properties](../gradle/reactor.properties) (or passed with `-P...`):

```properties
# Tag template (required; must contain {version}; supports {version}, {module}, {jdk}):
reactor.release.tag.format=v{version}

# Starting version used when no matching release tag exists yet:
reactor.version.initial=1.0.0

# Module tasks executed before tagging (set blank to run no tasks):
reactor.release.prepare.tasks=render-docs,test,javadoc

# Root tasks executed by :prepareRelease before tagging (set blank to run no tasks):
reactor.release.prepare.tasks.root=render-docs
```

`prepareRelease` fails immediately with an actionable message if:

- `reactor.release.tag.format` is missing or omits `{version}`
- `reactor.release.tag.format` uses `{jdk}` and no positive integer target JDK is configured via `-PtargetJdk=<N>`, `reactor.target.jdk`, or `libs.versions.java`
- `reactor.version.initial` is missing or not a numeric `X.Y.Z` version when no matching tag exists yet (and `--release-version` was not passed)
- `reactor.release.prepare.tasks` (for modules) or `reactor.release.prepare.tasks.root` (for root) is not declared at all, or names a task that doesn't exist on that project. If you intentionally want zero pre-release tasks, declare the key blank (`reactor.release.prepare.tasks=`)
- you run `prepareRelease` from a `shared` or `release-tag` view (run it in a `worktree` clone, the main reactor, or a standalone repository instead)
- `reactor.deps.binary` is non-empty (clear it so releases are always verified against live source)
- the folder isn't a git repo, has an active merge/rebase, has uncommitted edits, or the target tag already exists

Whenever `render-docs` appears in `reactor.release.prepare.tasks` or `reactor.release.prepare.tasks.root`, gradle automatically runs it in `--check` mode so stale docs block the tag.

### How `v{version}` aligns across versioning and publishing

The same `reactor.release.tag.format` setting drives all three layers consistently:

- **Tagging (`prepareRelease`):** with `reactor.release.tag.format=v{version}`, running `./gradlew :text:prepareRelease --minor` after `v1.1.0` creates annotated tag `v1.2.0`
- **Versioning ([versioning-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/versioning-conventions.gradle.kts)):** when `reactor.version.tag-based=true`, `{tag}` strips the `v` prefix from `v1.2.0` and resolves version `1.2.0` (and `1.2.0.3` three commits later)
- **Publishing ([publishing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/publishing-conventions.gradle.kts)):** when `reactor.publish.require-tag=true`, remote `publish` accepts `HEAD` sitting on exact tag `v1.2.0`

If you publish multi-JDK backports from the same repository and need separate tags per JDK, set `reactor.release.tag.format={module}_jdk{jdk}.{version}` so tags like `text_jdk27.1.2.0` and `text_jdk21.1.2.0` never collide.

## Part 3: Reproducible releases

Suppose `:text` depends on `:base` and `:conversions`, and you're ready to release version `1.2.0` for Java 27. The examples below assume `reactor.release.tag.format={module}_jdk{jdk}.{version}` (multi-JDK release tags); with the default `reactor.release.tag.format=v{version}`, `releaseManifest` emits `tag = "v1.2.0"` and `base = "v1.2.0"` instead.

### Step 1: Generate the release manifest

Run [releaseManifest](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts) from `parent/`:

```bash
./gradlew releaseManifest \
  -Preactor.release.module=text \
  -Preactor.release.version=1.2.0
```

Gradle writes two files under `parent/build/release/text/`:

- `release-plan.json` - the list of projects and the dependency-first release order
- `release-dependencies.toml` - the exact tags and commits needed to rebuild this release later:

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

`releaseManifest` separates the libraries needed to **run** your code from extra projects only needed to **test** your code:

- `[dependencies]`: every `api`, `implementation`, and `runtimeOnly` project dependency. These are the ones published in your maven pom file. `releaseManifest` makes sure there are no circular loops here, that every project is a git repo, and that every project sets `ext["isOss"] = true`. Pass `-Preactor.release.require-oss=false` if you're releasing an internal project.
- `[test-dependencies]`: projects used only inside tests, like `:benchmark`. These stay out of the published maven pom, and circular test references are totally fine: `:text`'s tests can use `:benchmark` even when `:benchmark` depends on `:core` and `:text`. Saving their exact tag or commit hash means rebuilding the release later can still compile and run the full test suite.

For each project under `[test-dependencies]`, `releaseManifest` picks:

1. an explicit tag from `-Preactor.release.tags.file=...` if you gave one, otherwise
2. an exact `<dep>_jdk<N>.*` tag on `HEAD` if one exists, otherwise
3. the project's current `HEAD` commit hash

Every project listed in either section has to exist in the workspace and have a `.git` folder.

### Reusing older tags for unchanged dependencies

If `:base` hasn't changed since `base_jdk27.1.1.0`, create a tiny properties file:

```properties
base=base_jdk27.1.1.0
```

Pass `-Preactor.release.tags.file=reused.properties` to `releaseManifest`. Gradle checks that the tag matches the target Java version and writes `base = "base_jdk27.1.1.0"` into `release-dependencies.toml`, working for both `[dependencies]` and `[test-dependencies]`.

### Step 2: Commit the manifest, tag, and verify in an isolated checkout

Copy each module's `release-dependencies.toml` into its repository root, commit it, and tag each repo: `base_jdk27.1.2.0`, `conversions_jdk27.1.2.0`, and `text_jdk27.1.2.0`.

Before uploading anything, prove the release builds and passes tests cleanly from those exact tags using [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt):

```bash
./gradlew viewFromTag --tag=text_jdk27.1.2.0 --slug=verify-text-1.2.0
```

If your release tag uses a shorter format such as `v5.5.0` instead of `<module>_jdk<N>.<version>`, pass `--module=<name>` so `viewFromTag` knows which repository owns the tag:

```bash
./gradlew viewFromTag --tag=v5.5.0 --module=text --slug=verify-text-5.5.0
```

Here's what `viewFromTag` does:

1. Reads `release-dependencies.toml` straight from the git tag (including `jdk` and `version` when `--module` is used for a non-`<module>_jdk<N>.<version>` tag)
2. Checks out `parent` at the exact commit saved in `release-dependencies.toml`, with auto-refresh turned off so future edits to `parent` can't change how an old release builds
3. Checks out `text`, every project in `[dependencies]`, and every project in `[test-dependencies]` at their exact saved tags or commits. If a repo is missing locally, it clones it from `reactor.scm.url`
4. Records each project's role (`owner`, `dependency`, or `test-dependency`) and exact tag in `.view.json`
5. Sets `reactor.view.kind=release-tag`, `reactor.target.jdk`, `reactor.version.tag-based=true`, and the matching `reactor.release.tag.format` in `gradle.view.properties`

Check the checked-out tags with `viewStatus`:

```bash
./gradlew viewStatus --view=verify-text-1.2.0
```

```text
View:        verify-text-1.2.0
Directory:   /path/to/my-workspace/parent/build/views/verify-text-1.2.0
Kind:        release-tag
Mode:        release
Tag:         text_jdk27.1.2.0
Plan hash:   unknown
Participant: base [module, dependency] tag=base_jdk27.1.2.0 HEAD dirty=false ahead=0 behind=0
Participant: conversions [module, dependency] tag=conversions_jdk27.1.2.0 HEAD dirty=false ahead=0 behind=0
Participant: text [module, owner] tag=text_jdk27.1.2.0 HEAD dirty=false ahead=0 behind=0
Participant: benchmark [module, test-dependency] tag=benchmark_jdk27.1.0.0 HEAD dirty=false ahead=0 behind=0
```

Now jump into that folder, run the full build and tests, and publish when everything passes:

```bash
cd build/views/verify-text-1.2.0   # or <reactor.views.root>/verify-text-1.2.0
./gradlew :text:build
./gradlew :text:publish
```

When you're done, delete the temporary checkout:

```bash
cd /path/to/my-workspace/parent
./gradlew viewDestroy --view=verify-text-1.2.0
```

## Part 4: Building and publishing older java versions

The build always compiles with the latest JDK configured in [gradle/libs.versions.toml](../gradle/libs.versions.toml), currently Java 27. To build a **backport** that runs on an older java version like java 21, just pass `-PtargetJdk=21` or set `reactor.target.jdk` in [gradle/reactor.properties](../gradle/reactor.properties):

```bash
./gradlew :text:build -PtargetJdk=21
```

When `targetJdk` is older than `libs.versions.java`, the build handles four things automatically:

1. `compileJava` passes `--release 21` to the java 27 compiler, making sure the output runs on java 21 and only calls java 21 standard library methods. If source code needs syntax changes for java 21, keep those on a `backport/jdk21` branch in that project's repo.
2. [testing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/testing-conventions.gradle.kts) launches `test` using a JDK 21 installation, downloading one via gradle's toolchain resolver if needed. If a test needs the newer build JDK instead, pass `-Preactor.test.use-build-jdk=true`.
3. `javadoc` always uses the latest JDK even during a java 21 build, since Java 23+ markdown javadoc (`///`) needs a modern `javadoc` tool
4. Separate maven names are generated automatically - inspect the pom file with:
   ```bash
   ./gradlew -PtargetJdk=21 :text:generatePomFileForMavenPublication
   ```
   - The artifact name becomes `text-jdk21` instead of `text`
   - Internal dependencies in the same maven group are automatically rewritten from `base` to `base-jdk21`
   - Gradle `.module` metadata is disabled for backports so consumers read the rewritten pom file
   - Shaded jars when `ext["shade"] = true` also get the suffix, producing `text-jdk21-shaded.jar`, so java 21 and latest jars sit side by side without overwriting each other

### End-to-end backport release flow

You can prepare and tag a backport (say `text` `5.5.0` for JDK 17) inside an isolated worktree clone without touching your main workspace, then publish strictly from a detached `viewFromTag` checkout:

1. Create a shared view and worktree clone from `parent/`:
   ```bash
   ./gradlew createView --module=text
   ./gradlew viewClone --source-view=text --slug=backport-text-jdk17
   ```
2. Move into the clone, adjust any older-JDK code, test with `-PtargetJdk=17`, and commit both your source edits and `release-dependencies.toml` (generated with `releaseManifest -PtargetJdk=17 -Preactor.release.module=text -Preactor.release.version=5.5.0`):
   ```bash
   cd build/views/backport-text-jdk17
   ./gradlew :text:build -PtargetJdk=17
   git -C modules/text add -A
   git -C modules/text commit -m "Backport text 5.5.0 to JDK 17"
   ```
3. Tag the release right inside the worktree clone using `prepareRelease`:
   ```bash
   ./gradlew :text:prepareRelease --release-version=5.5.0 -PtargetJdk=17 \
     -Preactor.release.tag.format="{module}_jdk{jdk}.{version}"
   ```
   Because `HEAD` now sits on exact tag `text_jdk17.5.5.0`, the clone's timestamp suffix is suppressed automatically and `project.version` resolves cleanly as `5.5.0`. Remote `publish` stays blocked inside the worktree clone by design.
4. Back in `parent/`, create a clean detached `release-tag` view from the tag, run the build, and publish from there:
   ```bash
   cd /path/to/my-workspace/parent
   ./gradlew viewFromTag --tag=text_jdk17.5.5.0 --slug=release-text-5.5.0-jdk17
   # Or, if you tagged with v{version}:
   # ./gradlew viewFromTag --tag=v5.5.0 --module=text --slug=release-text-5.5.0-jdk17

   cd build/views/release-text-5.5.0-jdk17
   ./gradlew :text:build
   ./gradlew :text:publish
   ```
5. Remove the temporary views once published:
   ```bash
   cd /path/to/my-workspace/parent
   ./gradlew viewDestroy --view=release-text-5.5.0-jdk17
   ./gradlew viewDestroy --view=backport-text-jdk17 --force
   ```

## Part 5: Publish safety checks, maven central, private servers, and secrets

### Safety checks before publishing

[publishing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/publishing-conventions.gradle.kts) runs safety checks before reading any passwords or opening a network connection (and refuses remote `publish` whenever `reactor.deps.binary` is active):

- Detached release checkouts (`release-tag`, created by `viewFromTag`): `publishToMavenLocal` and remote `publish` are both allowed. Remote `publish` runs every task listed in `reactor.publish.tasks` (default `render-docs`, which runs in `--check` mode automatically; leave blank to skip), requires no uncommitted git files, requires an exact release tag matching `reactor.release.tag.format` (or `<module>_jdk<N>.*` when blank) at `HEAD` when `reactor.publish.require-tag=true`, and requires a final version without a prerelease hyphen unless `reactor.publish.allow-prerelease=true`.
- Main workspace (`reactor`): `publishToMavenLocal` always works, and remote `publish` works directly by default (`reactor.publish.require-release-tag-view=false` in [gradle/reactor.properties](../gradle/reactor.properties) and [templates/reactor.properties.common](../templates/reactor.properties.common)). Multi-repo release trains that want every remote release built strictly from pinned tags can set `reactor.publish.require-release-tag-view=true` to require detached `viewFromTag` (`release-tag`) views.
- Worktree clones (`worktree`): `publishToMavenLocal` works (using the clone's timestamped version on untagged commits, or the clean tag version when `HEAD` sits on an exact tag) and `prepareRelease` works for tagging backports; remote `publish` is always blocked.
- Shared views (`shared`): `publishToMavenLocal`, remote `publish`, and `prepareRelease` are all blocked.

### Publishing to maven central with built-in PGP signing

Maven central requires every uploaded file - `.jar`, `.pom`, sources, and javadoc - to have a matching `.asc` cryptographic signature file created with PGP.

Set `reactor.publish.central.url` in [gradle/reactor.properties](../gradle/reactor.properties), or pass `-Preactor.publish.central.url=...` in CI:

```properties
reactor.publish.central.url=https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/
```

Put your maven central credentials and ASCII-armored PGP private key in your external secrets file below, then publish a tagged release:

```bash
./gradlew :text:publish
```

Here's what [publishing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/publishing-conventions.gradle.kts) does step by step:

1. Checks git first: makes sure the working tree is clean and sits on the exact `text_jdk27.1.2.0` tag before touching any secrets
2. Signs in java memory automatically: when `reactor.publish.central.url` is set on a remote publish, `reactor.publish.sign` turns on automatically and signs files in memory using gradle's `useInMemoryPgpKeys`, with no separate `gpg` tool needed. Set `reactor.publish.sign=true` or `false` if you want to override it. Local `publishToMavenLocal` skips signing automatically so local builds stay fast.
3. Checks your key before uploading: before making any HTTP request, gradle parses `signing.key` and unlocks it with `signing.password`. If the key or passphrase is wrong, the build stops immediately and replaces any secret text with `<redacted>`:
   ```text
   Refusing to publish 'text': invalid PGP signing key or passphrase (Unable to read secret key <redacted>).
   ```
4. Uploads signed files: uploads `text-1.2.0.jar`, `text-1.2.0-sources.jar`, `text-1.2.0-javadoc.jar`, `text-1.2.0.pom`, and their `.asc` signature files using `central.portal.username` and `central.portal.password`

### Publishing backports to a private maven server

To upload older-java builds to a private maven repository (such as nexus, artifactory, or a self-hosted server), set `reactor.publish.backport.url` in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.publish.backport.url=https://repo.acme.com/releases
```

### Keeping passwords outside git

Never commit passwords or keys into a git repository. Put them in one `.properties` file located **outside every git folder** and point `reactor.secrets.file` to it via [ReactorSecrets.kt](../build-logic/src/main/kotlin/org/jbax/ReactorSecrets.kt):

```properties
# in gradle/reactor.local.properties (gitignored):
reactor.secrets.file=~/secure/reactor/#{env}/credentials.properties
reactor.secrets.env=prod
```

With `reactor.secrets.env=prod`, gradle reads `/Users/you/secure/reactor/prod/credentials.properties`, walks every parent folder to make sure it isn't inside any `.git` repository, and only reads the file after every publish safety check passes.

Example credentials file with `chmod 600` permissions:

```properties
# private backport server login:
reactor.publish.backport.username=ci-publisher
reactor.publish.backport.password=secret-token

# maven central login and PGP signing key:
central.portal.username=portal-user
central.portal.password=portal-token
signing.key=-----BEGIN PGP PRIVATE KEY BLOCK-----\n...
signing.password=pgp-passphrase
```

`reactor.secrets.file` accepts plain paths, `~/...`, `${ENV_VAR}`, `#{env}`, and `env:VAR_NAME`, where the environment variable holds the file path. `reactor.secrets.env` accepts a plain name like `prod`, a JVM property like `sys:deploy.env`, or an environment variable like `env:DEPLOY_ENV`.

## Part 6: Keeping private tests separate, public exports, and CI

If you publish an open-source library while keeping a larger private test or benchmark suite in a separate private repository, put those tests in a sibling folder named `<module>-tests` with just `src/test` inside it:

```text
my-workspace/
  parent/
  text/                     # public repo (src/main + optional basic tests)
  text-tests/               # private repo (src/test/java + src/test/resources)
```

[testing-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/testing-conventions.gradle.kts) finds sibling `<module>-tests` folders automatically and includes their `src/test/java` and `src/test/resources` when running tests, without ever packaging them into published jars. If you store them elsewhere, customize `reactor.test.private.root`, `reactor.test.private.suffix`, or `reactor.test.private.dir.text=...`.

### Exporting a clean public folder

To copy an `ext["isOss"] = true` module into a clean folder stripped of `src/test`, `.git`, `build/`, `.gradle/`, `.idea/`, `.env`, and `*.secrets.properties`, run [publicExport](../build-logic/src/main/kotlin/org/jbax/PublicExportTask.kt):

```bash
./gradlew publicExport --module=text --output=/tmp/export/text
```

When `reactor.export.check-docs=true` in [gradle/reactor.properties](../gradle/reactor.properties), `publicExport` runs `render-docs --check` first so stale or unrendered docs stop the export before any files are copied. Set `reactor.export.check-docs=false` to skip the check.

### Profile templates and github actions workflows

- Starter configuration files live in [templates/reactor.properties.common](../templates/reactor.properties.common), [templates/reactor.properties.public](../templates/reactor.properties.public), and [templates/reactor.properties.private](../templates/reactor.properties.private)
- Ready-to-use github actions workflows live in [templates/github/publish.yml](../templates/github/publish.yml) and [templates/github/publish-backport.yml](../templates/github/publish-backport.yml). Both read the build Java version directly from [gradle/libs.versions.toml](../gradle/libs.versions.toml) and enable `-Preactor.version.tag-based=true`, so you only update the JDK version in one place. Credentials are written into `$RUNNER_TEMP` outside the git checkout. Just set the github repository variable `PARENT_REPOSITORY` to `<your-org>/parent`.

Next up: [Shading and non-modular dependencies](shading-and-jpms.md#shading-and-non-modular-dependencies).
