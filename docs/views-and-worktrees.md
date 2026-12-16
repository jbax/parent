# Focused mini-reactor views and isolated git worktree clones

Three ways to slice large multi-module workspaces:

1. Filter one command: `-Preactor.view=<module>` loads one project and its dependencies for a single gradle run
2. Save a shared IDE view: [createView](../build-logic/src/main/kotlin/org/jbax/view/CreateViewTask.kt) creates a lightweight gradle folder editing your main source files
3. Create an isolated git worktree clone: [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt) checks out matching temporary branches across participating git repos to edit, test, sync, and merge atomically

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Filtering one command

Pass `-Preactor.view=<targets>` to load target modules and their transitive main and test `project(":...")` dependencies:

```bash
cd parent
./gradlew -Preactor.view=text test
./gradlew -Preactor.view=text,csv build
./gradlew -Preactor.view=base -Preactor.view.dependents test   # reverse dependents + compile deps
```

### Checking which projects are included

Print loaded modules or export a dependency-ordered JSON plan (handling test-only cycles, folder kinds, unversioned checks, and SHA-256 `planHash`):

```bash
./gradlew -Preactor.view=text reactorView
./gradlew reactorViewPlan -Preactor.plan.view=text -Preactor.plan.output=build/text-plan.json
```

## Part 2: Creating a smaller workspace folder

Generate a shared view for intellij, VS Code, or eclipse with [createView](../build-logic/src/main/kotlin/org/jbax/view/CreateViewTask.kt):

```bash
cd parent
./gradlew createView --module=text
```

Default output folder is `parent/build/views`; override with `reactor.views.root` in [gradle/reactor.properties](../gradle/reactor.properties) / `gradle/reactor.local.properties` or `--views-root=/path/to/views`.

### What gets created

```text
<views-root>/text/
  settings.gradle.kts          # copied from parent; includeBuild(...) points at <parent>/build-logic
  build.gradle.kts             # copied from parent
  gradle/                      # catalogs, wrapper, reactor.properties
  gradlew / gradlew.bat
  gradle.properties            # parent settings + view heap settings
  gradle.view.properties       # view identity (preserved on parent refresh)
  .view.json                   # JSON metadata (kind=shared, projects, order)
```

`gradle.view.properties`:

```properties
reactor.name=acme-view-text
reactor.view=text
reactor.view.kind=shared
reactor.modules.dir=/path/to/my-workspace
```

Run gradle directly inside the view:

```bash
cd build/views/text
./gradlew projects
./gradlew :text:test
```

### How shared views behave

- Edits write directly to your main workspace via `reactor.modules.dir`
- Shared and worktree views do not copy `build-logic/`; their `settings.gradle.kts` points `includeBuild(...)` directly at `<parent>/build-logic` via [ViewRefreshSync.kt](../build-logic/src/main/kotlin/org/jbax/view/ViewRefreshSync.kt), so `build-logic` edits compile and take effect on the first run without a re-run. Property and catalog changes sync inline, only `settings.gradle.kts` changes require a re-run, and `gradle.view.properties` stays intact. Only `release-tag` ([viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt)) views copy an isolated `build-logic/` snapshot
- Reverse-dependency and heap options:
  ```bash
  ./gradlew createView --module=base --view-name=base-dependents --dependents --jvm-args="-Xmx8g -XX:MaxMetaspaceSize=1g"
  ```
- Full-reactor views use `--all` (defaults `--view-name=all`) for workspace-wide sweeps:
  ```bash
  ./gradlew createView --all
  ./gradlew viewClone --source-view=all --slug=cleanup-sweep
  ```
- Shared views block both `publish` and `publishToMavenLocal`

## Part 3: Full end-to-end isolated git worktree workflow

`git worktree` attaches a second checked-out directory on a separate branch to an existing git repository. [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt) provisions matching git worktrees across every project in a view.

### Step 1: Create a shared view and clone

```bash
cd parent
./gradlew createView --module=text
./gradlew viewClone --source-view=text --slug=parser-rewrite
```

`viewClone`:

1. Resolves live dependencies of `:text`
2. Creates a `git worktree` and uniform branch `view/<yyMMddHHmm>-<slug>` across every participating git repo and private `<module>-tests` repo
3. Points `gradle.view.properties` at `<clone>/modules` and sets `reactor.version.qualifier=<yyMMddHHmm>`
4. Rolls back any created worktrees and branches if setup fails (for example a repo missing `.git`)

