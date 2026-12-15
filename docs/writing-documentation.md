# Writing live documentation with `render-docs`

Every module and `parent` itself gets the `render-docs` gradle task in [RenderDocsTask](../build-logic/src/main/kotlin/org/jbax/DocsTemplateRenderer.kt). Templates use directives to verify file paths, section headings, compiling code snippets, live properties, and embedded images, failing the build on any drift or broken link.

Back to [Gradle reactor parent](../README.md#gradle-reactor-parent).

## Step 1: Organize your module's templates

Place templates under `docs/templates/` (customizable via `reactor.docs.templates.dir` and `reactor.docs.output.dir` in [gradle/reactor.properties](../gradle/reactor.properties)):

```text
my-module/
  docs/
    assets/architecture.png      # Source images/diagrams
    templates/
      README.md                  # -> my-module/README.md
      getting-started.md         # -> my-module/docs/getting-started.md
      advanced/performance.md    # -> my-module/docs/advanced/performance.md
```

- `docs/templates/README.md` renders to `<module>/README.md`
- Other templates under `docs/templates/` render to `<module>/docs/<relative-path>.md`
- Modules lacking `docs/templates/` are skipped cleanly

```bash
cd parent
./gradlew render-docs         # parent + all modules with docs/templates/
./gradlew :render-docs        # parent only
./gradlew :text:render-docs   # single module
```

## Step 2: Verified file and cross-module links (`@@LINK`)

Use `@@LINK(target)` or `@@LINK(target, custom label)` by relative path, filename, or class name (`.java` and `.kt` extensions are inferred):

```markdown
Edit @@LINK(gradle/reactor.properties) before running your first build.
See @@LINK(DocsTemplateRenderer, the docs renderer) for implementation details.
```

Rendered output:

- Edit [gradle/reactor.properties](../gradle/reactor.properties) before running your first build
- See [the docs renderer](../build-logic/src/main/kotlin/org/jbax/DocsTemplateRenderer.kt) for implementation details

Link across sibling modules with `module:target` or `:module/path`:

```markdown
See @@LINK(core:Greeter, Greeter.java) for the greeting implementation.
Check @@LINK(:base/src/main/java/com/acme/base/Strings.java, Strings).
```

Ambiguous simple names fail the build with all candidates; disambiguate via package (`com.acme.core.Greeter`), path, or module prefix (`core:Greeter`). `reactor.docs.link.mode=relative` (default) emits relative paths; `scm` (with `reactor.scm.url` and `reactor.docs.scm.branch`) emits hosted git browse URLs while still verifying target files locally.

## Step 3: Verified section links (`@@SECTION_LINK`)

Link to same-page or cross-page headings (verified against target headings and converted to github anchor slugs):

```markdown
Jump down to @@SECTION_LINK(Step 4: Injecting live code and config snippets).
Or read @@SECTION_LINK(views-and-worktrees.md, Part 3: Full end-to-end isolated git worktree workflow).
```

## Step 4: Injecting live code and config snippets

Inject code directly from compiling `src/test/java` or `src/main/java` files.

### 1. Injecting a method body (`@@INCLUDE_METHOD`)

Mark the extracted body with `##CODE_START`, `##CODE_END`, and optional `##REWRITE_AS <clean line>`:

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

Directive on its own line (cross-module via `text:ParserExamples.parseSample`):

```markdown
@@INCLUDE_METHOD(ParserExamples.parseSample)
```

`render-docs` extracts lines between `##CODE_START` and `##CODE_END`, applies `##REWRITE_AS`, strips common indentation, converts tabs to 2 spaces, and wraps in a `java` fence:

```java
String input = "a,b,c";
List<String> result = CsvParser.parse(input);
System.out.println(result.size());
```

### 2. Injecting an entire class (`@@INCLUDE_CLASS`)

```markdown
@@INCLUDE_CLASS(ParserExamples)
```

Extracts from the type declaration (`class`, `interface`, `enum`, `record`, `object`) to `##CLASS_END` or EOF.

### 3. Injecting named snippets (`@@INCLUDE_SNIPPET`)

Works in any text file using `##CODE_START:<tag>` and `##CODE_END:<tag>`:

```markdown
@@INCLUDE_SNIPPET(gradle/reactor.properties, my-section)
```

### 4. Injecting full files, top-N lines, or line ranges (`@@INCLUDE_CONTENT`)

```markdown
@@INCLUDE_CONTENT(templates/reactor.properties.public)          # full file
@@INCLUDE_CONTENT(gradle/reactor.properties, 10)                # first 10 lines
@@INCLUDE_CONTENT(gradle/reactor.properties, 1, 8)              # 1-based inclusive range
```

Live example from [templates/reactor.properties.public](../templates/reactor.properties.public):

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

## Step 5: Composing pages, embedding images, and live properties

- **Shared fragments (`@@RENDER_CONTENT`):** `@@RENDER_CONTENT(docs/templates/partials/prerequisites.md)` expands nested directives recursively and fails on cycles
- **Images (`@@EMBED`):** `@@EMBED(docs/assets/coupling-viewer-weak.png, Alt)` or `@@EMBED(other-module:docs/assets/diagram.png, Alt)` verifies the asset exists and emits a direct relative link
- **Live properties and version:**
  - `@@PROPERTY(reactor.target.jdk)` -> live `reactor.properties` value (**27**)
  - `@@PROPERTY(libs.versions.java)` -> live version alias from [gradle/libs.versions.toml](../gradle/libs.versions.toml) (**27**)
  - `[version]` -> resolved module version
- **Literal directives:** directives and `[version]` inside inline backticks (`` `@@LINK(foo)` ``) or fenced code blocks stay unexpanded

## Step 6: Build-failure guarantees

`render-docs` reports every violation with file path, line number, and available candidates before failing:

- missing target file or unknown module prefix (`@@LINK`, `@@INCLUDE_*`, `@@RENDER_CONTENT`, `@@EMBED`)
- ambiguous bare filename
- missing heading in `@@SECTION_LINK`
- missing `##CODE_START`, `##CODE_END`, or tagged snippet markers
- out-of-bounds line range in `@@INCLUDE_CONTENT`
- unknown key in `@@PROPERTY(...)` or unknown `@@DIRECTIVE(...)`
- cyclic `@@RENDER_CONTENT(...)` includes
- broken relative markdown link `[text](path)` or `#anchor` in rendered output

## Step 7: Direct-edit protection, `--check` mode, and optional release checks

### Rescuing accidental direct edits to rendered docs

[render-docs](../build-logic/src/main/kotlin/org/jbax/DocsTemplateRenderer.kt) tracks SHA-256 hashes of templates and rendered files in `build/render-docs/state.properties`:

1. Compares rendered files against `git status` and `state.properties`: clean committed rendered files never overwrite newer template edits, and concurrent local edits to both template and rendered file stop with a conflict error
2. Backports non-injected prose edits into `docs/templates/*.md` using unchanged `@@...` directive outputs as anchors while keeping every directive intact (edits on generated code or directive lines are reported without overwriting the directive)
3. Fails the build whenever a direct edit is rescued so you can review the template diff and re-run `./gradlew render-docs`

### Checking for drift with `--check`

Verify rendered docs match templates in CI without modifying outputs (still rescuing direct prose edits before failing):

```bash
./gradlew render-docs --check
./gradlew :text:render-docs --check
```

### Property-driven checks before publishing, exporting, and releasing

Every hook is controlled by properties in [gradle/reactor.properties](../gradle/reactor.properties) (remove `render-docs` or set `false`/blank to disable):

| Property | Default | What it controls |
|---|---|---|
| `reactor.publish.tasks` | `render-docs` | Module tasks run before remote `publish` / `PublishToMavenRepository` (`render-docs` runs in `--check` mode) |
| `reactor.export.check-docs` | `true` | Runs `render-docs --check` before [publicExport](../build-logic/src/main/kotlin/org/jbax/ReactorRootTasks.kt) |
| `reactor.release.prepare.tasks` | `render-docs,test,javadoc` | Module tasks run by [prepareRelease](../build-logic/src/main/kotlin/org/jbax/PrepareReleaseTask.kt) before tagging |
| `reactor.release.prepare.tasks.root` | `render-docs` | Root tasks run by `:prepareRelease` before tagging |

Return to [Gradle reactor parent](../README.md#gradle-reactor-parent).
