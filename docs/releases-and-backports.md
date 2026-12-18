# Versioning, releases, and publishing

Compute module versions automatically from git history or tags, tag releases safely, rebuild releases strictly from tags, publish older JDK backports, and sign maven central uploads without putting passwords in git.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## How module versions are calculated

Problem: you want version numbers to update automatically without editing `build.gradle.kts` on every commit or release.

Properties in [gradle/reactor.properties](../gradle/reactor.properties) and [gradle/release.versions.toml](../gradle/release.versions.toml):

- **Private / internal modules** (`org.jbax.internal-conventions` without `isOss = true`): use `internal-release` in [gradle/release.versions.toml](../gradle/release.versions.toml). `"AUTO"` applies `reactor.version.format.internal` (default `{date:yyyy.MM.dd}`, producing `2026.11.25`), or set a literal/template like `2.4.0-SNAPSHOT` or `{date:yyyyMMdd}-{sha}`.
- **Open-source modules** (`org.jbax.publishing-conventions` or `reactorModule { isOss.set(true) }`):
  - `reactor.version.tag-based=false`: uses `reactor.version.format.revision` (default `{revision}.{distance}` -> `1.0.14` at 14 commits after a tag, or `1.0.0` on an exact tag). Set default `revision` in `release.versions.toml` or per module via `reactorModule { revision.set("2.0") }`.
  - `reactor.version.tag-based=true`: matches git tags against `reactor.release.tag.format` (for example `v{version}` -> `v1.2.0`, or `{module}_jdk{jdk}.{version}` -> `text_jdk27.1.2.0`):
    - Exact tag at `HEAD`: `reactor.version.format.tag` (`{tag}` -> `1.2.0`)
    - Commits after a tag: `reactor.version.format.untagged` (`{tag}.{distance}` -> `1.2.0.3`)
    - Before any tag: falls back to `reactor.version.initial` (`1.0.0` -> `1.0.0.5`)
- **Worktree clones**: appends a `yyMMddHHmm` timestamp via `reactor.version.format.qualified` (`{base}-{qualifier}` -> `1.2.0.3-2611251430`), automatically suppressed when `HEAD` sits on an exact release tag (`5.5.0`).

### Customizing version templates

| Format property | Default |
|---|---|
| `reactor.version.format.revision` | `{revision}.{distance}` |
| `reactor.version.format.tag` | `{tag}` |
| `reactor.version.format.untagged` | `{tag}.{distance}` |
| `reactor.version.format.internal` | `{date:yyyy.MM.dd}` |
| `reactor.version.format.qualified` | `{base}-{qualifier}` |

Supported placeholders (unknown placeholders fail fast): `{revision}`, `{tag}`, `{initial}`, `{distance}`, `{commits}`, `{sha}`, `{branch}`, `{jdk}` (currently 27), `{module}`, `{date}` / `{date:<pattern>}`, `{qualifier}`, and `{base}`.

Example custom formats in `gradle/reactor.properties` (or per module with `reactorModule { versionFormat.set("{revision}.{date:yyyyMMdd}") }`):

```properties
reactor.version.format.untagged={tag}-SNAPSHOT
reactor.version.format.untagged={tag}.{distance}+{sha}
reactor.version.format.revision={revision}.{commits}
reactor.version.format.qualified={base}.{qualifier}
```

What happens: every built jar writes `Implementation-Title`, `Implementation-Version`, `Build-Time`, and `Build-Number` into `META-INF/MANIFEST.MF`.

## Tagging a release

Problem: you want one command that checks docs, tests, javadoc, and git cleanliness, picks the next semantic version, and creates an annotated git tag.