For single-repo monorepos, `viewClone` creates one shared git worktree and keeps `reactor.view=<targets>` in `gradle.view.properties` so gradle configures only the sliced modules. `viewVerify`, `viewSync`, `viewMerge`, `viewRename`, and `viewDestroy` all manage that single worktree.

Clone layout under `<views-root>/parser-rewrite/` (alongside the standard view files from Part 2):

```text
<views-root>/parser-rewrite/
  .view.json                   # kind=worktree, branch, project order
  modules/
    base/                      # git worktree on view/2611251430-parser-rewrite
    text/                      # git worktree on view/2611251430-parser-rewrite
  tests/
    text-tests/                # optional private test repo on the same branch
```

### Step 2: Edit, test, and commit inside the clone

```bash
cd build/views/parser-rewrite
./gradlew :text:test
./gradlew :base:publishToMavenLocal :text:publishToMavenLocal
```

Local installs use the clone timestamp (`1.0.14-2611251430`). Clones block remote `publish`; tag backports with [prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt) and publish from a detached [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt) checkout (see [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing)).

#### Same-branch safety check

Every participant in a clone must stay on the uniform clone branch with no detached `HEAD` or active merge/rebase. [ReactorConventionsPlugin.kt](../build-logic/src/main/kotlin/org/jbax/ReactorConventionsPlugin.kt) enforces this via [ViewSupport.kt](../build-logic/src/main/kotlin/org/jbax/view/ViewSupport.kt) before tasks execute and prints the exact `git -C <path> checkout <branch>` fix on mismatch.

> NOTE: `viewStatus`, `viewDestroy`, `viewAddModule`, `viewRetireModule`, `help`, and `tasks` remain runnable on broken clones for inspection and repair.

Commit only the modules you edited; untouched repos don't need commits:

```bash
git -C modules/base add -A && git -C modules/base commit -m "Add fast char scanner helper"
git -C modules/text add -A && git -C modules/text commit -m "Use fast char scanner in parser"
```

### Step 3: List views and check git status

[viewList](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt) inspects views via filesystem probes, sorted most-recently-updated first (`--json`, `--views-root=<dir>`):

```bash
cd /path/to/my-workspace/parent
./gradlew viewList
```

```text
NAME	KIND	STATE	CREATED	UPDATED	PATH
parser-rewrite	worktree	clean	2026-11-25 14:30:00	2026-11-25 14:42:18	/path/to/my-workspace/parent/build/views/parser-rewrite
text	shared	clean	2026-11-25 14:25:10	2026-11-25 14:25:10	/path/to/my-workspace/parent/build/views/text
```

| State | Meaning |
|---|---|
| `clean` | No static problems detected across participants |
| `failing-tests(N)` | `N` failing or errored test cases in `build/test-results/TEST-*.xml` |
| `merge-conflict` | `.view-conflict.json` or `.git/MERGE_HEAD` is present |
| `rebase-in-progress` | `.git/rebase-merge` or `.git/rebase-apply` is active |
| `detached-head` | A worktree clone participant has a detached `HEAD` |
| `branch-drift` | A worktree clone participant is on a different branch than the clone branch |
| `missing-worktree` | A recorded participant worktree folder is missing on disk |
| `reactor-repo-removed` | A participant's backing repository was removed in the main workspace |
| `structural-refactor` | The clone has modules added via `viewAddModule` or retired via `viewRetireModule` |
| `corrupt-manifest` | `.view.json` exists in the view folder but cannot be parsed |

Inspect per-participant branches, dirty flags, and ahead/behind counts with [viewStatus](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt) (`--json` supported). On [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt) views, it also prints `Tag` and `owner`/`dependency`/`test-dependency` roles:

```bash
./gradlew viewStatus --view=parser-rewrite
```

### Step 4: Pull new main-branch commits into your clone

Rebase every participant onto its base branch in dependency order with [viewSync](../build-logic/src/main/kotlin/org/jbax/view/ViewSyncTask.kt):

```bash
./gradlew viewSync --view=parser-rewrite
```

Flags:

- `--merge`: merge base branch instead of rebasing
- `--fetch`: run `git fetch origin <base>` and sync from `origin/<base>`
- `--diff`: open conflicting files in a configured visual diff tool (intellij, VS Code, meld)

