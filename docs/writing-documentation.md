# Writing live documentation with `render-docs`

Documentation drifts quickly: classes get renamed, configuration keys move, code examples stop compiling, and links break.

Every module in this reactor - and `parent` itself - automatically receives the `render-docs` gradle task implemented in [RenderDocsTask.kt](../build-logic/src/main/kotlin/org/jbax/RenderDocsTask.kt). Instead of writing final markdown by hand, you write markdown **templates** with directives that resolve real files, verify section headings, inject live code snippets directly from compiling source files, and embed images from the same module or any other module in the reactor. Any broken link, missing heading, missing code marker, or missing property **fails the gradle build**.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Step 1: Organize your module's templates

Place markdown template files inside `docs/templates/` in any module (customizable via `reactor.docs.templates.dir` and `reactor.docs.output.dir` in [gradle/reactor.properties](../gradle/reactor.properties)):

```text
my-module/
  docs/
    assets/
      architecture.png           # Source images/diagrams
    templates/
      README.md                  # Renders to my-module/README.md (github repo root)
      getting-started.md         # Renders to my-module/docs/getting-started.md
      advanced/
        performance.md           # Renders to my-module/docs/advanced/performance.md
  src/
    main/java/...
    test/java/...
```

Two output rules keep repositories tidy:

- `docs/templates/README.md` always renders to the project root (`<module>/README.md`) so git hosts display it automatically
- Every other template under `docs/templates/` renders to `<module>/docs/<relative-path>.md`
- Any module without a `docs/templates/` folder is skipped cleanly as a no-op

### Running `render-docs`

```bash
cd parent

# Render documentation for parent and every module that defines docs/templates/
./gradlew render-docs

# Render parent's documentation only
./gradlew :render-docs

# Render a single module's documentation
./gradlew :text:render-docs
```

## Step 2: Verified file and cross-module links (`@@LINK`)

Use `@@LINK(target)` or `@@LINK(target, custom label)` anywhere in prose to generate a verified markdown link.

### Linking inside the same module

You can reference a file by relative path, simple filename, or class name (`.java` and `.kt` extensions are inferred automatically):

```markdown
Edit @@LINK(gradle/reactor.properties) before running your first build.
See @@LINK(RenderDocsTask, the docs renderer) for implementation details.
```

Rendered output:

- Edit [gradle/reactor.properties](../gradle/reactor.properties) before running your first build
- See [the docs renderer](../build-logic/src/main/kotlin/org/jbax/RenderDocsTask.kt) for implementation details

### Linking across modules in the reactor

Because `render-docs` knows every sibling module in the workspace, a guide in `:app` (or `:doc`) can link directly to files or classes in `:core` or `:base` using either `module:target` or `:module/path` syntax:

```markdown
See @@LINK(core:Greeter, Greeter.java) for the greeting implementation.
Check @@LINK(:base/src/main/java/com/acme/base/Strings.java, Strings).
```

If two files share the same simple name, `render-docs` fails the build and lists every candidate so you can disambiguate with a package name (`com.acme.core.Greeter`), path (`core/src/main/java/...`), or module prefix (`core:Greeter`).

By default (`reactor.docs.link.mode=relative`), links use clean relative paths (`../core/src/...`). Set `reactor.docs.link.mode=scm` (with `reactor.scm.url` and `reactor.docs.scm.branch`) to emit hosted git browse URLs for cross-module links while still verifying that the target file exists locally on disk.

## Step 3: Verified section links (`@@SECTION_LINK`)

Use `@@SECTION_LINK(...)` to link to headings in the same document or in another template page:

```markdown
Jump down to @@SECTION_LINK(Step 4: Injecting live code and config snippets).
Or read @@SECTION_LINK(views-and-worktrees.md, Part 3: Full end-to-end isolated git worktree workflow).
```

`render-docs` verifies that the heading actually exists in the target file and generates the exact github anchor slug. Rename a heading later and the build fails immediately until the link is updated.

## Step 4: Injecting live code and config snippets

Put real, compiling tutorial examples inside `src/test/java` (or `src/main/java`) and inject them straight into your markdown guides so your documentation examples are always compiled and tested.

### 1. Injecting a method body (`@@INCLUDE_METHOD`) with `##CODE_START`, `##CODE_END`, and `##REWRITE_AS`

Write a compiling test method in `src/test/java/com/acme/text/ParserExamples.java`:

