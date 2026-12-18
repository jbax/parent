# Live documentation and API catalogs

Keep READMEs, tutorials, code snippets, links, and API summaries in sync with your codebase. Every module (and `parent` itself) gets `render-docs` for verified markdown templates, and every java module gets `generateApiCatalog` for per-module markdown API summaries.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Setting up template folders

Problem: hand-written READMEs go stale when files move, headings change, or code examples stop compiling.

Properties in [gradle/reactor.properties](../gradle/reactor.properties):
- `reactor.docs.templates.dir=docs/templates` (where you edit markdown templates)
- `reactor.docs.output.dir=docs` (where rendered non-README pages go)
- `reactor.docs.link.mode=relative` (`relative` for local repo links, or `scm` with `reactor.scm.url` and `reactor.docs.scm.branch` for hosted git links)

Example folder layout:

```text
my-module/
  docs/
    assets/architecture.png      # Source images and diagrams
    templates/
      README.md                  # renders to -> my-module/README.md
      getting-started.md         # renders to -> my-module/docs/getting-started.md
      advanced/performance.md    # renders to -> my-module/docs/advanced/performance.md
```

Run from `parent/`:

```bash
./gradlew render-docs         # parent + every module with docs/templates/
./gradlew :render-docs        # parent only
./gradlew :text:render-docs   # single module
```

What happens: `docs/templates/README.md` renders to `<module>/README.md`, all other templates render under `<module>/docs/`, and modules without `docs/templates/` are skipped cleanly.

## Linking files, sections, and tables of contents

Problem: file paths and `#section-anchors` silently break whenever you rename a file or heading.

Directives:
- `@@LINK(target)` or `@@LINK(target, label)`: links to a file by relative path, filename, or class name (`.java` and `.kt` extensions are inferred; link across sibling modules with `module:target` or `:module/path`)
- `@@SECTION_LINK(Heading)` or `@@SECTION_LINK(other-page.md, Heading)`: links to a verified heading on the same page or another template page
- `@@TOC`: inserts a verified table of contents on its own line

Examples:

```markdown
Edit @@LINK(gradle/reactor.properties) before running your first build.
See @@LINK(core:Greeter, Greeter.java) for the greeting class.
Jump to @@SECTION_LINK(Including live code and config files).
Read @@SECTION_LINK(views-and-worktrees.md, Isolating branch work with git worktrees).

@@TOC                                        # current page outline (H2..H3, default depth=3)
@@TOC(depth=2)                               # current page outline up to H2
@@TOC(migration.md, views-and-worktrees.md)  # multi-file titles + H2 sublists (default depth=2)
@@TOC(*, depth=3)                            # all other templates in docs/templates/ up to H3
```

What happens: `render-docs` verifies every file, heading, anchor, and `depth` (`1..6`) at build time. If a filename is ambiguous, the build fails and lists all matching candidates so you can disambiguate with a package, path, or `module:` prefix.

## Including live code and config files

Problem: copy-pasted code blocks drift away from real tests and config files.

Directives (placed on their own line; prefix with `module:` for cross-module includes):
- `@@INCLUDE_METHOD(ClassName.methodName)`: extracts lines between `// ##CODE_START` and `// ##CODE_END` from a compiling java/kotlin file
- `@@INCLUDE_CLASS(ClassName)`: extracts from the type declaration to `// ##CLASS_END` or end of file
- `@@INCLUDE_SNIPPET(path, tag)`: extracts lines between `##CODE_START:<tag>` and `##CODE_END:<tag>` in any text file
- `@@INCLUDE_CONTENT(path[, maxLines | startLine, endLine])`: injects a full file, first `N` lines, or 1-based inclusive line range

Example test method with `##REWRITE_AS` (swaps test fixture plumbing for clean user code in the rendered doc):

```java
package com.acme.text;

public class ParserExamples {
	public void parseSample() {
		// ##CODE_START
		String input = loadTestFixture(); // ##REWRITE_AS String input = "a,b,c";
		List<String> result = CsvParser.parse(input);
		System.out.println(result.size());
		// ##CODE_END
	}
	// ##CLASS_END
}
```

Template lines:

```markdown
@@INCLUDE_METHOD(ParserExamples.parseSample)
@@INCLUDE_SNIPPET(gradle/reactor.properties, my-section)
@@INCLUDE_CONTENT(templates/reactor.properties.public)
@@INCLUDE_CONTENT(gradle/reactor.properties, 1, 8)
```

