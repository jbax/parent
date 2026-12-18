# Partial views and isolated git worktrees

Large multi-module workspaces slow down IDEs and make parallel branch work messy. `parent` gives you three ways to narrow your focus: filter one gradle command, save a smaller IDE view folder, or create an isolated git worktree clone that edits, tests, syncs, and merges cleanly.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Filtering one gradle command

Problem: you want to run tests on one or two modules without gradle loading all 30+ projects in your workspace.

Property:
- `-Preactor.view=<module[,module]>` loads only the named module(s) plus their main and test project dependencies
- `-Preactor.view.dependents` reverses direction to load everything that depends on `<module>`

Examples:

```bash
cd parent
./gradlew -Preactor.view=text test
./gradlew -Preactor.view=text,csv build
./gradlew -Preactor.view=base -Preactor.view.dependents test
```

Inspect which modules are loaded or export a dependency-ordered JSON plan:

```bash
./gradlew -Preactor.view=text reactorView
./gradlew reactorViewPlan -Preactor.plan.view=text -Preactor.plan.output=build/text-plan.json
```

What happens: gradle configures only the sliced modules (and when `reactor.view.auto=true`, direct `:module:task` commands do this automatically). `reactorView` confirms no project dependencies are missing, and `reactorViewPlan` writes the module list, edges, build order, cycle checks, and `planHash` to JSON.

## Creating a smaller IDE workspace

Problem: opening a 50-module workspace in intellij, VS Code, or eclipse is slow when you only edit one feature area.

Task and properties:
- `./gradlew createView --module=<mod[,mod]>` (or `--all` for a full-reactor view)
- `reactor.views.root` in [gradle/reactor.properties](../gradle/reactor.properties) or `gradle/reactor.local.properties` sets where views live (default `parent/build/views`; override with `--views-root=<dir>`)
- Optional flags: `--view-name=<name>`, `--dependents`, `--jvm-args="..."`, `--profile=<name>`, `--lock-profile`

Examples:

```bash
cd parent
./gradlew createView --module=text
./gradlew createView --module=base --view-name=base-dependents --dependents --jvm-args="-Xmx8g -XX:MaxMetaspaceSize=1g"
./gradlew createView --all
```

Run gradle inside the generated view (or open `<views-root>/text` in your IDE):

```bash
cd build/views/text
./gradlew projects
./gradlew :text:test
```

What happens:
- Creates `<views-root>/text/` with gradle wrapper files, `gradle.view.properties`, and `.view.json` (`kind=shared`).
- Edits write directly to your main workspace folders via `reactor.modules.dir`.
- Property, catalog, and build-plugin updates in `parent/` take effect automatically without copying `build-logic/` (only `settings.gradle.kts` edits require one re-run), and `gradle.view.properties` stays preserved.
- Safety guard: shared views block both `publish` and `publishToMavenLocal`.

## Isolating branch work with git worktrees

A git worktree checks out a second working copy of a git repository on a separate branch, sharing the same `.git` history.

Problem: you want to work on a feature branch (or run two branches in parallel) across several modules without stashing edits in your main workspace.

Tasks:
- `viewClone`: creates matching git worktrees on one uniform branch `view/<yyMMddHHmm>-<slug>` across every participating module (and private `<module>-tests` repos)
- `viewList` / `viewStatus`: shows health, branch drift, conflicts, and ahead/behind counts
- `viewSync`: rebases (or merges) every participant onto its base branch in dependency order
- `viewMerge`: merges modified repos back into their base branches atomically
- `viewRename` / `viewDestroy`: renames or deletes a clone safely

### 1. Create and work inside a clone

```bash
cd parent
./gradlew createView --module=text
./gradlew viewClone --source-view=text --slug=parser-rewrite
```

What happens:
- In a multi-repo workspace, `viewClone` creates a git worktree per module under `<views-root>/parser-rewrite/modules/` on branch `view/<yyMMddHHmm>-parser-rewrite`. If any repo fails setup, created worktrees and branches roll back automatically.
- In a single-repo monorepo, `viewClone` creates one shared git worktree while keeping `reactor.view=<targets>` so gradle configures only the sliced modules.
- In a nested multi-project build, `viewClone` puts the worktree under `modules/<repo>` and links shared gradle scaffolding so the clone and nested build stay in sync.
- Sets `reactor.version.qualifier=<yyMMddHHmm>` so local installs get timestamped versions like `1.0.14-2611251430`.

