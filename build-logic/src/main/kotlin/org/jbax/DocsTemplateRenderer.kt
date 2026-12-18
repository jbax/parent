package org.jbax

import org.commonmark.node.*
import org.commonmark.parser.*
import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.file.*
import org.gradle.api.logging.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*

/// Immutable request describing one documentation rendering or `--check` verification run.
internal data class RenderDocsRequest(
	val projDir: File,
	val reactorRoot: File,
	val buildRoot: File,
	val ignored: Set<String>,
	val templatesRel: String,
	val outputRel: String,
	val version: String,
	val props: Map<String, String>,
	val linkModeVal: String?,
	val scmBaseVal: String?,
	val scmBranchVal: String?,
	val checkOnlyMode: Boolean,
	val logger: Logger
)

internal sealed class TemplateSegment {
	data class Prose(val templateLines: List<String>) : TemplateSegment()
	data class Injected(val lineNo: Int, val templateLine: String, val renderedLines: List<String>) : TemplateSegment()
}

internal data class HeadingInfo(val title: String, val normalizedKey: String, val slug: String, val level: Int = 1)

internal data class RenderedDocument(val rendered: String, val segments: List<TemplateSegment>)

internal data class ReverseSyncResult(val updatedTemplateLines: List<String>, val proseChanged: Boolean, val unbackportableEdits: List<String>)

/// Renders Markdown documentation templates with verified links, live snippets, properties, and embedded assets.
/// Detects direct edits to rendered docs via `build/render-docs/state.properties` and `git status` without overwriting
/// newer template edits, and supports `--check` drift verification.
abstract class RenderDocsTask : DefaultTask() {
	@get:Internal abstract val projectRootDir: DirectoryProperty
	@get:Internal abstract val reactorRootDir: DirectoryProperty
	@get:Internal abstract val buildRootDir: DirectoryProperty
	@get:Input abstract val ignoredDirs: SetProperty<String>
	@get:Input abstract val templatesRelativeDir: Property<String>
	@get:Input abstract val outputRelativeDir: Property<String>
	@get:Input abstract val docVersion: Property<String>
	@get:Input abstract val propertiesMap: MapProperty<String, String>
	@get:Input @get:Optional abstract val linkMode: Property<String>
	@get:Input @get:Optional abstract val scmBaseUrl: Property<String>
	@get:Input @get:Optional abstract val scmBranch: Property<String>
	@get:Input @get:Optional abstract val checkOnly: Property<Boolean>

	@Option(option = "check", description = "Fail if rendered docs differ from templates (after rescuing any direct prose edits).")
	fun setCheckOption(value: Boolean) { checkOnly.set(value) }

	/// Renders or checks all Markdown templates under `templatesRelativeDir` and verifies every link and anchor.
	@TaskAction
	fun renderDocs() {
		renderAndVerify(RenderDocsRequest(
			projDir = projectRootDir.canonical,
			reactorRoot = reactorRootDir.canonical,
			buildRoot = buildRootDir.canonical,
			ignored = ignoredDirs.get(),
			templatesRel = templatesRelativeDir.get(),
			outputRel = outputRelativeDir.get(),
			version = docVersion.get(),
			props = propertiesMap.get(),
			linkModeVal = linkMode.orNull,
			scmBaseVal = scmBaseUrl.orNull,
			scmBranchVal = scmBranch.orNull,
			checkOnlyMode = checkOnly.isTrue,
			logger = logger
		))
	}

	companion object {
		internal fun renderAndVerify(request: RenderDocsRequest) { DocsTemplateRenderer(request).execute() }
	}
}

/// Registers the `render-docs` task on any reactor project (parent or module).
fun Project.registerRenderDocsTask() {
	if (tasks.findByName(ReactorConfig.TASK_RENDER_DOCS) != null) return
	val config = getReactorConfig()
	val docProps = collectDocProperties()
	val docVersionProp = objects.property(String::class.java).convention(project.version.toString())
	gradle.projectsEvaluated {
		docVersionProp.set(project.version.toString())
		docVersionProp.finalizeValue()
	}
	tasks.register(ReactorConfig.TASK_RENDER_DOCS, RenderDocsTask::class.java) {
		group = "documentation"
		description = "Renders Markdown documentation templates with verified links, snippets, and assets."
		projectRootDir.set(project.projectDir)
		reactorRootDir.set(project.reactorModulesRoot())
		buildRootDir.set(project.rootDir)
		ignoredDirs.set(project.reactorIgnoredDirs())
		templatesRelativeDir.set(config.docsTemplatesDir)
		outputRelativeDir.set(config.docsOutputDir)
		docVersion.set(docVersionProp)
		propertiesMap.set(docProps)
		linkMode.set(config.docsLinkMode)
		scmBaseUrl.set(config.value(ReactorConfig.KEY_SCM_URL))
		scmBranch.set(config.docsScmBranch)
		checkOnly.convention(false)
	}
}

