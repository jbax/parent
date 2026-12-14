# Focused mini-reactor views and isolated git worktree clones

When a workspace grows from 2 projects to 50 or 120 projects, loading and compiling everything at once starts to drag. The IDE spends forever indexing code you aren't touching, and branching five separate git repositories by hand gets old fast.

This parent gives you three ways to keep things small and manageable:

1. **Filter a single command**
   - `-Preactor.view=<module>`: load only one project and the projects it needs for a single terminal run
2. **Save a smaller workspace folder**
   - [createView](../build-logic/src/main/kotlin/org/jbax/view/CreateViewTask.kt): generate a dedicated gradle folder you can open in intellij, VS Code, or eclipse that loads just one project and its dependencies while still editing your real source files
3. **Create isolated git copies on a temporary branch**
   - [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt): check out a separate working copy of those projects on a brand-new branch so you can edit, test, update, and merge changes across several git repositories without touching your main folders

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Part 1: Filtering one command

Say your workspace has 100 projects and you only want to run tests for `:text` and the projects it depends on. Just pass `-Preactor.view=text`:

```bash
cd parent
./gradlew -Preactor.view=text test
```

Gradle reads each project's `build.gradle.kts`, skipping commented lines, and follows every `project(":...")` dependency automatically - both main and test dependencies - so tests always compile and run:

```text
Reactor view: dependencies of :text -> 14 module(s): text, base, conversions, functional, ...
```

Need more than one root? Separate them with commas:

```bash
./gradlew -Preactor.view=text,csv build
```

If you changed `:base` and want to test **everything that depends on `:base`**, add `-Preactor.view.dependents`:

```bash
./gradlew -Preactor.view=base -Preactor.view.dependents test
```

Gradle finds every project that uses `:base` and pulls in whatever else those projects need to compile.

### Checking which projects are included

To print the exact list of loaded projects and make sure no `project(":...")` dependency is missing:

```bash
./gradlew -Preactor.view=text reactorView
```

If you want the dependency list and build order saved to a json file for scripts or CI without narrowing your current build:

```bash
./gradlew reactorViewPlan \
  -Preactor.plan.view=text \
  -Preactor.plan.output=build/text-plan.json
```

`reactorViewPlan` puts every project in dependency-first order, handles test-only cycles safely, marks which folders are normal modules, nested builds, or private test folders, flags any folders missing `.git`, and writes a SHA-256 fingerprint under `planHash`.

## Part 2: Creating a smaller workspace folder

Passing `-Preactor.view=text` is fine for quick terminal runs, but if you're going to spend hours working on `:text` in intellij, VS Code, or eclipse, create a **shared view** with [createView](../build-logic/src/main/kotlin/org/jbax/view/CreateViewTask.kt):

```bash
cd parent
./gradlew createView --module=text
```

You'll see:

```text
View ready for module: text
Open this folder as a project in IntelliJ: /path/to/my-workspace/parent/build/views/text
```

By default, views go into `parent/build/views`. If you want them somewhere else, set `reactor.views.root` in [gradle/reactor.properties](../gradle/reactor.properties) or `gradle/reactor.local.properties`, like `reactor.views.root=~/workspace/views`, or pass `--views-root=/path/to/views` on the command line.

### What gets created

The generated folder is a small, complete gradle project root:

```text
<views-root>/text/
  settings.gradle.kts          # copied from parent with an automatic refresh check
  build.gradle.kts             # copied from parent
  build-logic/                 # copied from parent
  gradle/                      # library versions, wrapper, reactor.properties
  gradlew / gradlew.bat        # gradle wrappers
  gradle.properties            # parent settings plus memory settings for this view
  gradle.view.properties       # view settings kept intact when parent refreshes
  .view.json                   # JSON summary of this view (kind=shared, projects, order)
```

Inside `gradle.view.properties`:

```properties
reactor.name=acme-view-text
reactor.view=text
reactor.view.kind=shared
reactor.modules.dir=/path/to/my-workspace
```