```java
package com.acme.text;

public class ParserExamples {
	public void parseSample() {
		// ##CODE_START
		String input = loadTestFixture(); // ##REWRITE_AS String input = "a,b,c";
		var result = CsvParser.parse(input);
		System.out.println(result.size());
		// ##CODE_END
	}
	// ##CLASS_END
}
```

Then reference it in your markdown template on its own line:

```markdown
@@INCLUDE_METHOD(ParserExamples.parseSample)
```

`render-docs`:

1. Locates `ParserExamples.java` (in this module or another module via `text:ParserExamples.parseSample`)
2. Extracts everything between `##CODE_START` and `##CODE_END`
3. Replaces any line containing `##REWRITE_AS` with the clean documentation snippet after `##REWRITE_AS` (preserving indentation)
4. Strips common leading indentation, converts tabs to 2 spaces for readable markdown rendering, and wraps the result in a fenced `java` code block:

```java
String input = "a,b,c";
var result = CsvParser.parse(input);
System.out.println(result.size());
```

### 2. Injecting an entire class (`@@INCLUDE_CLASS`)

```markdown
@@INCLUDE_CLASS(ParserExamples)
```

Extracts from the `class` / `interface` / `enum` / `record` / `object` declaration up to `##CLASS_END` (or end of file if `##CLASS_END` is omitted).

### 3. Injecting named snippets from any file (`@@INCLUDE_SNIPPET`)

Works with java, Kotlin, `.properties`, `.toml`, `.yml`, `.xml`, or any text file using `##CODE_START:<tag>` and `##CODE_END:<tag>`:

```markdown
@@INCLUDE_SNIPPET(gradle/reactor.properties, my-section)
```

### 4. Injecting full files, top-N lines, or line ranges (`@@INCLUDE_CONTENT`)

```markdown
# Entire file:
@@INCLUDE_CONTENT(templates/reactor.properties.public)

# First 10 lines (appends "..." if truncated):
@@INCLUDE_CONTENT(gradle/reactor.properties, 10)

# Exact line range (1-based inclusive):
@@INCLUDE_CONTENT(gradle/reactor.properties, 1, 8)
```

For example, the snippet below is injected live from [templates/reactor.properties.public](../templates/reactor.properties.public) right now during `./gradlew :render-docs`:

```public
# Public single-repo profile overrides (copy to gradle/reactor.properties alongside
# templates/reactor.properties.common copied to gradle/reactor.common.properties).

# Root Gradle project name shown in IDEs and build logs (e.g. acme-csv).
reactor.name=example-module

# Disable local manifest/changelog recording in standalone public builds (boolean).
reactor.publish.record-manifest=false

# Allow modules without a TestNG suite XML to pass test configuration in public builds (boolean; used when reactor.test.framework=testng).
reactor.test.require-suite=false

# Keep sibling multi-project composite discovery disabled in standalone public builds (boolean).
reactor.nested.builds=false
```

## Step 5: Composing pages, embedding images, and live properties

### Inlining shared markdown fragments (`@@RENDER_CONTENT`)

To reuse a shared notice, installation header, or boilerplate section across multiple guides:

```markdown
@@RENDER_CONTENT(docs/templates/partials/prerequisites.md)
```

Directives inside the included fragment are expanded recursively, and cyclic includes fail the build immediately.

### Embedding images and diagrams (`@@EMBED`)

Reference an image from the current module or any other module in the reactor:

```markdown
@@EMBED(docs/assets/coupling-viewer-weak.png, Coupling Viewer Weak Dependencies)
@@EMBED(other-module:docs/assets/diagram.png, System Diagram)
```

`render-docs` verifies the source asset exists, copies it into `<module>/docs/resources/` (namespaced by module name for cross-module assets so filenames never collide), and emits a verified relative markdown image link.

### Live properties and module version (`@@PROPERTY` and `[version]`)

Never hardcode version numbers or JDK numbers across docs:

- `@@PROPERTY(reactor.target.jdk)` substitutes the live value from `reactor.properties` (currently **27**)
- `@@PROPERTY(libs.versions.java)` substitutes the live version alias from [gradle/libs.versions.toml](../gradle/libs.versions.toml) (currently **27**)
- `[version]` substitutes the current module's resolved gradle version

### Writing literal directives in tutorials