internal fun Project.collectDocProperties(): Map<String, String> = getReactorConfig().allValues().toMutableMap().also { docProps ->
	extensions.findByType(VersionCatalogsExtension::class.java)?.find(ReactorConfig.CATALOG_LIBS)?.ifPresent { catalog ->
		catalog.versionAliases.forEach { alias -> catalog.findVersion(alias).ifPresent { v -> docProps["libs.versions.$alias"] = v.requiredVersion } }
	}
}

/// Expands Markdown documentation templates (`@@INCLUDE_*`, `@@RENDER_CONTENT`, `@@EMBED`, `@@TOC`, `@@LINK`, `@@SECTION_LINK`, `@@PROPERTY`)
/// and verifies every generated relative link and heading anchor.
internal class DocsTemplateRenderer(private val request: RenderDocsRequest) {
	private data class TemplateUnit(val lineNo: Int, val templateLine: String, var isInjected: Boolean, var renderedLines: List<String>)
	private data class ExpandedTemplate(val template: File, val destFile: File, val units: List<TemplateUnit>, val headings: List<HeadingInfo>)

	private val templatesDir = resolvePath(request.projDir, request.templatesRel).canonicalFile
	private val outputDir = resolvePath(request.projDir, request.outputRel).canonicalFile
	private val errors = mutableListOf<String>()
	private var curTemplate: File = request.projDir
	private var curLine: Int = 0
	private val resolver by lazy { DocsFileResolver(request.projDir, discoverSearchRoots(), ::err) }
	private var allTemplates: List<File> = emptyList()

	private inline fun <T> at(template: File, lineNo: Int, block: () -> T): T {
		val prevTemplate = curTemplate
		val prevLine = curLine
		curTemplate = template
		curLine = lineNo
		return try { block() } finally { curTemplate = prevTemplate; curLine = prevLine }
	}

	private fun err(message: String) { errors += "${curTemplate.invariantRelativePath(request.projDir)}:$curLine: $message" }

	private fun errOpts(message: String, label: String, options: List<String>, limit: Int = 20) = err(message + DocsFileResolver.formatDocOptions(label, options, limit))

	fun execute() {
		if (!templatesDir.isDirectory) { request.logger.info("render-docs: no template directory at {}, skipping", templatesDir); return }
		val templates = templatesDir.walkTopDown().filter { it.isFile && it.extension.equals("md", ignoreCase = true) }.sortedBy { it.relativeTo(templatesDir).unixPath }.toList()
		if (templates.isEmpty()) { request.logger.info("render-docs: no Markdown templates under {}, skipping", templatesDir); return }
		allTemplates = templates

		val expandedByTemplate = LinkedHashMap<File, ExpandedTemplate>()
		val headingsByDest = LinkedHashMap<File, List<HeadingInfo>>()
		templates.forEach { template ->
			val destFile = destinationFor(template)
			val expanded = expandTemplate(template, destFile, linkedSetOf(template.canonicalFile))
			expandedByTemplate[template.canonicalFile] = expanded
			headingsByDest[destFile.canonicalFile] = expanded.headings
		}

		val renderedByTemplate = LinkedHashMap<File, Pair<File, RenderedDocument>>()
		expandedByTemplate.values.forEach { expanded -> renderedByTemplate[expanded.template] = expanded.destFile to finalizeTemplate(expanded, expandedByTemplate) }

		renderedByTemplate.forEach { (template, pair) ->
			verifyRelativeLinks(template, pair.first, pair.second.rendered, expandedByTemplate.getValue(template.canonicalFile).headings, headingsByDest)
		}

		if (errors.isNotEmpty()) fail("render-docs failed with ${errors.size} validation error(s):\n" + errors.joinToString("\n") { "  - $it" })
		DocsReverseSync.reconcileAndWrite(request.projDir, templatesDir, renderedByTemplate, request.checkOnlyMode, request.logger)
	}