Now move into that folder and run gradle as if `:text` and its 14 dependencies were the entire workspace:

```bash
cd build/views/text
./gradlew projects
./gradlew :text:test
```

### How shared views behave

- Edits go straight to your real folders because `reactor.modules.dir` points at your main workspace
- Every time you run gradle inside a view, a small refresh hook checks if `parent/`'s build files changed. Updates to library versions or properties sync silently and the build keeps going. Updates to `settings.gradle.kts` or `build-logic/` sync and gradle asks you to run your command one more time so the updated plugins load. Your `gradle.view.properties` file stays untouched.
- Reverse-dependency views and custom memory are supported via flags:
  ```bash
  ./gradlew createView \
    --module=base \
    --view-name=base-dependents \
    --dependents \
    --jvm-args="-Xmx8g -XX:MaxMetaspaceSize=1g"
  ```
- Full-reactor views (every discovered module and nested build) are supported with `--all`, which defaults `--view-name` to `all` and pairs directly with `viewClone` for workspace-wide cleanup sweeps:
  ```bash
  ./gradlew createView --all
  ./gradlew viewClone --source-view=all --slug=cleanup-sweep
  ```
- Publishing is turned off, refusing both `publish` and `publishToMavenLocal` so a partial workspace can't accidentally publish packages

## Part 3: Full end-to-end isolated git worktree workflow

Shared views edit your main folders directly. Sometimes you want to work on a bigger change across several git repositories at once - or work on two features side by side - without messing up what's checked out in your main workspace.

Git has a built-in feature called `git worktree` that lets one git repository have a second checked-out folder on a different branch. `viewClone` sets up matching git worktrees across every project in a view for you.

Let's walk through a full example editing two projects, `:base` and `:text`.

### Step 1: Create a shared view first

A clone always starts from an existing shared view:

```bash
cd parent
./gradlew createView --module=text
```

### Step 2: Create an isolated clone

Run [viewClone](../build-logic/src/main/kotlin/org/jbax/view/ViewCloneTask.kt) and give your task a short `--slug` name:

```bash
./gradlew viewClone --source-view=text --slug=parser-rewrite
```

Output:

```text
View clone ready: /path/to/my-workspace/parent/build/views/parser-rewrite
Branch: view/2611251430-parser-rewrite
```

Here's what `viewClone` just did:

1. Checked the live dependencies of `:text` so the clone includes every project it needs
2. Created a new `git worktree` folder and a new branch named `view/2611251430-parser-rewrite` in **every** participating git repository and any private `<module>-tests` folders
3. Wired `gradle.view.properties` to point at `<clone>/modules`, record the branch name, and add a timestamp suffix like `2611251430` to local build versions
4. Cleaned up automatically if anything failed, such as a folder missing `.git`, removing any half-created worktrees and branches

Single-repo monorepos are handled automatically too: when `sourceModules` resolves to one shared Git repository instead of per-module `.git` repos, `viewClone` creates one Git worktree for that monorepo while keeping `reactor.view=<targets>` in `gradle.view.properties` so gradle inside the clone only configures and tests the sliced view modules, and `viewVerify`, `viewSync`, `viewMerge`, `viewRename`, and `viewDestroy` manage that single worktree cleanly.

Your clone folder looks like this:

```text
<views-root>/parser-rewrite/
  settings.gradle.kts
  build.gradle.kts
  build-logic/
  gradle/
  gradlew / gradlew.bat
  gradle.view.properties
  .view.json                   # clone metadata (kind=worktree, branch, project order)
  modules/
    base/                      # separate git worktree on view/2611251430-parser-rewrite
    text/                      # separate git worktree on view/2611251430-parser-rewrite
    ...
  tests/
    text-tests/                # optional private test repo on the same branch
```

Your main workspace folders stay completely untouched on `main`, and you can spin up several clones at once, like `parser-rewrite` and `bugfix-dates`, because each clone has its own folders, branches, and `build/` outputs.

### Step 3: Edit, build, test, and install locally inside the clone