Edit, test, and commit only the modules you changed inside the clone:

```bash
cd build/views/parser-rewrite
./gradlew :text:test
./gradlew :base:publishToMavenLocal :text:publishToMavenLocal
git -C modules/base add -A && git -C modules/base commit -m "Add fast char scanner helper"
git -C modules/text add -A && git -C modules/text commit -m "Use fast char scanner in parser"
```

Safety guards inside clones:
- Every participant must stay on the clone's uniform branch with no detached `HEAD` or active merge/rebase; gradle blocks build/test tasks and prints the exact `git checkout` fix if any repo drifts (`viewStatus`, `viewDestroy`, `viewAddModule`, `viewRetireModule`, `help`, and `tasks` still run for repair).
- Clones block remote `publish`. To publish a backport, tag inside the clone with `prepareRelease` and publish from `viewFromTag` (see [Backporting to older java versions](releases-and-backports.md#backporting-to-older-java-versions)).

### 2. List views and check status

```bash
cd /path/to/my-workspace/parent
./gradlew viewList
./gradlew viewStatus --view=parser-rewrite
```

Both commands accept `--json` and `--views-root=<dir>`. `viewList` sorts most-recently-updated first and reports a status badge per view:

| State | Meaning |
|---|---|
| `clean` | No git or test problems detected |
| `failing-tests(N)` | `N` failing or errored tests in `build/test-results/TEST-*.xml` |
| `merge-conflict` | `.view-conflict.json` or `.git/MERGE_HEAD` exists |
| `rebase-in-progress` | `.git/rebase-merge` or `.git/rebase-apply` is active |
| `detached-head` | A worktree participant has a detached `HEAD` |
| `branch-drift` | A worktree participant switched away from the clone branch |
| `missing-worktree` | A recorded worktree folder is missing on disk |
| `reactor-repo-removed` | A backing repo was removed in the main workspace |
| `structural-refactor` | Modules were added (`viewAddModule`) or retired (`viewRetireModule`) in this clone |
| `corrupt-manifest` | `.view.json` cannot be parsed |

### 3. Sync with base branches (`viewSync`)

Pull new commits from each module's base branch in dependency order:

```bash
./gradlew viewSync --view=parser-rewrite
```

Optional flags: `--merge` (merge instead of rebase), `--fetch` (`git fetch origin <base>` first), `--diff` (open conflicts in your configured diff tool).

What happens: on conflict, `viewSync` stops before later modules and writes `.view-conflict.json`. Fix the conflict (or abort the rebase) and re-run `viewSync`; a clean run removes `.view-conflict.json`.

### 4. Merge back atomically (`viewMerge`)

Preview, verify, and merge modified repos back into their base branches (untouched repos with 0 commits are skipped):

```bash
./gradlew viewMerge --view=parser-rewrite --merge-dry-run
./gradlew viewMerge --view=parser-rewrite --verify
./gradlew viewMerge --view=parser-rewrite --auto-sync --verify
```

Optional flags:
- `--keep`: keep the clone after merging instead of deleting it
- `--push`: push merged base branches to `origin` (if push fails partway, keeps the clone and prints exact recovery commands)
- `--dump-over`: copy edited, added, and deleted files into clean main workspace folders as uncommitted changes without creating merge commits
- `--diff`: skip in-memory preflight and open a visual merge tool on conflict

What happens:
1. Acquires `.reactor-merge.lock`, checks clean clone and main repos, and rebases behind repos if `--auto-sync` is set (rolling back on conflict).
2. Runs an in-memory merge check across every modified repo before touching disk; any conflict aborts with zero repos modified and writes `.view-conflict.json`.
3. Runs verification when `--verify` is passed, merges each modified repo with `git merge --no-ff` (rolling back earlier repos with `git reset --hard` if a later merge fails), and deletes the clone unless `--keep` is set.

Optional conflict alerts in [gradle/reactor.properties](../gradle/reactor.properties) or `gradle/reactor.local.properties` (notification errors log a warning and never hide the git failure):

```properties
reactor.notify.inbox.dir=/var/spool/reactor-conflicts
reactor.notify.webhook.url=https://ops.acme.com/hooks/reactor
reactor.notify.webhook.allow-insecure=false
reactor.notify.timeout=3s
```

### 5. Rename or delete a clone

```bash
./gradlew viewRename --view=parser-rewrite --new-slug=scanner-v2
./gradlew viewDestroy --view=scanner-v2
./gradlew viewDestroy --view=scanner-v2 --force --keep-branches
```

What happens: `viewRename` renames the clone folder and every participant branch while keeping the original timestamp. `viewDestroy` refuses to delete uncommitted edits, unmerged commits, or active rebases unless you pass `--force` (`--keep-branches` deletes only the directories).

## Splitting and retiring modules safely

Problem: you want to create a brand-new module or remove an obsolete module inside a worktree clone and apply the whole structural change atomically on merge.

Tasks:
- `viewAddModule --view=<slug> --module=<name>` (optional `--base=<branch>` when base branches aren't uniform)
- `viewRetireModule --view=<slug> --module=<name>` (optional `--force`)
- `viewMerge --view=<slug> --verify --allow-retire` (optional `--purge-retired`)

Example:

```bash
./gradlew viewAddModule --view=parser-rewrite --module=text-format
# ... edit, remove references to legacy-text, and commit ...
./gradlew viewRetireModule --view=parser-rewrite --module=legacy-text
./gradlew viewMerge --view=parser-rewrite --allow-retire --merge-dry-run
./gradlew viewMerge --view=parser-rewrite --verify --allow-retire
```

What happens:
- `viewAddModule` creates or adopts `modules/text-format/` on the clone branch (rejecting names that already exist in the main workspace). Make at least one commit before merging.
- `viewRetireModule` removes the worktree and branch after verifying no uncommitted edits or unmerged commits remain.
- `viewMerge --allow-retire` scans the full workspace for leftover `project(":legacy-text")` references, merges modified repos, promotes added modules into the main workspace, and moves retired repos into `<reactor.modules.dir>/.retired/<name>-<yyMMddHHmmss>` (or deletes them with `--purge-retired`). Any failure rolls back every step.

### Handling modules added or removed in main while your clone was open

Check `viewStatus --view=feature-x` (use `--json` for `addedInClone`, `untrackedInClone`, `retiredInClone`, `removedInReactor`, `addedInReactor`), then sync:

- Archived repo with 0 clone commits: `./gradlew viewSync --view=feature-x --prune-removed --attach-new`
- Archived repo with unmerged clone commits: `viewSync` and `viewMerge` abort, write `.view-conflict.json`, and print a `git format-patch` command to salvage your commits
- Repo deleted manually with `rm -rf`: copy needed files out of `<clone>/modules/<name>`, then run `./gradlew viewSync --view=feature-x --prune-removed --force`

## Standalone git worktrees for any repo

Problem: you want isolated, verifiable git worktree sessions in a maven, rust, go, python, or docs repository without migrating its build to gradle.

Command: run [bin/view-clone](../bin/view-clone) (POSIX `sh`, symlinkable onto `PATH`) or [bin/view-clone.cmd](../bin/view-clone.cmd) (Windows) inside any git repo, subdirectory, or multi-repo folder.

Example:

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

Optional lifecycle hooks can be passed via `--setup-cmd`, `--verify-cmd`, `--pre-merge-cmd` (`none` skips a file hook for one run), or stored in `.gitview.properties` / `<gitCommonDir>/gitview.properties`:

```properties
setup.command=...
verify.command=...
pre-merge.command=...
env.MY_FLAG=1
```

Hooks receive `GIT_VIEW_SESSION`, `GIT_VIEW_SLOT`, `GIT_VIEW_REPO`, `GIT_VIEW_BRANCH`, `GIT_VIEW_BASE_BRANCH`, `GIT_VIEW_ROOT`, `GIT_VIEW_WORKDIR`, `GIT_VIEW_TARGET_REPO`, and `GIT_VIEW_SCRATCH_DIR`.

What happens: omitting `--session` and `--target` picks up the active session from your current directory. `view-clone verify` checks git cleanliness, uniform branches, and zero active conflicts, runs any `verify.command`, and records the verified commit before `view-clone merge --verify` merges changes back.

Next up: [Versioning, releases, and publishing](releases-and-backports.md#versioning-releases-and-publishing).