	private fun destinationFor(template: File): File {
		val rel = template.relativeTo(templatesDir).unixPath
		return if (rel == "README.md") request.projDir / "README.md" else outputDir / rel
	}

	private fun discoverSearchRoots(): Map<String, File> = LinkedHashMap<String, File>().apply {
		put(request.projDir.name, request.projDir)
		putIfAbsent(request.buildRoot.name, request.buildRoot)
		if (request.reactorRoot.isDirectory) discoverReactorModules(request.reactorRoot, request.ignored).forEach { dir -> putIfAbsent(dir.name, dir.canonicalFile) }
	}

	private fun forEachMarkdownLine(lines: List<String>, onFence: (Int, String) -> Unit = { _, _ -> }, action: (Int, String) -> Unit) {
		var inFence = false
		lines.forEachIndexed { idx, line ->
			val lineNo = idx + 1
			if (line.trim().startsWith("```")) { inFence = !inFence; onFence(lineNo, line) }
			else if (inFence) onFence(lineNo, line)
			else action(lineNo, line)
		}
	}

	private fun expandTemplate(template: File, destFile: File, activeStack: MutableSet<File>): ExpandedTemplate {
		val units = mutableListOf<TemplateUnit>()
		forEachMarkdownLine(template.readUtf8Lines(), onFence = { lineNo, rawLine -> units += TemplateUnit(lineNo, rawLine, false, listOf(rawLine)) }) { lineNo, rawLine ->
			at(template, lineNo) {
				val trimmed = rawLine.trim()
				if (trimmed == "@@TOC" || trimmed.startsWith("@@TOC(")) {
					units += TemplateUnit(lineNo, rawLine, true, listOf(trimmed))
				} else if (trimmed.startsWith("@@") && KNOWN_INLINE_DIRECTIVES.none { trimmed.startsWith("@@$it(") }) {
					val blockOut = StringBuilder()
					handleBlockDirective(blockOut, trimmed, destFile, activeStack)
					units += TemplateUnit(lineNo, rawLine, true, splitNormalizedLines(normalizeNewlines(blockOut.toString())))
				} else {
					val resolved = resolveInlineDirectives(rawLine, destFile)
					units += TemplateUnit(lineNo, rawLine, resolved != rawLine, listOf(resolved))
				}
			}
		}
		return ExpandedTemplate(template, destFile, units, extractHeadings(units.flatMap { it.renderedLines }.joinToString("\n")))
	}

	private fun finalizeTemplate(expanded: ExpandedTemplate, expandedByTemplate: Map<File, ExpandedTemplate>): RenderedDocument {
		var inFence = false
		expanded.units.forEach { unit ->
			val updatedLines = at(expanded.template, unit.lineNo) {
				if (unit.isInjected && unit.renderedLines.size == 1 && (unit.renderedLines[0] == "@@TOC" || unit.renderedLines[0].startsWith("@@TOC("))) {
					renderTocDirective(unit.renderedLines[0], expanded, expandedByTemplate)
				} else {
					unit.renderedLines.map { line ->
						if (line.trim().startsWith("```")) { inFence = !inFence; line }
						else if (inFence) line
						else resolveSectionLinksInLine(line, expanded.headings, expanded.template, expanded.destFile, expandedByTemplate)
					}
				}
			}
			if (updatedLines != unit.renderedLines) { unit.isInjected = true; unit.renderedLines = updatedLines }
		}

		val segments = mutableListOf<TemplateSegment>()
		val proseBuffer = mutableListOf<String>()
		fun flushProse() { if (proseBuffer.isNotEmpty()) { segments += TemplateSegment.Prose(proseBuffer.toList()); proseBuffer.clear() } }
		expanded.units.forEach { unit ->
			if (unit.isInjected) { flushProse(); segments += TemplateSegment.Injected(unit.lineNo, unit.templateLine, unit.renderedLines) }
			else proseBuffer += unit.templateLine
		}
		flushProse()
		return RenderedDocument(expanded.units.flatMap { it.renderedLines }.joinToString("\n").trimEnd('\n') + "\n", segments)
	}