Required properties in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.release.tag.format=v{version}
reactor.version.initial=1.0.0
reactor.release.prepare.tasks=render-docs,test,javadoc
reactor.release.prepare.tasks.root=render-docs
```

Examples:

```bash
./gradlew :text:prepareRelease --minor --release-dry-run
./gradlew :text:prepareRelease --patch --push
./gradlew :text:prepareRelease --major
./gradlew :text:prepareRelease --release-version=2.0.0
./gradlew :prepareRelease --patch
```

| Flag | Behavior |
|---|---|
| `--patch` | Bump patch (`1.2.0` -> `1.2.1`); default when a matching tag exists |
| `--minor` | Bump minor (`1.2.0` -> `1.3.0`) |
| `--major` | Bump major (`1.2.1` -> `2.0.0`) |
| `--release-version=<X.Y.Z>` | Tag an explicit version (cannot combine with bump flags) |
| `--release-dry-run` | Run checks and print planned version and tag without tagging |
| `--push` | Run `git push origin <tag>` after creating the tag |

When no tag exists yet and you omit `--release-version`, omitting a bump flag tags `reactor.version.initial` as-is (`1.0.0`), while `--patch`/`--minor`/`--major` bump from it (`1.0.1`, `1.1.0`, `2.0.0`).

What happens:
- Runs all configured `reactor.release.prepare.tasks` (running `render-docs` in `--check` mode automatically; set blank to skip tasks).
- Fails fast if any required release property is missing, if `reactor.deps.binary` is active, if run from a `shared` or `release-tag` view, if the git tree is dirty or rebasing, or if the tag already exists.
- The single `reactor.release.tag.format` setting aligns tagging (`prepareRelease`), tag-based versions (`reactor.version.tag-based=true`), and publish tag checks (`reactor.publish.require-tag=true`). For multi-JDK backports in one repo, set `reactor.release.tag.format={module}_jdk{jdk}.{version}` so `text_jdk27.1.2.0` and `text_jdk21.1.2.0` never collide.

## Reproducible release manifests and tag rebuilds

Problem: a multi-repo library depends on sibling repos (`base`, `conversions`) and you want to rebuild and publish an exact historical release strictly from git tags.

Tasks and properties:
- `releaseManifest -Preactor.release.module=<mod> -Preactor.release.version=<ver>` (optional `-Preactor.release.tags.file=reused.properties` to reuse older tags for unchanged dependencies; pass `-Preactor.release.require-oss=false` for internal releases)
- `viewFromTag --tag=<tag> --slug=<name>` (pass `--module=<mod>` for short tags like `v5.5.0`)

Example (using `reactor.release.tag.format={module}_jdk{jdk}.{version}` on Java 27):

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

- `[dependencies]` lists published `api`/`implementation`/`runtimeOnly` siblings (must be acyclic, git repos, and open-source).
- `[test-dependencies]` lists test-only siblings (cycles allowed; omitted from published poms), resolved from `--tags-file`, an exact matching tag at `HEAD`, or the `HEAD` commit hash.

Commit `release-dependencies.toml` at each module's root, tag each repo, then rebuild and publish strictly from tags:

```bash
./gradlew viewFromTag --tag=text_jdk27.1.2.0 --slug=verify-text-1.2.0
./gradlew viewStatus --view=verify-text-1.2.0
cd build/views/verify-text-1.2.0
./gradlew :text:build
./gradlew :text:publish
cd /path/to/my-workspace/parent
./gradlew viewDestroy --view=verify-text-1.2.0
```

What happens: `viewFromTag` reads `release-dependencies.toml` straight from the git tag, checks out `parent` and every dependency at its exact pinned commit/tag (cloning missing repos from `reactor.scm.url`), marks the view `kind=release-tag`, and locks tag-based versioning and JDK settings for the rebuild.

## Backporting to older java versions

Problem: your main code builds on Java 27, and you want to ship a compatible `-jdk21` or `-jdk17` artifact from the same setup.

Property: pass `-PtargetJdk=21` (or set `reactor.target.jdk=21` in `gradle/reactor.properties`).

Example:

```bash
./gradlew :text:build -PtargetJdk=21
```

What happens when `targetJdk` is below `reactor.baseline.jdk`:
1. `compileJava` compiles with `--release 21`.
2. Tests run on a JDK 21 toolchain (pass `-Preactor.test.use-build-jdk=true` to run tests on the build JDK instead).
3. `javadoc` stays on the latest build JDK so Java 23+ markdown javadoc (`///`) still works.
4. Published artifacts append `-jdk21` (`text-jdk21`, `text-jdk21-shaded.jar`), rewrite same-group pom dependencies to `*-jdk21`, and disable `.module` metadata (verify with `./gradlew -PtargetJdk=21 :text:generatePomFileForMavenPublication`).

### End-to-end backport flow in a worktree clone