What happens: `render-docs` extracts the snippet, applies `##REWRITE_AS`, strips shared indentation, converts tabs to 2 spaces, and wraps it in a fenced code block. Missing markers or out-of-bounds line ranges fail the build with file and line numbers.

Live example injected from [templates/reactor.properties.public](../templates/reactor.properties.public):

```public
# Public single-repo overrides (copy to gradle/reactor.properties alongside reactor.common.properties).

# Root project name shown in IDEs and logs.
reactor.name=example-module

# Skip local manifest and changelog updates in standalone public builds.
reactor.publish.record-manifest=false

# Allow standalone public builds without a TestNG suite XML.
reactor.test.require-suite=false

# Disable sibling multi-project build discovery in standalone public builds.
reactor.nested.builds=false
```

## Embedding images, shared fragments, and live values

Directives:
- `@@EMBED(docs/assets/diagram.png, Alt text)` (or `other-module:docs/assets/diagram.png`): checks the image exists and emits a relative link
- `@@RENDER_CONTENT(docs/templates/partials/prerequisites.md)`: includes a shared markdown fragment and expands its directives recursively (fails on cycles)
- `@@PROPERTY(reactor.target.jdk)` -> live property value (**27**)
- `@@PROPERTY(libs.versions.java)` -> live version catalog value (**27**)
- `[version]` -> resolved module version

What happens: every missing asset, unknown property key, unknown directive, or broken relative link/anchor in the rendered output fails the build. Directives and `[version]` inside inline backticks (`` `@@LINK(foo)` ``) or fenced code blocks stay literal.

## Checking docs in CI and before releases

Problem: someone forgets to run `render-docs` after editing a template, or accidentally edits a rendered `README.md` directly.

### Verifying freshness (`--check`)

```bash
./gradlew render-docs --check
./gradlew :text:render-docs --check
```

What happens: fails the build if any rendered file differs from its template, without overwriting rendered files.

### Accidental direct-edit rescue

What happens if someone edits rendered `README.md` directly instead of `docs/templates/README.md`:
- `render-docs` tracks template and output hashes in `build/render-docs/state.properties` alongside `git status`.
- Clean committed rendered files never overwrite newer template edits, and simultaneous local edits to both files stop with a conflict error.
- Unintentional prose edits in a rendered file are copied back into `docs/templates/*.md` while keeping every `@@...` directive intact, then the build fails so you can inspect the template diff and re-run `./gradlew render-docs`.

### Automatic checks before publish, export, and release

Properties in [gradle/reactor.properties](../gradle/reactor.properties) (remove `render-docs` or set `false`/blank to disable):

| Property | Default | What it controls |
|---|---|---|
| `reactor.publish.tasks` | `render-docs` | Module tasks run before remote `publish` (`render-docs` runs in `--check` mode) |
| `reactor.export.check-docs` | `true` | Runs `render-docs --check` before `publicExport` |
| `reactor.release.prepare.tasks` | `render-docs,test,javadoc` | Module tasks run by `prepareRelease` before tagging |
| `reactor.release.prepare.tasks.root` | `render-docs` | Root tasks run by `:prepareRelease` before tagging |

## Generating markdown API catalogs

Problem: you want a clean, up-to-date markdown summary of every public class, method, and first-line `///` javadoc comment in each java module, plus an optional index page listing all modules.

Properties in [gradle/reactor.properties](../gradle/reactor.properties):

| Property | Default | What it controls |
|---|---|---|
| `reactor.api-catalog.dir` | blank (`<module>/build/api-catalog`) | Folder where `<module>.md` catalogs are written (a non-blank path resolves relative to `parent`, so views share one folder) |
| `reactor.api-catalog.index.file` | blank (disabled) | Existing markdown file whose generated index block gets updated automatically |
| `reactor.api-catalog.index.start-marker` | `<!-- GENERATED-API-CATALOGS:START -->` | Start marker for the generated index block |
| `reactor.api-catalog.index.end-marker` | `<!-- GENERATED-API-CATALOGS:END -->` | End marker for the generated index block |

Example:

```bash
./gradlew :text:generateApiCatalog
./gradlew generateApiCatalog
```

What happens:
- Compiles the module, inspects the compiled classes and `///` javadoc summaries in `src/main/java` (without loading classes into the JVM), and writes `<module>.md`.
- When `module-info.java` is present, includes only unqualified exported packages.
- If `reactor.api-catalog.index.file` points to an existing markdown file containing both markers, safely updates the block between them even during parallel module builds.

Return to [Gradle reactor parent](../README.md#gradle-reactor-parent).