On conflict, `viewSync` stops before later modules and writes `.view-conflict.json`. Resolve the conflict or run `git -C <worktree> rebase --abort`, then re-run `viewSync`; a clean run deletes `.view-conflict.json`.

### Step 5: Preview and merge your clone back into `main`

Preview modified modules and merge dependency-first with [viewMerge](../build-logic/src/main/kotlin/org/jbax/view/ViewMergeTask.kt) (skips untouched repos with 0 commits):

```bash
./gradlew viewMerge --view=parser-rewrite --merge-dry-run
./gradlew viewMerge --view=parser-rewrite --verify
./gradlew viewMerge --view=parser-rewrite --auto-sync --verify
```

`viewMerge` acquires `.reactor-merge.lock`, checks uniform clean branches and clean main repos, and optionally rebases behind participants with `--auto-sync` (rolling back all rebased repos on any conflict). It then runs clone verification when you pass `--verify`, merges with `git merge --no-ff`, and deletes the clone unless you pass `--keep`.

#### All-or-nothing merging

1. In-memory preflight: runs `git merge-tree --write-tree` via [GitRepo.kt](../build-logic/src/main/kotlin/org/jbax/GitRepo.kt) across all modified repos before touching disk. Any conflict aborts with zero mutated repos and writes `.view-conflict.json` (pass `--diff` to skip preflight and open a visual merge tool).
2. Mid-merge rollback: snapshots target commit hashes and resets merged repos with `git reset --hard` if a later merge fails.
3. Partial `--push` reporting: keeps the clone intact and lists pushed repos, remaining repos, and exact recovery git commands if `git push origin <base>` fails partway.

#### Conflict reports and optional alerts

On any `viewSync` or `viewMerge` conflict or push error, [ViewEscalationNotifier.kt](../build-logic/src/main/kotlin/org/jbax/view/ViewEscalationNotifier.kt) writes `.view-conflict.json` in the clone with view/branch/command metadata, rolled-back or pushed repos, conflicting file paths, and recovery commands. Configure optional escalation channels in [gradle/reactor.properties](../gradle/reactor.properties) or `gradle/reactor.local.properties`:

```properties
reactor.notify.inbox.dir=/var/spool/reactor-conflicts
reactor.notify.webhook.url=https://ops.acme.com/hooks/reactor
reactor.notify.webhook.allow-insecure=false
```

Notification errors log a warning and preserve the original git failure.

#### Copying edits without merge commits (`--dump-over`)

```bash
./gradlew viewMerge --view=parser-rewrite --dump-over
```

Copies edited, added, and deleted files into clean main workspace folders as uncommitted changes while keeping the clone intact.

### Step 6: Rename or delete a clone

Rename the folder and every participant branch with [viewRename](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt) (keeping the original timestamp), or delete with [viewDestroy](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt):

```bash
./gradlew viewRename --view=parser-rewrite --new-slug=scanner-v2
./gradlew viewDestroy --view=scanner-v2
./gradlew viewDestroy --view=scanner-v2 --force --keep-branches
```

`viewDestroy` refuses when any participant has uncommitted edits, unmerged commits, or an active merge/rebase; `--force` discards unmerged work and `--keep-branches` deletes only the clone directories.

### Multi-project builds inside clones

For nested multi-project builds (such as `--module=reports`), `viewClone` creates one git worktree under `modules/reports`, places shared gradle scaffolding in `parent-scaffold/`, and links `modules/<reactor.build.dir>` to `../parent-scaffold` (copy fallback on Windows) so the clone root and nested build share one `build-logic` instance.

## Part 4: Structural refactors (splitting and retiring modules)

### Splitting and retiring inside a worktree clone

1. Add or adopt a module (`viewAddModule`): run [viewAddModule](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt) from `parent/` or the clone:
   ```bash
   ./gradlew viewAddModule --view=parser-rewrite --module=text-format
   ```
   Creates or adopts `modules/text-format/` on the clone branch and records it as `clone-added` in `.view.json`. It infers the base branch when uniform (otherwise pass `--base=<branch>`) and rejects names already present in the main workspace (use `viewSync --attach-new`). Make at least one commit in `modules/text-format` before merging.