	private fun handleBlockDirective(out: StringBuilder, line: String, destFile: File, activeStack: MutableSet<File>) {
		val match = DIRECTIVE_CALL.matchEntire(line) ?: return err("Invalid directive syntax: $line")
		val directive = match.groupValues[1]
		val args = parseCsvList(match.groupValues[2])

		when (directive) {
			"INCLUDE_CONTENT" -> handleIncludeContent(out, args)
			"INCLUDE_SNIPPET" -> {
				if (args.size != 2) return err("INCLUDE_SNIPPET requires (file, tag)")
				val file = resolver.resolve(args[0]) ?: return
				val snippet = extractTaggedSnippet(file, args[1]) ?: return
				appendCodeBlock(out, file, snippet)
			}
			"INCLUDE_CLASS" -> {
				val target = args.firstOrNull() ?: return err("INCLUDE_CLASS requires a class or file")
				val file = resolver.resolveSource(target) ?: return
				val lines = extractClass(file) ?: return
				appendCodeBlock(out, file, lines)
			}
			"INCLUDE_METHOD" -> {
				val spec = args.firstOrNull() ?: return err("INCLUDE_METHOD requires ClassName.methodName")
				val dot = spec.lastIndexOf('.')
				if (dot <= 0 || dot == spec.lastIndex) return err("INCLUDE_METHOD expects ClassName.methodName, got '$spec'")
				val file = resolver.resolveSource(spec.substring(0, dot)) ?: return
				val lines = extractMethod(file, spec.substring(dot + 1)) ?: return
				appendCodeBlock(out, file, lines)
			}
			"RENDER_CONTENT" -> {
				val target = args.firstOrNull() ?: return err("RENDER_CONTENT requires a file path")
				val file = resolver.resolve(target)?.canonicalFile ?: return
				if (!activeStack.add(file)) return err("Cyclic RENDER_CONTENT include: ${file.name}")
				try {
					val nested = finalizeTemplate(expandTemplate(file, destFile, activeStack), emptyMap()).rendered
					out.append(nested)
					if (!nested.endsWith('\n')) out.append('\n')
				} finally { activeStack.remove(file) }
			}
			"EMBED" -> {
				val target = args.firstOrNull() ?: return err("EMBED requires a file path")
				val source = resolver.resolve(target) ?: return
				out.append("![${args.getOrNull(1).orEmpty()}](${destFile.parentFile.relativeUnixPathTo(source)})\n")
			}
			else -> err("Unknown documentation directive: @@$directive")
		}
	}

	private fun handleIncludeContent(out: StringBuilder, args: List<String>) {
		val target = args.firstOrNull() ?: return err("INCLUDE_CONTENT requires a file path")
		val file = resolver.resolve(target) ?: return
		val allLines = file.readUtf8Lines()
		val selected = when (args.size) {
			1 -> allLines
			2 -> {
				val maxRows = args[1].toIntOrNull() ?: return err("Invalid line count '${args[1]}'")
				if (maxRows <= 0 || allLines.size <= maxRows) allLines else allLines.take(maxRows) + "..."
			}
			3 -> {
				val start = args[1].toIntOrNull() ?: return err("Invalid start line '${args[1]}'")
				val end = args[2].toIntOrNull() ?: return err("Invalid end line '${args[2]}'")
				if (start < 1 || end < start || end > allLines.size) return err("Line range $start..$end out of bounds for ${file.name} (1..${allLines.size})")
				allLines.subList(start - 1, end)
			}
			else -> return err("INCLUDE_CONTENT accepts 1 to 3 arguments")
		}
		appendCodeBlock(out, file, selected)
	}