Any directive or `[version]` placed inside inline backticks (such as `` `@@LINK(foo)` ``) or inside fenced ```` ``` ```` code blocks is preserved literally without expansion, which makes writing guides about directives straightforward.

## Step 6: Build-failure guarantees

Every execution of `render-docs` enforces the following checks and reports **all** violations together with file path, line number, and available targets/sections before failing the build:

- missing target file or unknown module prefix in `@@LINK`, `@@INCLUDE_*`, `@@RENDER_CONTENT`, or `@@EMBED`
- ambiguous bare filename matching multiple files
- missing section heading in `@@SECTION_LINK` (same-page or cross-page)
- missing `##CODE_START`, `##CODE_END`, or tagged snippet markers
- out-of-bounds line range in `@@INCLUDE_CONTENT`
- unknown property key in `@@PROPERTY(...)`
- unknown `@@DIRECTIVE(...)` name
- cyclic `@@RENDER_CONTENT(...)` includes
- any broken relative markdown link `[text](path)` or `#anchor` anywhere in the final rendered output

## Step 7: Direct-edit protection, `--check` mode, and optional release checks

### Rescuing accidental direct edits to rendered docs

Because `README.md` and `docs/*.md` are generated from `docs/templates/*.md`, editing a rendered file directly would normally get wiped out the next time someone runs `render-docs`.

[render-docs](../build-logic/src/main/kotlin/org/jbax/RenderDocsTask.kt) prevents that data loss automatically:

1. Each successful run saves SHA-256 hashes of every template and rendered file in `build/render-docs/state.properties`. On the next run, if a rendered file no longer matches what its template produces, `render-docs` checks both `git status` and `state.properties`: clean committed rendered files never overwrite newer template edits (even if `state.properties` is stale), and if both the template and the rendered file were edited locally, `render-docs` stops with a conflict error instead of overwriting your template.
2. When a direct edit is found, `render-docs` keeps every unchanged `@@...` directive output as an anchor, copies your non-injected prose edits back into `docs/templates/*.md`, and leaves every `@@LINK`, `@@SECTION_LINK`, `@@INCLUDE_*`, `@@PROPERTY`, and `@@EMBED` directive intact.
3. If a direct edit touched a generated code block or an inline directive line, `render-docs` preserves the original directive in the template and lists every line it could not backport.
4. Whenever a direct edit is detected, `render-docs` **fails the build** so you can inspect the rescued diff in `docs/templates/*.md` and then re-run `./gradlew render-docs` to regenerate cleanly.

### Checking for drift with `--check`

To verify in CI (or before pushing) that every rendered markdown file is present and up to date with its template without rewriting rendered output files, run:

```bash
./gradlew render-docs --check
```

Or for a single module:

```bash
./gradlew :text:render-docs --check
```

`--check` fails if a rendered document is missing, out of date with its template, or directly edited (still rescuing any direct non-injected prose edits back into the template before failing).

### Property-driven checks before publishing, exporting, and releasing

Nothing in the build plugins forces `render-docs` to run during publishing, exporting, or releasing - every check is controlled strictly by properties in [gradle/reactor.properties](../gradle/reactor.properties):

| Property | Default in `reactor.properties` | What it controls |
|---|---|---|
| `reactor.publish.tasks` | `render-docs` | Comma-separated module tasks run before remote `publish` / `PublishToMavenRepository`. Whenever `render-docs` is listed, gradle runs it in `--check` mode automatically. Remove `render-docs` or set `reactor.publish.tasks=` to skip. |
| `reactor.export.check-docs` | `true` | Runs `render-docs` in `--check` mode before [publicExport](../build-logic/src/main/kotlin/org/jbax/PublicExportTask.kt) copies files into the export directory. Set `false` to disable. |
| `reactor.release.prepare.tasks` | `render-docs,test,javadoc` | Comma-separated module tasks run by [prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt) before creating a release git tag (`render-docs` runs in `--check` mode when listed). Remove `render-docs` or set blank to skip. |
| `reactor.release.prepare.tasks.root` | `render-docs` | Comma-separated root tasks run by root `:prepareRelease` before tagging (`render-docs` runs in `--check` mode when listed). Set blank to run no tasks. |

If your project doesn't use `render-docs` at all, simply remove `render-docs` from those properties (or set `reactor.export.check-docs=false`) and none of those tasks will touch documentation.

Return to [Gradle reactor parent](../README.md#gradle-reactor-parent).