Move into the clone folder and build or test across `base` and `text` together:

```bash
cd build/views/parser-rewrite

# edit files in modules/base and modules/text, then run tests
./gradlew :text:test

# installing to your local ~/.m2 cache works and uses the clone timestamp
# like 1.0.14-2611251430 so it won't overwrite your normal builds:
./gradlew :base:publishToMavenLocal :text:publishToMavenLocal
```

Uploading to remote maven servers with `publish` is always blocked inside clones. You can still tag a backport release inside a clone with [prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt) (once `HEAD` sits on an exact matching tag, the clone's timestamp suffix drops away cleanly) and then publish from a detached [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt) checkout. See [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).

#### Same-branch safety check

Every project inside a clone has to stay on the clone's branch, `view/2611251430-parser-rewrite`, with no detached `HEAD` and no unfinished git merge or rebase.

Say you accidentally switch `modules/base` back to `main` and then try to run tests:

```bash
git -C modules/base checkout main
./gradlew :text:test
```

Before compiling anything, [reactor-conventions.gradle.kts](../build-logic/src/main/kotlin/org/jbax/reactor-conventions.gradle.kts) checks every project in the clone via [ViewSupport.kt](../build-logic/src/main/kotlin/org/jbax/view/ViewSupport.kt) and stops right away with the exact folder and fix command:

```text
Worktree branch-uniformity invariant violated in view 'parser-rewrite' (required branch: view/2611251430-parser-rewrite):
 - base (/path/to/views/parser-rewrite/modules/base): on 'main', expected uniform view branch 'view/2611251430-parser-rewrite' (fix: git -C /path/to/views/parser-rewrite/modules/base checkout view/2611251430-parser-rewrite)
```

> NOTE: `viewStatus`, `viewDestroy`, `viewAddModule`, `viewRetireModule`, `help`, and `tasks` still work even when a clone is broken so you can always inspect, repair, or delete it.

Switch the folder back to the clone branch and you're good to go:

```bash
git -C modules/base checkout view/2611251430-parser-rewrite
./gradlew :text:test
```

Once your tests pass, commit your changes inside the folders you edited. Projects you didn't touch don't need commits:

```bash
git -C modules/base add -A
git -C modules/base commit -m "Add fast char scanner helper"

git -C modules/text add -A
git -C modules/text commit -m "Use fast char scanner in parser"
```

### Step 4: List views and check git status

To see every view and clone currently in your views folder, run [viewList](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt). It uses cheap filesystem-only probes with zero git or gradle subprocesses, and sorts views from most recently updated to oldest:

```bash
cd /path/to/my-workspace/parent
./gradlew viewList
```

```text
NAME	KIND	STATE	CREATED	UPDATED	PATH
parser-rewrite	worktree	clean	2026-11-25 14:30:00	2026-11-25 14:42:18	/path/to/my-workspace/parent/build/views/parser-rewrite
text	shared	clean	2026-11-25 14:25:10	2026-11-25 14:25:10	/path/to/my-workspace/parent/build/views/text
```

Pass `--json` for machine-readable output (including each view's `targets` list) or `--views-root=<dir>` to scan a different views folder.

The `STATE` column reports every static condition detected on disk:

| State | Meaning |
|---|---|
| `clean` | No static problems detected across participants |
| `failing-tests(N)` | `N` failing or errored test cases recorded in `build/test-results/TEST-*.xml` |
| `merge-conflict` | `.view-conflict.json` or `.git/MERGE_HEAD` is present |
| `rebase-in-progress` | `.git/rebase-merge` or `.git/rebase-apply` is active |
| `detached-head` | A worktree clone participant has a detached `HEAD` |
| `branch-drift` | A worktree clone participant is on a different branch than the clone branch |
| `missing-worktree` | A recorded participant worktree folder is missing on disk |
| `reactor-repo-removed` | A worktree clone participant's backing repository was removed in the main workspace |
| `structural-refactor` | The clone has modules added via `viewAddModule` or retired via `viewRetireModule` |
| `corrupt-manifest` | `.view.json` exists in the view folder but cannot be parsed |

To check which branch each project is on, whether it has uncommitted files, and how many commits ahead or behind `main` it is, run [viewStatus](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt):

```bash
./gradlew viewStatus --view=parser-rewrite
```

```text
View:        parser-rewrite
Directory:   /path/to/my-workspace/parent/build/views/parser-rewrite
Kind:        worktree
Mode:        dependencies
Plan hash:   sha256:9f3a...
Participant: base [module] view/2611251430-parser-rewrite dirty=false ahead=1 behind=0
Participant: text [module] view/2611251430-parser-rewrite dirty=false ahead=1 behind=0
Participant: conversions [module] view/2611251430-parser-rewrite dirty=false ahead=0 behind=0
```

Add `--json` if you want JSON output for a script. For release views created by [viewFromTag](../build-logic/src/main/kotlin/org/jbax/view/ViewFromTagTask.kt), `viewStatus` also prints the release `Tag` and each project's role: `owner`, `dependency`, or `test-dependency`.

### Step 5: Pull new main-branch commits into your clone

Suppose a teammate or another branch added new commits to `main` in `base` while you were working. You can pull those changes into your clone in dependency order with [viewSync](../build-logic/src/main/kotlin/org/jbax/view/ViewSyncTask.kt):

```bash
./gradlew viewSync --view=parser-rewrite
```

`viewSync` checks that every project is on the clone branch with no uncommitted edits, then rebases each project onto its base branch:

```text
synced base from main (rebase)
synced conversions from main (rebase)
synced text from main (rebase)
```

Useful flags:

- `--merge`: merge `main` into your clone branch instead of rebasing
- `--fetch`: run `git fetch origin <base>` first and sync from `origin/<base>`
- `--diff`: if a conflict happens, open the conflicting files in a visual diff tool like intellij, VS Code, or meld

If a conflict stops `viewSync`, later projects stay untouched and gradle writes a conflict report named `.view-conflict.json` inside the clone folder. Fix the conflict in that folder, or cancel with `git -C <worktree> rebase --abort`, then run `viewSync` again. As soon as `viewSync` succeeds, `.view-conflict.json` gets deleted automatically.

### Step 6: Preview and merge your clone back into `main`

First run a dry run with [viewMerge](../build-logic/src/main/kotlin/org/jbax/view/ViewMergeTask.kt) to see which projects actually have commits to merge. Untouched projects with 0 commits are skipped automatically:

```bash
./gradlew viewMerge --view=parser-rewrite --merge-dry-run
```

```text
skip conversions (no commits)
would merge base (main <- view/2611251430-parser-rewrite)
would merge text (main <- view/2611251430-parser-rewrite)
```

Now merge dependencies first, `base` before `text`. Adding `--verify` makes sure your clone is up to date with `main` and runs the clone's tests before merging a single commit:

```bash
./gradlew viewMerge --view=parser-rewrite --verify
```

```text
skip conversions (no commits)
running clone verification
merging base into main
merging text into main
merged 2 module(s)
```

Before changing anything, `viewMerge` takes a lock file at `.reactor-merge.lock` so two merges can't collide. It verifies every clone folder is on the same branch and clean, checks that every target main folder is clean, runs tests if `--verify` is set, merges with `git merge --no-ff`, and deletes the temporary clone once everything succeeds. If you want to keep the clone folder around, pass `--keep`.

#### Updating behind clones automatically

What if another branch called `bugfix-dates` merged a commit into a different file in `base` while you were working on `parser-rewrite`? A plain `--verify` merge stops because `base` in your clone is behind `main`. Pass `--auto-sync` so `viewMerge` rebases any behind clone folders onto `main` automatically before running tests and merging:

```bash
./gradlew viewMerge --view=parser-rewrite --auto-sync --verify
```

```text
skip conversions (no commits)
auto-sync rebasing base onto main
running clone verification
merging base into main
merging text into main
merged 2 module(s)
```

If `--auto-sync` hits a rebase conflict in `text` after `base` already rebased, `viewMerge` cancels `text`'s rebase and resets `base` right back to its previous commit. Your clone ends up back in the exact state it was in before you ran `viewMerge`.

#### All-or-nothing merging

What if `base` can merge cleanly into `main`, while `text` has a real merge conflict in `Scanner.java`? Without extra checks, `base` would already be merged on `main` while `text` failed, leaving your workspace half-merged.

`viewMerge` avoids that in three stages:

1. In-memory check before touching any files: `viewMerge` runs `git merge-tree --write-tree` via [GitRepo.kt](../build-logic/src/main/kotlin/org/jbax/GitRepo.kt) across every modified project first. When `text` has a conflict, everything stops before touching `base` or `text`:
   ```text
   Conflict in text; zero reactor repos were mutated.
   Conflict report: /path/to/views/parser-rewrite/.view-conflict.json
     1. Inspect conflict report: /path/to/views/parser-rewrite/.view-conflict.json
     2. In /path/to/views/parser-rewrite/modules/text, run: git -C /path/to/views/parser-rewrite/modules/text merge main (resolve: src/main/java/com/acme/text/Scanner.java), then git add + git commit
     3. Verify inside clone: /path/to/views/parser-rewrite/gradlew test
     4. Re-run atomic merge: ./gradlew viewMerge --view=parser-rewrite
   ```
   Passing `--diff` skips this in-memory check so git can write conflict markers and open your visual diff tool.
2. Automatic rollback if a merge fails partway: before running `git merge --no-ff`, `viewMerge` records the current commit hash of every target repository. If anything fails mid-merge, like canceling a `--diff` session, every repo that already merged gets reset back to its saved commit with `git reset --hard`.
3. Clear report if `--push` fails partway: when you pass `--push`, `viewMerge` pushes each merged project with `git push origin <base>`. If a push fails halfway through, say because someone else pushed to `origin` at the same time, gradle keeps the clone intact and tells you exactly which projects pushed, which ones didn't, and the `fetch`, `rebase`, and `push` commands to finish up.

#### Conflict reports and optional alerts

Whenever `viewSync` or `viewMerge` stops on a conflict or push error, [ViewEscalationNotifier.kt](../build-logic/src/main/kotlin/org/jbax/view/ViewEscalationNotifier.kt) saves a small json file named `.view-conflict.json` inside the clone folder. It records:

- which view, branch, and command stopped, like `viewSync` or `viewMerge`
- which projects were rolled back or already pushed
- for each conflicting project: the folder paths, base and clone commit hashes, the conflicting file paths like `src/main/java/com/acme/text/Scanner.java`, and step-by-step git commands to fix it

As soon as a later `viewSync` or `viewMerge` succeeds, `.view-conflict.json` is deleted automatically.

If you run merges from a background script or CI job and want a heads-up whenever a conflict needs manual attention, you can turn on either of two optional notification channels in [gradle/reactor.properties](../gradle/reactor.properties) or `gradle/reactor.local.properties`:

```properties
# 1. save a copy of the JSON report into a local folder:
reactor.notify.inbox.dir=/var/spool/reactor-conflicts

# 2. send the JSON report to an HTTPS webhook URL (set allow-insecure=true for local HTTP testing):
reactor.notify.webhook.url=https://ops.acme.com/hooks/reactor
reactor.notify.webhook.allow-insecure=false
```

If a notification fails to send, like when your network is offline, gradle logs a warning and still prints the real git error.

#### Alternative: copy changes without committing

If you don't want merge commits and just want to copy your edited, added, and deleted files into your main workspace folders as uncommitted changes to review by hand, pass `--dump-over`:

```bash
./gradlew viewMerge --view=parser-rewrite --dump-over
```

`--dump-over` checks that the target main folders are clean first, leaves untouched folders alone, and keeps your clone intact.

### Step 7: Rename or delete a clone

To rename a clone folder and every project's branch with [viewRename](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt) while keeping the original timestamp:

```bash
./gradlew viewRename --view=parser-rewrite --new-slug=scanner-v2
# renames folder -> <views-root>/scanner-v2
# renames branch -> view/2611251430-scanner-v2
```

When you're done with a clone or want to throw away an experiment, remove it with [viewDestroy](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt):

```bash
./gradlew viewDestroy --view=scanner-v2
```

`viewDestroy` checks **every** project in the clone first and refuses to delete anything if a folder has uncommitted edits, unmerged commits, or an active merge or rebase. If you want to discard an experiment on purpose, pass `--force`:

```bash
./gradlew viewDestroy --view=scanner-v2 --force
```

Add `--keep-branches` if you want to remove the clone folders while keeping the `view/...` git branches in each repository to look at later.

### Multi-project builds inside clones

If you clone a view that includes a nested multi-project build, like `--module=reports`, `viewClone` creates one git worktree for that whole folder under `modules/reports`, copies `gradle` into `parent-scaffold/`, and links `parent-scaffold/build-logic` to the clone's own build logic. `modules/<reactor.build.dir>` points at `../parent-scaffold`, falling back to a copy on Windows if symlinks are disabled. The clone's settings then include `modules/<reactor.build.dir>/build-logic`, so the clone root and the nested project's `../parent/build-logic` link load one build instead of two copies that claim the same build name.

## Part 4: Structural refactors (splitting and retiring modules)

Sometimes a refactor isn't just editing existing files - you need to split one module into two, extract a new shared library, or retire an old module completely. Both doing that refactor inside a clone and handling a refactor that happened directly in the main workspace are supported safely.

### Splitting and retiring inside a worktree clone

Suppose you're working inside clone `parser-rewrite` and want to split part of `:text` into a brand-new module `:text-format` and retire an old module `:legacy-text`.

#### 1. Add or adopt a new module inside the clone (`viewAddModule`)

Run [viewAddModule](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt) from `parent/` or inside the clone:

```bash
./gradlew viewAddModule --view=parser-rewrite --module=text-format
```

Output:

```text
Added clone module 'text-format' to view 'parser-rewrite' on branch view/2611251430-parser-rewrite (promotes to /path/to/my-workspace/text-format [main])
```

Here's what `viewAddModule` does:

- Creates `modules/text-format/` with starter `src/main/java`, `src/test/java`, `build.gradle.kts`, and `settings.gradle.kts` (if you already created the folder under `modules/`, it adopts it as-is)
- Initializes git on the clone's branch (`view/2611251430-parser-rewrite`) and records the module in `.view.json` as `clone-added` so same-branch checks, `viewStatus`, and `viewMerge` include it
- Picks the target reactor base branch automatically when every existing participant shares the same base branch (like `main`). If participants use different base branches or no original participants remain, pass `--base=<branch>` explicitly
- Refuses if `text-format` already exists in the main workspace, telling you to use `viewSync --attach-new` instead

Add your code, wire `project(":text-format")` in `modules/text/build.gradle.kts`, test inside the clone, and make at least one commit inside `modules/text-format`:

```bash
git -C build/views/parser-rewrite/modules/text-format add -A
git -C build/views/parser-rewrite/modules/text-format commit -m "Extract text-format from text"
```

#### 2. Retire an obsolete module inside the clone (`viewRetireModule`)

First remove every `project(":legacy-text")` reference from remaining modules (both inside the clone and anywhere else in the workspace) and commit those edits. Then retire `:legacy-text` with [viewRetireModule](../build-logic/src/main/kotlin/org/jbax/view/ViewTask.kt):

```bash
./gradlew viewRetireModule --view=parser-rewrite --module=legacy-text
```

Output:

```text
Retired module 'legacy-text' in view 'parser-rewrite' (will archive reactor repo on viewMerge --allow-retire)
```

`viewRetireModule` refuses to retire a module (or its paired `<module>-tests` private test repo) if it still has uncommitted edits or unmerged commits on the clone branch. If you intend to discard those changes, pass `--force`. It then removes the git worktree and clone branch cleanly and records the retirement in `.view.json`.

> NOTE: if you run `viewRetireModule` on a module that was created inside the clone via `viewAddModule`, it simply deletes the clone folder and removes it from `.view.json` without scheduling any reactor repo for archival.

#### 3. Merge, promote, and archive atomically (`viewMerge --allow-retire`)

Preview the full plan first with `--merge-dry-run` and `--allow-retire`:

```bash
./gradlew viewMerge --view=parser-rewrite --allow-retire --merge-dry-run
```

```text
would merge text (main <- view/2611251430-parser-rewrite)
would promote new module text-format -> /path/to/my-workspace/text-format [main]
would retire module legacy-text (/path/to/my-workspace/legacy-text)
```

Then run the merge:

```bash
./gradlew viewMerge --view=parser-rewrite --verify --allow-retire
```

Before touching any repository in your main workspace, [viewMerge](../build-logic/src/main/kotlin/org/jbax/view/ViewMergeTask.kt) checks four things:

1. You must opt in explicitly with `--allow-retire` before `viewMerge` will archive any reactor repo
2. Across the entire workspace (using updated clone files for active participants and live reactor files for everything else), gradle scans every remaining module for leftover `project(":legacy-text")` references; if any remain, `viewMerge` stops immediately and lists every `:caller -> :legacy-text` edge before mutating a single repo
3. Every `clone-added` module must have at least one commit and must not collide with an existing folder in the main workspace
4. Every modified repo passes an in-memory `git merge-tree --write-tree` check just like a normal merge

When all checks pass, `viewMerge` executes in one atomic phase:

- Merges modified modules into their base branches with `git merge --no-ff`
- Clones each new `clone-added` module into the main workspace as its own standalone git repository on the target base branch (and removes the temporary local `origin` remote)
- Moves each retired reactor repository into `<reactor-modules-dir>/.retired/<name>-<yyMMddHHmmss>` so its git history and branches stay safe for salvage. Pass `--purge-retired` alongside `--allow-retire` if you want `viewMerge` to delete those archives once the merge succeeds

If anything fails partway through, `viewMerge` rolls everything back: archived repos move back to their original paths, newly promoted repos are deleted, and already-merged repos reset back to their pre-merge commits.

### When modules are split or deleted directly in the main workspace

Suppose another branch merged a split or retirement into the main workspace (or someone deleted a module folder directly) while you still had an older clone open.

#### Inspecting topology drift with `viewStatus`

Run [viewStatus](../build-logic/src/main/kotlin/org/jbax/view/ViewListTask.kt) to see how your clone differs from the live workspace:

```bash
./gradlew viewStatus --view=feature-x
```

Human-readable output flags every drift category:

```text
Participant: legacy-text [module] [REMOVED-IN-REACTOR] view/2611251430-feature-x dirty=false ahead=0 behind=0
Retired:     old-helper
Untracked:   scratch-lib
Removed:     legacy-text (deleted in reactor)
New deps:    text-format (available in reactor)
```

With `--json`, the exact same drift arrays appear under five top-level fields:

- `addedInClone`: modules registered via `viewAddModule`
- `untrackedInClone`: folders sitting under `<clone>/modules/` that haven't been registered with `viewAddModule`
- `retiredInClone`: modules scheduled for retirement via `viewRetireModule`
- `removedInReactor`: clone participants whose backing repository no longer exists in the main workspace
- `addedInReactor`: new modules in the main workspace that your clone's projects now depend on

#### Syncing or salvaging work with `viewSync`

How [viewSync](../build-logic/src/main/kotlin/org/jbax/view/ViewSyncTask.kt) handles a removed reactor module depends on whether it was archived cleanly under `.retired/` and whether your clone has unmerged commits on it:

1. If the repo was archived cleanly and your clone has 0 commits on it, `viewSync` stops and asks you to confirm removal. Run with `--prune-removed` (and add `--attach-new` to pull in any newly split replacement modules on the clone's branch in the same command):
   ```bash
   ./gradlew viewSync --view=feature-x --prune-removed --attach-new
   ```
2. If the repo was archived under `.retired/` while your clone still has unmerged commits, both `viewSync` and `viewMerge` refuse to drop your commits, write `.view-conflict.json`, and print the exact `format-patch` command pointing at the `.retired/<name>-<stamp>` archive so you never lose work:
   ```bash
   git -C /path/to/my-workspace/.retired/legacy-text-261125143500 \
     format-patch main..view/2611251430-feature-x \
     -o /path/to/views/feature-x/salvage-legacy-text
   ```
   Apply the salvaged patches onto the replacement module (for example `text-format`) in the workspace or in a fresh clone.
3. If someone deleted the repo directly with `rm -rf` so no `.retired/` archive exists, the backing `.git` metadata is gone and git can't check whether the orphaned worktree still holds unmerged changes. Copy any modified files you want to keep out of `<clone>/modules/<name>`, then drop the orphaned worktree explicitly with `--prune-removed --force`:
   ```bash
   ./gradlew viewSync --view=feature-x --prune-removed --force
   ```

## Part 5: Standalone Git worktree sessions

You can also use `parent`'s Git worktree engine on any Git repository, nested subdirectory, or plain multi-repo directory outside gradle using [bin/view-clone](../bin/view-clone) (POSIX `sh`, safe to symlink onto `PATH`) or [bin/view-clone.cmd](../bin/view-clone.cmd) (Windows):

```bash
# Optional default root directory for generated sessions
export GIT_VIEW_ROOT="$HOME/git-views"

# From any Git repo, nested subdirectory, or multi-repo folder:
view-clone clone --session wave-1 --count 3
view-clone status
view-clone verify
view-clone sync --fetch
view-clone merge --verify
view-clone list
view-clone destroy --session wave-1 --force
```

Each subcommand delegates directly to the gradle tasks (`viewClone`, `viewVerify`, `viewSync`, `viewMerge`, `viewStatus`, `viewList`, `viewDestroy`) in [WorktreeSessionEngine.kt](../build-logic/src/main/kotlin/org/jbax/view/WorktreeSessionEngine.kt) and accepts the same flags or `-P` properties (`-PviewTarget`, `-PviewSession`, `-PviewBatch`, `-PviewBatches`, `-PviewCount`, `-PviewRepos`, `-PviewsRoot`, `-PviewCallerDir`). When `--session` and `--target` are omitted, `view-clone` resolves the active session from the caller's working directory (defaulting `--batch` to the enclosing slot for `verify` and `status`).

By default `viewVerify` checks pure Git integrity (clean working tree, uniform branch, zero conflicts or in-progress operations) with zero external shell processes and records `verifiedCommit` in `session.properties`. External tools can opt into lifecycle commands via `--setup-cmd`, `--verify-cmd`, and `--pre-merge-cmd` (pass `none` to bypass a file-configured hook for one run), or via `.gitview.properties` (at the repo root or nested subpath) and uncommitted local hooks in `<gitCommonDir>/gitview.properties`:

```properties
# .gitview.properties or <gitCommonDir>/gitview.properties (all keys optional)
setup.command=...
verify.command=...
pre-merge.command=...
env.MY_FLAG=1
```

Hook commands receive `GIT_VIEW_SESSION`, `GIT_VIEW_SLOT`, `GIT_VIEW_REPO`, `GIT_VIEW_BRANCH`, `GIT_VIEW_BASE_BRANCH`, `GIT_VIEW_ROOT`, `GIT_VIEW_WORKDIR`, `GIT_VIEW_TARGET_REPO`, and `GIT_VIEW_SCRATCH_DIR` (outside the worktree).

Next up: [Versioning, releases, backports, and publishing](releases-and-backports.md#versioning-releases-backports-and-publishing).