	private fun resolveInlineDirectives(line: String, destFile: File): String = transformOutsideCodeSpans(line) { segment ->
		var result = segment.replace("[version]", request.version)
		result = replaceDirective(result, "@@PROPERTY(") { rawArgs ->
			val key = rawArgs.trim()
			request.props[key] ?: run {
				errOpts("Unknown property '$key' in @@PROPERTY($key).", "Available properties", DocsFileResolver.suggestStrings(key, request.props.keys.sorted(), 15), 15)
				"@@PROPERTY($rawArgs)"
			}
		}
		result = replaceDirective(result, "@@LINK(") { rawArgs ->
			val args = parseCsvList(rawArgs)
			val target = args.firstOrNull()
			if (target == null) { err("Empty @@LINK()"); "@@LINK($rawArgs)" }
			else {
				val resolved = resolver.resolve(target)
				val href = resolved?.let { formatFileLink(destFile.parentFile, it) }
				if (resolved == null || href == null) "@@LINK($rawArgs)" else "[${args.getOrNull(1) ?: defaultLinkLabel(target, resolved)}]($href)"
			}
		}
		UNKNOWN_INLINE_DIRECTIVE.findAll(result).forEach { match ->
			val name = match.groupValues[1]
			if (name !in KNOWN_INLINE_DIRECTIVES) err("Unknown documentation directive: @@$name")
		}
		result
	}

	private fun renderTocDirective(line: String, current: ExpandedTemplate, expandedByTemplate: Map<File, ExpandedTemplate>): List<String> {
		val rawArgs = when {
			line == "@@TOC" -> ""
			DIRECTIVE_CALL.matchEntire(line) != null -> DIRECTIVE_CALL.matchEntire(line)!!.groupValues[2]
			else -> { err("Invalid directive syntax: $line"); return listOf(line) }
		}
		var explicitDepth: Int? = null
		val targetSpecs = mutableListOf<String>()
		for (arg in parseCsvList(rawArgs)) {
			if (arg.startsWith("depth=", ignoreCase = true)) {
				val parsed = arg.substringAfter('=').trim().toIntOrNull()
				if (parsed == null || parsed !in 1..6) {
					err("Invalid depth '${arg.substringAfter('=').trim()}' in $line (expected 1..6).")
					return listOf(line)
				}
				explicitDepth = parsed
			} else {
				targetSpecs += arg
			}
		}

		if (targetSpecs.isEmpty()) {
			val maxDepth = explicitDepth ?: 3
			val selected = current.headings.filter { it.level in 2..maxDepth }
			if (selected.isEmpty()) return emptyList()
			val minLevel = selected.minOf { it.level }
			return selected.map { h -> "${"  ".repeat(h.level - minLevel)}- [${h.title}](#${h.slug})" }
		}

		val maxDepth = explicitDepth ?: 2
		val targets = mutableListOf<File>()
		for (spec in targetSpecs) {
			if (spec == "*") {
				allTemplates.filter { it.canonicalFile != current.template.canonicalFile }.forEach { targets += it.canonicalFile }
			} else {
				val resolved = resolvePath(templatesDir, spec).canonicalFile
				if (!resolved.isFile || resolved !in expandedByTemplate) {
					errOpts("TOC target file '$spec' not found under ${templatesDir.invariantRelativePath(request.projDir)}.", "Available template files", allTemplates.map { it.relativeTo(templatesDir).unixPath }, 30)
					return listOf(line)
				}
				targets += resolved
			}
		}

		val out = mutableListOf<String>()
		targets.distinct().forEach { targetFile ->
			val target = expandedByTemplate.getValue(targetFile)
			val relHref = current.destFile.parentFile.relativeUnixPathTo(target.destFile)
			val h1 = target.headings.firstOrNull { it.level == 1 }
			out += "- [${h1?.title ?: targetFile.nameWithoutExtension}]($relHref)"
			target.headings.filter { it.level in 2..maxDepth }.forEach { h ->
				out += "${"  ".repeat(h.level - 1)}- [${h.title}]($relHref#${h.slug})"
			}
		}
		return out
	}

	private fun lookupHeadingOrRecordError(heading: String, headings: List<HeadingInfo>, targetLabel: String): HeadingInfo? {
		val match = headings.firstOrNull { it.normalizedKey == normalizeHeadingKey(heading) }
		if (match == null) errOpts("Section heading '$heading' not found in $targetLabel.", "Available sections in $targetLabel", headings.map { it.title }, 50)
		return match
	}