```bash
# 1. Create a view and worktree clone from parent/
./gradlew createView --module=text
./gradlew viewClone --source-view=text --slug=backport-text-jdk17

# 2. Build, generate manifest, and commit inside the clone
cd build/views/backport-text-jdk17
./gradlew :text:build -PtargetJdk=17
./gradlew releaseManifest -PtargetJdk=17 -Preactor.release.module=text -Preactor.release.version=5.5.0
git -C modules/text add -A
git -C modules/text commit -m "Backport text 5.5.0 to JDK 17"

# 3. Tag inside the clone (an exact tag drops the worktree timestamp)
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

## Publishing to maven central and private servers

Problem: you want maven central or private-repo uploads to verify git state, check docs, sign artifacts in memory, and block accidental releases from partial views or binary-substituted builds.

### View and git safety guards

Safety checks run before reading any secrets or opening network connections, and remote `publish` always fails when `reactor.deps.binary` is active:

| View kind | `publishToMavenLocal` | Remote `publish` | `prepareRelease` | Notes |
|---|---|---|---|---|
| `release-tag` (`viewFromTag`) | Allowed | Allowed | Blocked | Runs `reactor.publish.tasks` (default `render-docs` in `--check` mode); requires clean tree, exact tag when `reactor.publish.require-tag=true`, and non-prerelease version unless `reactor.publish.allow-prerelease=true` |
| `reactor` (main workspace) | Allowed | Allowed by default | Allowed | Set `reactor.publish.require-release-tag-view=true` to require `viewFromTag` for remote publish |
| `worktree` (`viewClone`) | Allowed | Blocked | Allowed | Timestamped versions on untagged commits; clean version on exact tags |
| `shared` (`createView`) | Blocked | Blocked | Blocked | Partial workspace guard |

### Maven central with in-memory PGP signing

Property in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.publish.central.url=https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/
```

Run:

```bash
./gradlew :text:publish
```

What happens:
1. Checks clean git state and exact release tag before reading secrets.
2. Enables in-memory PGP signing automatically (`reactor.publish.sign` defaults to `true` when `central.url` is set; `publishToMavenLocal` skips signing).
3. Unlocks `signing.key` with `signing.password` before upload (redacting secrets on error).
4. Uploads `.jar`, `-sources.jar`, `-javadoc.jar`, `.pom`, and `.asc` files using `central.portal.username` and `central.portal.password`.

### Private maven server for backports

Property in [gradle/reactor.properties](../gradle/reactor.properties):

```properties
reactor.publish.backport.url=https://repo.acme.com/releases
```

(For local test servers only, `reactor.publish.backport.allow-insecure=true` or `reactor.publish.central.allow-insecure=true` permits plain HTTP.)

## Keeping passwords outside git

Problem: you need signing keys and repository tokens available to gradle without risking committing them to any git repo.

Properties in gitignored `gradle/reactor.local.properties`:

```properties
reactor.secrets.file=~/secure/reactor/#{env}/credentials.properties
reactor.secrets.env=prod
```

Create a `chmod 600` file outside any `.git` folder:

```properties
# credentials.properties
reactor.publish.backport.username=ci-publisher
reactor.publish.backport.password=secret-token
central.portal.username=portal-user
central.portal.password=portal-token
signing.key=-----BEGIN PGP PRIVATE KEY BLOCK-----\n...
signing.password=pgp-passphrase
```

`reactor.secrets.file` accepts plain paths, `~/...`, `${ENV_VAR}`, `#{env}`, and `env:VAR_NAME`. `reactor.secrets.env` accepts a plain name, `sys:<prop>`, or `env:<VAR>`.

What happens: gradle walks parent directories and refuses any secrets file located inside a `.git` repo (unless `reactor.secrets.allow.in.repo=true`), and loads credentials only after publish safety checks pass.

## Private tests, public exports, and CI workflows

### Keeping private tests in a separate repo

Problem: you want to run proprietary or large test suites against an open-source module without putting those tests in the public repo.

Place private tests in a sibling `<module>-tests` folder with `src/test/java` and `src/test/resources` (customize via `reactor.test.private.root`, `reactor.test.private.suffix`, or `reactor.test.private.dir.<module>`).

What happens: gradle attaches those tests during test runs and keeps them completely out of published jars.

### Exporting a clean public folder (`publicExport`)

Problem: you want a clean copy of an open-source module ready to push publicly, with tests, `.git`, build folders, IDE metadata, and secret files stripped.

```bash
./gradlew publicExport --module=text --output=/tmp/export/text
```

What happens: when `reactor.export.check-docs=true` (default), verifies `render-docs --check` first, then copies only public files into the output folder (refusing if the target folder already exists or the module is not marked `isOss`).

### Starter configs and GitHub Actions workflows

- Starter property files: [templates/reactor.properties.common](../templates/reactor.properties.common), [templates/reactor.properties.public](../templates/reactor.properties.public), [templates/reactor.properties.private](../templates/reactor.properties.private)
- CI workflows: [templates/github/publish.yml](../templates/github/publish.yml) and [templates/github/publish-backport.yml](../templates/github/publish-backport.yml) read the build JDK from [gradle/libs.versions.toml](../gradle/libs.versions.toml), enable `-Preactor.version.tag-based=true`, write credentials into `$RUNNER_TEMP`, and expect repository variable `PARENT_REPOSITORY=<org>/parent`.

Next up: [Packaging non-modular dependencies and fat jars](shading-and-jpms.md#packaging-non-modular-dependencies-and-fat-jars).