2. Retire a module (`viewRetireModule`): remove all `project(":legacy-text")` references across remaining modules, commit, and run [viewRetireModule](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt):
   ```bash
   ./gradlew viewRetireModule --view=parser-rewrite --module=legacy-text
   ```
   Refuses if the module or its `<module>-tests` repo has uncommitted edits or unmerged commits (`--force` discards them). Removes the worktree and clone branch and records retirement in `.view.json`; for `clone-added` modules, it deletes the clone folder without scheduling archival.
3. Merge, promote, and archive atomically (`viewMerge --allow-retire`):
   ```bash
   ./gradlew viewMerge --view=parser-rewrite --allow-retire --merge-dry-run
   ./gradlew viewMerge --view=parser-rewrite --verify --allow-retire
   ```
   [viewMerge](../build-logic/src/main/kotlin/org/jbax/view/ViewMergeTask.kt) requires `--allow-retire`, scans the full workspace for leftover `project(":legacy-text")` references, and verifies every `clone-added` module has commits and no target collision. It then runs in-memory merge-tree checks, merges modified repos (`--no-ff`), promotes `clone-added` repos into the main workspace (removing temporary `origin`), and archives retired repos under `<reactor-modules-dir>/.retired/<name>-<yyMMddHHmmss>` (pass `--purge-retired` to delete archives after success). Any failure rolls back merges, promoted repos, and archived moves.

### Handling topology drift from main workspace changes

Run [viewStatus](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt) (`--json` emits `addedInClone`, `untrackedInClone`, `retiredInClone`, `removedInReactor`, `addedInReactor`):

```bash
./gradlew viewStatus --view=feature-x
```

Sync with [viewSync](../build-logic/src/main/kotlin/org/jbax/view/ViewSyncTask.kt):

- Cleanly archived repo with 0 clone commits: `./gradlew viewSync --view=feature-x --prune-removed --attach-new`
- Cleanly archived repo with unmerged clone commits: `viewSync` and `viewMerge` abort, write `.view-conflict.json`, and print a `git -C <modules>/.retired/<name>-<stamp> format-patch <base>..<clone-branch> -o <salvage-dir>` command to salvage commits onto the replacement module
- Repo deleted directly with `rm -rf` (no `.retired/` archive): copy desired files out of `<clone>/modules/<name>`, then run `./gradlew viewSync --view=feature-x --prune-removed --force`

## Part 5: Standalone git worktree sessions

Run [bin/view-clone](../bin/view-clone) (POSIX `sh`, symlinkable onto `PATH`) or [bin/view-clone.cmd](../bin/view-clone.cmd) (Windows) in any git repository, nested subdirectory, or multi-repo directory:

```bash
export GIT_VIEW_ROOT="$HOME/git-views"
view-clone clone --session wave-1 --count 3
view-clone status
view-clone verify
view-clone sync --fetch
view-clone merge --verify
view-clone list
view-clone destroy --session wave-1 --force
```

Subcommands delegate to `viewClone`, `viewVerify`, `viewSync`, `viewMerge`, `viewStatus`, `viewList`, and `viewDestroy` in [WorktreeSessionEngine.kt](../build-logic/src/main/kotlin/org/jbax/view/WorktreeSessionEngine.kt) and accept matching flags or `-P` properties (`-PviewTarget`, `-PviewSession`, `-PviewBatch`, `-PviewBatches`, `-PviewCount`, `-PviewRepos`, `-PviewsRoot`, `-PviewCallerDir`). Omitting `--session` and `--target` resolves the active session from the caller's working directory (defaulting `--batch` to the enclosing slot for `verify` and `status`).

By default `viewVerify` checks git integrity (clean tree, uniform branch, zero conflicts or active rebase/merge) and records `verifiedCommit` in `session.properties`. Configure lifecycle hooks via `--setup-cmd`, `--verify-cmd`, `--pre-merge-cmd` (`none` bypasses a file hook for one run), `.gitview.properties`, or uncommitted `<gitCommonDir>/gitview.properties`:

```properties
setup.command=...
verify.command=...
pre-merge.command=...
env.MY_FLAG=1
```

Hooks receive `GIT_VIEW_SESSION`, `GIT_VIEW_SLOT`, `GIT_VIEW_REPO`, `GIT_VIEW_BRANCH`, `GIT_VIEW_BASE_BRANCH`, `GIT_VIEW_ROOT`, `GIT_VIEW_WORKDIR`, `GIT_VIEW_TARGET_REPO`, and `GIT_VIEW_SCRATCH_DIR`.

Next up: [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).