	private fun resolveSectionLinksInLine(line: String, currentHeadings: List<HeadingInfo>, template: File, destFile: File, expandedByTemplate: Map<File, ExpandedTemplate>): String = transformOutsideCodeSpans(line) { segment ->
		replaceDirective(segment, "@@SECTION_LINK(") { rawArgs ->
			val trimmed = rawArgs.trim()
			val crossMatch = CROSS_SECTION_LINK.matchEntire(trimmed)
			when {
				crossMatch != null -> {
					val targetMd = crossMatch.trimmedGroup()
					val heading = crossMatch.groupValues[2].trim()
					val targetTemplate = resolvePath(templatesDir, targetMd)
					if (!targetTemplate.isFile) {
						errOpts("Section target file '$targetMd' not found under ${templatesDir.invariantRelativePath(request.projDir)}.", "Available template files", allTemplates.map { it.relativeTo(templatesDir).unixPath }, 30)
						"@@SECTION_LINK($rawArgs)"
					} else {
						val targetHeadings = expandedByTemplate[targetTemplate.canonicalFile]?.headings ?: extractHeadings(targetTemplate.readUtf8())
						val matchHeading = lookupHeadingOrRecordError(heading, targetHeadings, targetMd)
						if (matchHeading == null) "@@SECTION_LINK($rawArgs)" else "[$heading](${destFile.parentFile.relativeUnixPathTo(destinationFor(targetTemplate))}#${matchHeading.slug})"
					}
				}
				trimmed.isEmpty() -> { err("Empty @@SECTION_LINK()"); "@@SECTION_LINK($rawArgs)" }
				else -> lookupHeadingOrRecordError(trimmed, currentHeadings, template.name)?.let { "[$trimmed](#${it.slug})" } ?: "@@SECTION_LINK($rawArgs)"
			}
		}
	}

	private fun verifyAnchor(anchor: String, rawLink: String, headings: List<HeadingInfo>, targetLabel: String) {
		if (anchor.isNotEmpty() && headings.none { it.slug == anchor }) errOpts("Broken section anchor '#$anchor' in link '$rawLink'.", "Available anchors in $targetLabel", headings.map { "#${it.slug} (${it.title})" }, 50)
	}

	private fun verifyRelativeLinks(template: File, destFile: File, content: String, currentHeadings: List<HeadingInfo>, headingsByDest: Map<File, List<HeadingInfo>>) {
		forEachMarkdownLine(content.lines()) { lineNo, line ->
			at(template, lineNo) {
				transformOutsideCodeSpans(line) { segment ->
					MARKDOWN_LINK.findAll(segment).forEach { match ->
						val raw = match.trimmedGroup()
						if (raw.isEmpty() || raw.contains("://") || raw.startsWith("mailto:")) return@forEach
						if (raw.startsWith("#")) { verifyAnchor(raw.removePrefix("#"), raw, currentHeadings, template.name); return@forEach }
						val pathPart = raw.substringBefore('#')
						val anchor = raw.substringAfter('#', "")
						val resolved = (destFile.parentFile / pathPart).canonicalFile
						if (!resolved.exists() && resolved !in headingsByDest) {
							errOpts("Broken relative link '$raw' (resolved to ${resolved.path}).", "Available files", suggestRelativeTargets(pathPart, destFile.parentFile), 10)
							return@forEach
						}
						if (anchor.isNotEmpty() && (resolved in headingsByDest || (resolved.isFile && resolved.extension.equals("md", ignoreCase = true)))) {
							verifyAnchor(anchor, raw, headingsByDest[resolved] ?: extractHeadings(resolved.readUtf8()), resolved.name)
						}
					}
					segment
				}
			}
		}
	}

	private fun suggestRelativeTargets(pathPart: String, baseDir: File): List<String> {
		val siblings = (baseDir / pathPart).parentFile?.canonicalFile?.ifDir()?.childFiles?.map { baseDir.relativeUnixPathTo(it) }.orEmpty()
		return siblings.ifEmpty { resolver.suggestFiles(pathPart) }
	}

	private fun transformOutsideCodeSpans(line: String, transform: (String) -> String): String {
		if ('`' !in line) return transform(line)
		val out = StringBuilder(line.length)
		var pos = 0
		while (pos < line.length) {
			val tickStart = line.indexOf('`', pos)
			if (tickStart < 0) { out.append(transform(line.substring(pos))); break }
			if (tickStart > pos) out.append(transform(line.substring(pos, tickStart)))
			var ticks = 0
			while (tickStart + ticks < line.length && line[tickStart + ticks] == '`') ticks++
			val tickEnd = line.indexOf("`".repeat(ticks), tickStart + ticks)
			if (tickEnd < 0) { out.append(line.substring(tickStart)); break }
			out.append(line, tickStart, tickEnd + ticks)
			pos = tickEnd + ticks
		}
		return out.toString()
	}

	private fun findClosingParen(line: String, argStart: Int): Int {
		var depth = 1
		for (i in argStart until line.length) {
			when (line[i]) {
				'(' -> depth++
				')' -> if (--depth == 0) return i
			}
		}
		return -1
	}

	private fun replaceDirective(line: String, prefix: String, transform: (String) -> String): String {
		if (!line.contains(prefix)) return line
		val out = StringBuilder(line.length)
		var pos = 0
		while (true) {
			val start = line.indexOf(prefix, pos)
			if (start < 0) { out.append(line, pos, line.length); break }
			out.append(line, pos, start)
			val argStart = start + prefix.length
			val end = findClosingParen(line, argStart)
			if (end < 0) { err("Unclosed $prefix directive"); out.append(line, start, line.length); break }
			out.append(transform(line.substring(argStart, end)))
			pos = end + 1
		}
		return out.toString()
	}

	private fun sliceBetweenMarkers(lines: List<String>, fromIndex: Int, startMarker: String, endMarker: String, onMissingStart: () -> Unit, missingEndMsg: String): List<String>? {
		val startOffset = lines.drop(fromIndex).indexOfFirst { it.contains(startMarker) }
		if (startOffset < 0) { onMissingStart(); return null }
		val startIdx = fromIndex + startOffset + 1
		val endOffset = lines.drop(startIdx).indexOfFirst { it.contains(endMarker) }
		if (endOffset < 0) { err(missingEndMsg); return null }
		return lines.subList(startIdx, startIdx + endOffset)
	}

	private fun extractTaggedSnippet(file: File, tag: String): List<String>? {
		val lines = file.readUtf8Lines()
		val startMarker = "##CODE_START:$tag"
		val endMarker = "##CODE_END:$tag"
		return sliceBetweenMarkers(
			lines, 0, startMarker, endMarker,
			onMissingStart = { errOpts("Marker '$startMarker' not found in ${file.name}.", "Available snippet tags", lines.mapNotNull { CODE_START_TAG_REGEX.find(it)?.groupValues?.get(1) }.distinct(), 20) },
			missingEndMsg = "Marker '$endMarker' not found after '$startMarker' in ${file.name}"
		)
	}

	private fun extractClass(file: File): List<String>? {
		val lines = file.readUtf8Lines()
		val typeName = file.nameWithoutExtension
		val declRegex = Regex("""\b(?:class|interface|enum|record|object)\s+${Regex.escape(typeName)}\b""")
		val startIdx = lines.indexOfFirst { declRegex.containsMatchIn(it) }
		if (startIdx < 0) { err("Type declaration '$typeName' not found in ${file.name}"); return null }
		val endIdx = lines.drop(startIdx).indexOfFirst { it.contains("##CLASS_END") }
		return if (endIdx < 0) lines.subList(startIdx, lines.size) else lines.subList(startIdx, startIdx + endIdx)
	}

	private fun extractMethod(file: File, methodName: String): List<String>? {
		val lines = file.readUtf8Lines()
		val methodIdx = lines.indexOfFirst { Regex("""\b${Regex.escape(methodName)}\s*\(""").containsMatchIn(it) }
		if (methodIdx < 0) { err("Method '$methodName' not found in ${file.name}"); return null }
		return sliceBetweenMarkers(
			lines, methodIdx, "##CODE_START", "##CODE_END",
			onMissingStart = { err("Marker '##CODE_START' not found in method '$methodName' of ${file.name}") },
			missingEndMsg = "Marker '##CODE_END' not found in method '$methodName' of ${file.name}"
		)
	}

	private fun formatCodeLines(rawLines: List<String>): String {
		val normalized = rawLines.map { line ->
			val rewriteIdx = line.indexOf("##REWRITE_AS")
			val effective = if (rewriteIdx >= 0) line.takeWhile { it == ' ' || it == '\t' } + line.substring(rewriteIdx + "##REWRITE_AS".length).trimStart() else line
			effective.replace("\t", "  ")
		}
		val trimmed = normalized.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
		val indent = trimmed.filter { it.isNotBlank() }.minOfOrNull { line -> line.takeWhile { it == ' ' }.length } ?: 0
		return trimmed.joinToString("\n") { if (it.length >= indent) it.substring(indent) else it.trimStart() }
	}

	private fun appendCodeBlock(out: StringBuilder, file: File, lines: List<String>) {
		out.append("```").append(languageFor(file)).append('\n').append(formatCodeLines(lines).trimEnd('\n')).append("\n```\n")
	}

	private fun languageFor(file: File): String = when (val ext = file.extension.lowercase()) {
		"kt", "kts" -> "kotlin"
		"yml", "yaml" -> "yaml"
		"sh" -> "bash"
		"md" -> "markdown"
		else -> ext
	}

	private fun defaultLinkLabel(target: String, resolved: File): String = target.substringAfter(':').trimStart('/').let { if ('/' in it) it else resolved.name }

	private fun formatFileLink(fromDir: File, targetFile: File): String? {
		val mode = request.linkModeVal.trimmedOrNull()?.lowercase() ?: "relative"
		if (mode !in setOf("relative", "scm")) { err("Invalid reactor.docs.link.mode '$mode'; expected 'relative' or 'scm' in gradle/reactor.properties."); return null }
		val scm = request.scmBaseVal?.trim()?.trimEnd('/').orEmpty()
		val owner = resolver.ownerModule(targetFile)
		if (mode == "scm" && owner != request.projDir.name) {
			if (scm.isBlank()) { err("reactor.docs.link.mode=scm requires 'reactor.scm.url' to be configured in gradle/reactor.properties."); return null }
			val branch = request.scmBranchVal.trimmedOrNull() ?: run { err("reactor.docs.link.mode=scm requires 'reactor.docs.scm.branch' to be configured in gradle/reactor.properties."); return null }
			return "$scm/$owner/blob/$branch/${targetFile.canonicalFile.relativeTo(resolver.rootFor(owner)).unixPath}"
		}
		return fromDir.relativeUnixPathTo(targetFile)
	}

	private fun extractHeadings(markdown: String): List<HeadingInfo> {
		val headings = mutableListOf<HeadingInfo>()
		val seen = HashSet<String>()
		MARKDOWN_PARSER.parse(markdown).accept(object : AbstractVisitor() {
			override fun visit(heading: Heading) {
				val sb = StringBuilder()
				heading.accept(object : AbstractVisitor() {
					override fun visit(text: Text) { sb.append(text.literal) }
					override fun visit(code: Code) { sb.append(code.literal) }
				})
				val title = sb.toString().trim()
				val key = normalizeHeadingKey(title)
				if (title.isNotEmpty() && seen.add(key)) headings += HeadingInfo(title, key, toGithubAnchor(title), heading.level)
			}
		})
		return headings
	}

	private fun MatchResult.trimmedGroup(index: Int = 1): String = groupValues[index].trim()

	private fun normalizeHeadingKey(heading: String): String = heading.replace("`", "").trim().lowercase()

	private fun toGithubAnchor(heading: String): String = heading.trim().lowercase().replace(ANCHOR_STRIP_REGEX, "").replace(ANCHOR_SPACE_REGEX, "-")

	companion object {
		private val DIRECTIVE_CALL = Regex("""^@@([A-Z_]+)\((.*)\)$""")
		private val UNKNOWN_INLINE_DIRECTIVE = Regex("""@@([A-Z_]+)\(""")
		private val KNOWN_INLINE_DIRECTIVES = setOf("SECTION_LINK", "LINK", "PROPERTY")
		private val MARKDOWN_PARSER: Parser = Parser.builder().build()
		private val CROSS_SECTION_LINK = Regex("""^([^,]+\.md)\s*,\s*(.+)$""", RegexOption.IGNORE_CASE)
		private val MARKDOWN_LINK = Regex("""!?\[[^\]]*]\(([^)]+)\)""")
		private val CODE_START_TAG_REGEX = Regex("""##CODE_START:([A-Za-z0-9_.:-]+)""")
		private val ANCHOR_STRIP_REGEX = Regex("[^a-z0-9\\s-]")
		private val ANCHOR_SPACE_REGEX = Regex("\\s+")
	}
}
