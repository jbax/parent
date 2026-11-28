package org.jbax

import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.logging.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.gradle.api.tasks.options.*
import java.io.*
import java.nio.file.*
import java.security.*

/// Renders Markdown documentation templates with verified links, live snippets, properties, and assets.
/// Collects and reports all validation errors together with available candidates/sections, detects direct
/// edits to rendered docs via `build/render-docs/state.properties` and `git status` without overwriting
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
		renderAndVerify(
			projDir = projectRootDir.get().asFile.canonicalFile,
			reactorRoot = reactorRootDir.get().asFile.canonicalFile,
			buildRoot = buildRootDir.get().asFile.canonicalFile,
			ignored = ignoredDirs.get(),
			templatesRel = templatesRelativeDir.get(),
			outputRel = outputRelativeDir.get(),
			version = docVersion.get(),
			props = propertiesMap.get(),
			linkModeVal = linkMode.orNull,
			scmBaseVal = scmBaseUrl.orNull,
			scmBranchVal = scmBranch.orNull,
			checkOnlyMode = checkOnly.getOrElse(false),
			logger = logger
		)
	}

	internal sealed class TemplateSegment {
		data class Prose(val templateLines: List<String>) : TemplateSegment()
		data class Injected(val lineNo: Int, val templateLine: String, val renderedLines: List<String>) : TemplateSegment()
	}

	internal data class HeadingInfo(
		val title: String,
		val normalizedKey: String,
		val slug: String
	)

	private data class TemplateUnit(
		val lineNo: Int,
		val templateLine: String,
		var isInjected: Boolean,
		var renderedLines: List<String>
	)

	private data class ExpandedTemplate(
		val template: File,
		val destFile: File,
		val units: List<TemplateUnit>,
		val headings: List<HeadingInfo>
	)

	internal data class RenderedDocument(
		val rendered: String,
		val segments: List<TemplateSegment>
	)

	internal data class ReverseSyncResult(
		val updatedTemplateLines: List<String>,
		val proseChanged: Boolean,
		val unbackportableEdits: List<String>
	)

	private class RenderEngine(
		private val projDir: File,
		private val reactorRoot: File,
		private val buildRoot: File,
		private val ignored: Set<String>,
		private val templatesDir: File,
		private val outputDir: File,
		private val version: String,
		private val props: Map<String, String>,
		private val linkModeVal: String?,
		private val scmBaseVal: String?,
		private val scmBranchVal: String?,
		private val checkOnlyMode: Boolean,
		private val logger: Logger
	) {
		private val resolver = FileResolver(projDir, discoverSearchRoots())
		private val errors = mutableListOf<String>()
		private val pendingAssetCopies = mutableListOf<Pair<File, File>>()
		private var allTemplates: List<File> = emptyList()

		fun execute() {
			if (!templatesDir.isDirectory) {
				logger.info("render-docs: no template directory at {}, skipping", templatesDir)
				return
			}
			val templates = templatesDir.walkTopDown()
				.filter { it.isFile && it.extension.equals("md", ignoreCase = true) }
				.sortedBy { it.relativeTo(templatesDir).invariantSeparatorsPath }
				.toList()
			if (templates.isEmpty()) {
				logger.info("render-docs: no Markdown templates under {}, skipping", templatesDir)
				return
			}
			allTemplates = templates

			val expandedByTemplate = LinkedHashMap<File, ExpandedTemplate>()
			val headingsByDest = LinkedHashMap<File, List<HeadingInfo>>()
			templates.forEach { template ->
				val destFile = destinationFor(template)
				val expanded = expandTemplate(template, destFile, File(outputDir, "resources"), linkedSetOf(template.canonicalFile))
				expandedByTemplate[template.canonicalFile] = expanded
				headingsByDest[destFile.canonicalFile] = expanded.headings
			}

			val renderedByTemplate = LinkedHashMap<File, Pair<File, RenderedDocument>>()
			expandedByTemplate.values.forEach { expanded ->
				val doc = finalizeTemplate(expanded, expandedByTemplate)
				renderedByTemplate[expanded.template] = expanded.destFile to doc
			}

			renderedByTemplate.forEach { (template, pair) ->
				val currentHeadings = expandedByTemplate.getValue(template.canonicalFile).headings
				verifyRelativeLinks(template, pair.first, pair.second.rendered, currentHeadings, headingsByDest)
			}

			if (errors.isNotEmpty()) {
				throw GradleException(
					"render-docs failed with ${errors.size} validation error(s):\n" +
						errors.joinToString("\n") { "  - $it" }
				)
			}

			val stateFile = File(projDir, STATE_RELATIVE_PATH)
			val state = LinkedHashMap(readPropertiesFile(stateFile))
			val git = GitRepo(projDir)
			val inGitRepo = git.isGitRepo()
			val driftFailures = mutableListOf<String>()
			var stateModified = false

			renderedByTemplate.forEach { (template, pair) ->
				val (destFile, doc) = pair
				val templateRel = relativePath(template)
				val destRel = relativePath(destFile)
				val relKey = template.relativeTo(templatesDir).invariantSeparatorsPath

				if (!destFile.isFile) {
					if (checkOnlyMode) {
						driftFailures += "Missing rendered document '$destRel' for template '$templateRel'. Run './gradlew render-docs'."
					}
					return@forEach
				}

				val existingContent = normalizeNewlines(destFile.readText(Charsets.UTF_8))
				if (existingContent == doc.rendered) return@forEach

				val currentTemplateHash = sha256(normalizeNewlines(template.readText(Charsets.UTF_8)))
				val existingHash = sha256(existingContent)
				val lastTemplateHash = state["$relKey.template"]
				val lastRenderedHash = state["$relKey.rendered"]
				val templateChangedFromState = lastTemplateHash != null && currentTemplateHash != lastTemplateHash
				val renderedChangedFromState = lastRenderedHash != null && existingHash != lastRenderedHash
				val destDirty = inGitRepo && git.hasLocalChanges(destRel)
				val templateDirty = inGitRepo && git.hasLocalChanges(templateRel)

				val renderedEdited = when {
					lastRenderedHash != null && !renderedChangedFromState -> false
					inGitRepo -> destDirty || (renderedChangedFromState && !templateChangedFromState && !templateDirty)
					else -> renderedChangedFromState
				}
				val templateEdited = templateDirty || templateChangedFromState

				if (renderedEdited && templateEdited) {
					driftFailures += "Conflict detected between template '$templateRel' and rendered document '$destRel': both were modified since the last render. " +
						"No template changes were overwritten. Keep your desired edits in '$templateRel', then revert or delete '$destRel' and re-run './gradlew render-docs'."
				} else if (renderedEdited) {
					val rescue = reverseSyncProse(doc.segments, splitNormalizedLines(existingContent))
					val msg = StringBuilder()
					msg.append("Direct edit detected in rendered document '").append(destRel).append("'.")
					if (rescue.proseChanged) {
						val updatedTemplateText = rescue.updatedTemplateLines.joinToString("\n") + "\n"
						template.writeText(updatedTemplateText, Charsets.UTF_8)
						msg.append("\n  - Copied non-injected prose changes back into template '").append(templateRel).append("'.")
						if (!checkOnlyMode) {
							state["$relKey.template"] = sha256(updatedTemplateText)
							state["$relKey.rendered"] = existingHash
							stateModified = true
						}
					} else {
						if (!checkOnlyMode) {
							state["$relKey.template"] = currentTemplateHash
							state["$relKey.rendered"] = existingHash
							stateModified = true
						}
					}
					if (rescue.unbackportableEdits.isNotEmpty()) {
						msg.append("\n  - Could not backport edits inside injected region(s) (directives preserved in '").append(templateRel).append("'):")
						rescue.unbackportableEdits.forEach { detail -> msg.append("\n      * ").append(detail) }
					}
					msg.append("\n  - Review '").append(templateRel).append("' and re-run './gradlew render-docs'.")
					driftFailures += msg.toString()
				} else if (checkOnlyMode) {
					driftFailures += "Rendered document '$destRel' is out of date with template '$templateRel'. Run './gradlew render-docs' and commit the updated documentation."
				}
			}

			if (stateModified) writeStateFile(stateFile, state)
			if (driftFailures.isNotEmpty()) {
				throw GradleException("render-docs drift detected:\n" + driftFailures.joinToString("\n\n"))
			}

			if (!checkOnlyMode) {
				pendingAssetCopies.forEach { (source, destAsset) ->
					destAsset.parentFile.mkdirs()
					Files.copy(source.toPath(), destAsset.toPath(), StandardCopyOption.REPLACE_EXISTING)
				}
				renderedByTemplate.forEach { (_, pair) ->
					pair.first.parentFile.mkdirs()
					pair.first.writeText(pair.second.rendered, Charsets.UTF_8)
				}
			}

			renderedByTemplate.forEach { (template, pair) ->
				val relKey = template.relativeTo(templatesDir).invariantSeparatorsPath
				if (!checkOnlyMode) {
					state["$relKey.template"] = sha256(normalizeNewlines(template.readText(Charsets.UTF_8)))
					state["$relKey.rendered"] = sha256(pair.second.rendered)
					stateModified = true
				}
				logger.lifecycle("render-docs: {} -> {}", relativePath(template), relativePath(pair.first))
			}
			if (stateModified) writeStateFile(stateFile, state)
		}

		private fun destinationFor(template: File): File {
			val rel = template.relativeTo(templatesDir).invariantSeparatorsPath
			return if (rel == "README.md") File(projDir, "README.md") else File(outputDir, rel)
		}

		private fun relativePath(file: File): String {
			val canonical = file.canonicalFile
			return if (canonical.toPath().startsWith(projDir.toPath())) {
				canonical.relativeTo(projDir).invariantSeparatorsPath
			} else {
				canonical.path
			}
		}

		private fun discoverSearchRoots(): Map<String, File> {
			val roots = LinkedHashMap<String, File>()
			roots[projDir.name] = projDir
			roots.putIfAbsent(buildRoot.name, buildRoot)
			if (reactorRoot.isDirectory) {
				discoverReactorModules(reactorRoot, ignored)
					.sortedBy { it.name }
					.forEach { dir -> roots.putIfAbsent(dir.name, dir.canonicalFile) }
			}
			return roots
		}

		private fun forEachMarkdownLine(lines: List<String>, onFence: (String) -> Unit = {}, action: (Int, String) -> Unit) {
			var inFence = false
			lines.forEachIndexed { idx, line ->
				if (line.trim().startsWith("```")) {
					inFence = !inFence
					onFence(line)
				} else if (inFence) {
					onFence(line)
				} else {
					action(idx + 1, line)
				}
			}
		}

		private fun expandTemplate(
			template: File,
			destFile: File,
			resourcesDir: File,
			activeStack: MutableSet<File>
		): ExpandedTemplate {
			val rawLines = template.readLines(Charsets.UTF_8)
			val units = mutableListOf<TemplateUnit>()
			var inFence = false
			rawLines.forEachIndexed { idx, rawLine ->
				val lineNo = idx + 1
				if (rawLine.trim().startsWith("```")) {
					inFence = !inFence
					units += TemplateUnit(lineNo, rawLine, false, listOf(rawLine))
				} else if (inFence) {
					units += TemplateUnit(lineNo, rawLine, false, listOf(rawLine))
				} else {
					val trimmed = rawLine.trim()
					if (trimmed.startsWith("@@") && !trimmed.startsWith("@@LINK(") && !trimmed.startsWith("@@SECTION_LINK(") && !trimmed.startsWith("@@PROPERTY(")) {
						val blockOut = StringBuilder()
						handleBlockDirective(blockOut, trimmed, template, lineNo, destFile, resourcesDir, activeStack)
						val renderedBlockLines = splitNormalizedLines(normalizeNewlines(blockOut.toString()))
						units += TemplateUnit(lineNo, rawLine, true, renderedBlockLines)
					} else {
						val resolved = resolveInlineDirectives(rawLine, template, lineNo, destFile)
						units += TemplateUnit(lineNo, rawLine, resolved != rawLine, listOf(resolved))
					}
				}
			}
			val preSectionContent = units.flatMap { it.renderedLines }.joinToString("\n")
			return ExpandedTemplate(template, destFile, units, extractHeadings(preSectionContent))
		}

		private fun finalizeTemplate(
			expanded: ExpandedTemplate,
			expandedByTemplate: Map<File, ExpandedTemplate>
		): RenderedDocument {
			var sectionInFence = false
			expanded.units.forEach { unit ->
				val updatedLines = unit.renderedLines.map { line ->
					if (line.trim().startsWith("```")) {
						sectionInFence = !sectionInFence
						line
					} else if (sectionInFence) {
						line
					} else {
						resolveSectionLinksInLine(line, expanded.headings, expanded.template, unit.lineNo, expanded.destFile, expandedByTemplate)
					}
				}
				if (updatedLines != unit.renderedLines) {
					unit.isInjected = true
					unit.renderedLines = updatedLines
				}
			}

			val segments = mutableListOf<TemplateSegment>()
			val proseBuffer = mutableListOf<String>()
			fun flushProse() {
				if (proseBuffer.isNotEmpty()) {
					segments += TemplateSegment.Prose(proseBuffer.toList())
					proseBuffer.clear()
				}
			}
			expanded.units.forEach { unit ->
				if (unit.isInjected) {
					flushProse()
					segments += TemplateSegment.Injected(unit.lineNo, unit.templateLine, unit.renderedLines)
				} else {
					proseBuffer += unit.templateLine
				}
			}
			flushProse()

			val rendered = expanded.units.flatMap { it.renderedLines }.joinToString("\n").trimEnd('\n') + "\n"
			return RenderedDocument(rendered, segments)
		}

		private fun renderNestedTemplate(
			template: File,
			destFile: File,
			resourcesDir: File,
			activeStack: MutableSet<File>
		): String {
			val expanded = expandTemplate(template, destFile, resourcesDir, activeStack)
			return finalizeTemplate(expanded, emptyMap()).rendered
		}

		private fun handleBlockDirective(
			out: StringBuilder,
			line: String,
			template: File,
			lineNo: Int,
			destFile: File,
			resourcesDir: File,
			activeStack: MutableSet<File>
		) {
			val match = DIRECTIVE_CALL.matchEntire(line)
			if (match == null) {
				recordError(template, lineNo, "Invalid directive syntax: $line")
				return
			}
			val directive = match.groupValues[1]
			val args = parseCsvList(match.groupValues[2])

			when (directive) {
				"INCLUDE_CONTENT" -> {
					val target = args.firstOrNull()
					if (target == null) {
						recordError(template, lineNo, "INCLUDE_CONTENT requires a file path")
						return
					}
					val file = resolver.resolve(target, template, lineNo) ?: return
					val allLines = file.readLines(Charsets.UTF_8)
					val selected = when (args.size) {
						1 -> allLines
						2 -> {
							val maxRows = args[1].toIntOrNull()
							if (maxRows == null) {
								recordError(template, lineNo, "Invalid line count '${args[1]}'")
								return
							}
							if (maxRows <= 0 || allLines.size <= maxRows) allLines else allLines.take(maxRows) + "..."
						}
						3 -> {
							val start = args[1].toIntOrNull()
							val end = args[2].toIntOrNull()
							if (start == null) {
								recordError(template, lineNo, "Invalid start line '${args[1]}'")
								return
							}
							if (end == null) {
								recordError(template, lineNo, "Invalid end line '${args[2]}'")
								return
							}
							if (start < 1 || end < start || end > allLines.size) {
								recordError(template, lineNo, "Line range $start..$end out of bounds for ${file.name} (1..${allLines.size})")
								return
							}
							allLines.subList(start - 1, end)
						}
						else -> {
							recordError(template, lineNo, "INCLUDE_CONTENT accepts 1 to 3 arguments")
							return
						}
					}
					appendCodeBlock(out, languageFor(file), formatCodeLines(selected))
				}

				"INCLUDE_SNIPPET" -> {
					if (args.size != 2) {
						recordError(template, lineNo, "INCLUDE_SNIPPET requires (file, tag)")
						return
					}
					val file = resolver.resolve(args[0], template, lineNo) ?: return
					val snippet = extractTaggedSnippet(file, args[1], template, lineNo) ?: return
					appendCodeBlock(out, languageFor(file), formatCodeLines(snippet))
				}

				"INCLUDE_CLASS" -> {
					val target = args.firstOrNull()
					if (target == null) {
						recordError(template, lineNo, "INCLUDE_CLASS requires a class or file")
						return
					}
					val file = resolver.resolveSource(target, template, lineNo) ?: return
					val lines = extractClass(file, template, lineNo) ?: return
					appendCodeBlock(out, languageFor(file), formatCodeLines(lines))
				}

				"INCLUDE_METHOD" -> {
					val spec = args.firstOrNull()
					if (spec == null) {
						recordError(template, lineNo, "INCLUDE_METHOD requires ClassName.methodName")
						return
					}
					val dot = spec.lastIndexOf('.')
					if (dot <= 0 || dot == spec.lastIndex) {
						recordError(template, lineNo, "INCLUDE_METHOD expects ClassName.methodName, got '$spec'")
						return
					}
					val file = resolver.resolveSource(spec.substring(0, dot), template, lineNo) ?: return
					val lines = extractMethod(file, spec.substring(dot + 1), template, lineNo) ?: return
					appendCodeBlock(out, languageFor(file), formatCodeLines(lines))
				}

				"RENDER_CONTENT" -> {
					val target = args.firstOrNull()
					if (target == null) {
						recordError(template, lineNo, "RENDER_CONTENT requires a file path")
						return
					}
					val file = resolver.resolve(target, template, lineNo)?.canonicalFile ?: return
					if (!activeStack.add(file)) {
						recordError(template, lineNo, "Cyclic RENDER_CONTENT include: ${file.name}")
						return
					}
					try {
						val nested = renderNestedTemplate(file, destFile, resourcesDir, activeStack)
						out.append(nested)
						if (!nested.endsWith('\n')) out.append('\n')
					} finally {
						activeStack.remove(file)
					}
				}

				"EMBED" -> {
					val target = args.firstOrNull()
					if (target == null) {
						recordError(template, lineNo, "EMBED requires a file path")
						return
					}
					val altText = args.getOrNull(1) ?: ""
					val source = resolver.resolve(target, template, lineNo) ?: return
					val owner = resolver.ownerModule(source)
					val destAsset = if (owner == projDir.name) File(resourcesDir, source.name) else File(resourcesDir, "$owner/${source.name}")
					if (!checkOnlyMode) pendingAssetCopies += source to destAsset
					out.append("![$altText](${relativeLink(destFile.parentFile, destAsset)})\n")
				}

				else -> recordError(template, lineNo, "Unknown documentation directive: @@$directive")
			}
		}

		private fun resolveInlineDirectives(line: String, template: File, lineNo: Int, destFile: File): String =
			transformOutsideCodeSpans(line) { segment ->
				var result = segment.replace("[version]", version)
				result = replaceDirective(result, "@@PROPERTY(", template, lineNo) { rawArgs ->
					val key = rawArgs.trim()
					val value = props[key]
					if (value == null) {
						recordError(template, lineNo, "Unknown property '$key' in @@PROPERTY($key)." + formatOptions("Available properties", suggestStrings(key, props.keys.sorted(), 15), 15))
						"@@PROPERTY($rawArgs)"
					} else {
						value
					}
				}
				result = replaceDirective(result, "@@LINK(", template, lineNo) { rawArgs ->
					val args = parseCsvList(rawArgs)
					val target = args.firstOrNull()
					if (target == null) {
						recordError(template, lineNo, "Empty @@LINK()")
						"@@LINK($rawArgs)"
					} else {
						val resolved = resolver.resolve(target, template, lineNo)
						if (resolved == null) {
							"@@LINK($rawArgs)"
						} else {
							val label = args.getOrNull(1) ?: defaultLinkLabel(target, resolved)
							val href = formatFileLink(destFile.parentFile, resolved, template, lineNo)
							if (href == null) "@@LINK($rawArgs)" else "[$label]($href)"
						}
					}
				}
				UNKNOWN_INLINE_DIRECTIVE.findAll(result).forEach { match ->
					val name = match.groupValues[1]
					if (name !in KNOWN_INLINE_DIRECTIVES) {
						recordError(template, lineNo, "Unknown documentation directive: @@$name")
					}
				}
				result
			}

		private fun resolveSectionLinksInLine(
			line: String,
			currentHeadings: List<HeadingInfo>,
			template: File,
			lineNo: Int,
			destFile: File,
			expandedByTemplate: Map<File, ExpandedTemplate>
		): String = transformOutsideCodeSpans(line) { segment ->
			replaceDirective(segment, "@@SECTION_LINK(", template, lineNo) { rawArgs ->
				val trimmed = rawArgs.trim()
				val crossMatch = CROSS_SECTION_LINK.matchEntire(trimmed)
				if (crossMatch != null) {
					val targetMd = crossMatch.groupValues[1].trim()
					val heading = crossMatch.groupValues[2].trim()
					val targetTemplate = resolvePath(templatesDir, targetMd)
					if (!targetTemplate.isFile) {
						val availableFiles = allTemplates.map { it.relativeTo(templatesDir).invariantSeparatorsPath }
						recordError(
							template,
							lineNo,
							"Section target file '$targetMd' not found under ${relativePath(templatesDir)}." +
								formatOptions("Available template files", availableFiles, 30)
						)
						"@@SECTION_LINK($rawArgs)"
					} else {
						val targetHeadings = expandedByTemplate[targetTemplate.canonicalFile]?.headings
							?: extractHeadings(targetTemplate.readText(Charsets.UTF_8))
						val matchHeading = targetHeadings.firstOrNull { it.normalizedKey == normalizeHeadingKey(heading) }
						if (matchHeading == null) {
							recordError(
								template,
								lineNo,
								"Section heading '$heading' not found in $targetMd." +
									formatOptions("Available sections in $targetMd", targetHeadings.map { it.title }, 50)
							)
							"@@SECTION_LINK($rawArgs)"
						} else {
							val targetDest = destinationFor(targetTemplate)
							"[$heading](${relativeLink(destFile.parentFile, targetDest)}#${matchHeading.slug})"
						}
					}
				} else if (trimmed.isEmpty()) {
					recordError(template, lineNo, "Empty @@SECTION_LINK()")
					"@@SECTION_LINK($rawArgs)"
				} else {
					val matchHeading = currentHeadings.firstOrNull { it.normalizedKey == normalizeHeadingKey(trimmed) }
					if (matchHeading == null) {
						recordError(
							template,
							lineNo,
							"Section heading '$trimmed' not found in ${template.name}." +
								formatOptions("Available sections in ${template.name}", currentHeadings.map { it.title }, 50)
						)
						"@@SECTION_LINK($rawArgs)"
					} else {
						"[$trimmed](#${matchHeading.slug})"
					}
				}
			}
		}

		private fun verifyRelativeLinks(
			template: File,
			destFile: File,
			content: String,
			currentHeadings: List<HeadingInfo>,
			headingsByDest: Map<File, List<HeadingInfo>>
		) {
			val pendingAssetFiles = pendingAssetCopies.map { it.second.canonicalFile }.toSet()
			forEachMarkdownLine(content.lines()) { lineNo, line ->
				transformOutsideCodeSpans(line) { segment ->
					MARKDOWN_LINK.findAll(segment).forEach { match ->
						val raw = match.groupValues[1].trim()
						if (raw.isEmpty() || raw.contains("://") || raw.startsWith("mailto:")) return@forEach
						if (raw.startsWith("#")) {
							val anchor = raw.removePrefix("#")
							if (anchor.isNotEmpty() && currentHeadings.none { it.slug == anchor }) {
								recordError(
									template,
									lineNo,
									"Broken section anchor '#$anchor' in link '$raw'." +
										formatOptions("Available anchors in ${template.name}", currentHeadings.map { "#${it.slug} (${it.title})" }, 50)
								)
							}
							return@forEach
						}
						val pathPart = raw.substringBefore('#')
						val anchor = raw.substringAfter('#', "")
						val resolved = File(destFile.parentFile, pathPart).canonicalFile
						val willExist = resolved.exists() || resolved in headingsByDest || resolved in pendingAssetFiles
						if (!willExist) {
							val suggestions = suggestRelativeTargets(pathPart, destFile.parentFile)
							recordError(
								template,
								lineNo,
								"Broken relative link '$raw' (resolved to ${resolved.path})." +
									formatOptions("Available files", suggestions, 10)
							)
							return@forEach
						}
						if (anchor.isNotEmpty() && (resolved in headingsByDest || (resolved.isFile && resolved.extension.equals("md", ignoreCase = true)))) {
							val targetHeadings = headingsByDest[resolved] ?: extractHeadings(resolved.readText(Charsets.UTF_8))
							if (targetHeadings.none { it.slug == anchor }) {
								recordError(
									template,
									lineNo,
									"Broken section anchor '#$anchor' in link '$raw'." +
										formatOptions("Available anchors in ${resolved.name}", targetHeadings.map { "#${it.slug} (${it.title})" }, 50)
								)
							}
						}
					}
					segment
				}
			}
		}

		private fun suggestRelativeTargets(pathPart: String, baseDir: File): List<String> {
			val targetParent = File(baseDir, pathPart).parentFile?.canonicalFile
			val siblings = if (targetParent != null && targetParent.isDirectory) {
				targetParent.listFiles()
					?.filter { it.isFile }
					?.sortedBy { it.name }
					?.map { relativeLink(baseDir, it) }
					.orEmpty()
			} else {
				emptyList()
			}
			return if (siblings.isNotEmpty()) siblings else resolver.suggestFiles(pathPart)
		}

		private fun transformOutsideCodeSpans(line: String, transform: (String) -> String): String {
			if ('`' !in line) return transform(line)
			val out = StringBuilder(line.length)
			var pos = 0
			while (pos < line.length) {
				val tickStart = line.indexOf('`', pos)
				if (tickStart < 0) {
					out.append(transform(line.substring(pos)))
					break
				}
				if (tickStart > pos) out.append(transform(line.substring(pos, tickStart)))
				var ticks = 0
				while (tickStart + ticks < line.length && line[tickStart + ticks] == '`') ticks++
				val tickEnd = line.indexOf("`".repeat(ticks), tickStart + ticks)
				if (tickEnd < 0) {
					out.append(line.substring(tickStart))
					break
				}
				out.append(line, tickStart, tickEnd + ticks)
				pos = tickEnd + ticks
			}
			return out.toString()
		}

		private fun findClosingParen(line: String, argStart: Int): Int {
			var depth = 1
			var i = argStart
			while (i < line.length) {
				when (line[i]) {
					'(' -> depth++
					')' -> {
						depth--
						if (depth == 0) return i
					}
				}
				i++
			}
			return -1
		}

		private fun replaceDirective(line: String, prefix: String, template: File, lineNo: Int, transform: (String) -> String): String {
			if (!line.contains(prefix)) return line
			val out = StringBuilder(line.length)
			var pos = 0
			while (true) {
				val start = line.indexOf(prefix, pos)
				if (start < 0) {
					out.append(line, pos, line.length)
					break
				}
				out.append(line, pos, start)
				val argStart = start + prefix.length
				val end = findClosingParen(line, argStart)
				if (end < 0) {
					recordError(template, lineNo, "Unclosed $prefix directive")
					out.append(line, start, line.length)
					break
				}
				out.append(transform(line.substring(argStart, end)))
				pos = end + 1
			}
			return out.toString()
		}

		private fun extractTaggedSnippet(file: File, tag: String, template: File, lineNo: Int): List<String>? {
			val lines = file.readLines(Charsets.UTF_8)
			val startMarker = "##CODE_START:$tag"
			val endMarker = "##CODE_END:$tag"
			val startIdx = lines.indexOfFirst { it.contains(startMarker) }
			if (startIdx < 0) {
				val availableTags = lines.mapNotNull { CODE_START_TAG_REGEX.find(it)?.groupValues?.get(1) }.distinct()
				recordError(template, lineNo, "Marker '$startMarker' not found in ${file.name}." + formatOptions("Available snippet tags", availableTags, 20))
				return null
			}
			val endIdx = lines.drop(startIdx + 1).indexOfFirst { it.contains(endMarker) }
			if (endIdx < 0) {
				recordError(template, lineNo, "Marker '$endMarker' not found after '$startMarker' in ${file.name}")
				return null
			}
			return lines.subList(startIdx + 1, startIdx + 1 + endIdx)
		}

		private fun extractClass(file: File, template: File, lineNo: Int): List<String>? {
			val lines = file.readLines(Charsets.UTF_8)
			val typeName = file.nameWithoutExtension
			val startIdx = lines.indexOfFirst { Regex("""\b(?:class|interface|enum|record|object)\s+$typeName\b""").containsMatchIn(it) }
			if (startIdx < 0) {
				recordError(template, lineNo, "Type declaration '$typeName' not found in ${file.name}")
				return null
			}
			val endIdx = lines.drop(startIdx).indexOfFirst { it.contains("##CLASS_END") }
			return if (endIdx < 0) lines.subList(startIdx, lines.size) else lines.subList(startIdx, startIdx + endIdx)
		}

		private fun extractMethod(file: File, methodName: String, template: File, lineNo: Int): List<String>? {
			val lines = file.readLines(Charsets.UTF_8)
			val methodIdx = lines.indexOfFirst { Regex("""\b$methodName\s*\(""").containsMatchIn(it) }
			if (methodIdx < 0) {
				recordError(template, lineNo, "Method '$methodName' not found in ${file.name}")
				return null
			}
			val startOffset = lines.drop(methodIdx).indexOfFirst { it.contains("##CODE_START") }
			if (startOffset < 0) {
				recordError(template, lineNo, "Marker '##CODE_START' not found in method '$methodName' of ${file.name}")
				return null
			}
			val startIdx = methodIdx + startOffset + 1
			val endOffset = lines.drop(startIdx).indexOfFirst { it.contains("##CODE_END") }
			if (endOffset < 0) {
				recordError(template, lineNo, "Marker '##CODE_END' not found in method '$methodName' of ${file.name}")
				return null
			}
			return lines.subList(startIdx, startIdx + endOffset)
		}

		private fun formatCodeLines(rawLines: List<String>): String {
			val normalized = rawLines.map { line ->
				val rewriteIdx = line.indexOf("##REWRITE_AS")
				val effective = if (rewriteIdx >= 0) {
					line.takeWhile { it == ' ' || it == '\t' } + line.substring(rewriteIdx + "##REWRITE_AS".length).trimStart()
				} else line
				effective.replace("\t", "  ")
			}
			val trimmed = normalized.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
			val indent = trimmed.filter { it.isNotBlank() }.minOfOrNull { line -> line.takeWhile { it == ' ' }.length } ?: 0
			return trimmed.joinToString("\n") { if (it.length >= indent) it.substring(indent) else it.trimStart() }
		}

		private fun appendCodeBlock(out: StringBuilder, lang: String, body: String) {
			out.append("```").append(lang).append('\n').append(body.trimEnd('\n')).append("\n```\n")
		}

		private fun languageFor(file: File): String = when (val ext = file.extension.lowercase()) {
			"kt", "kts" -> "kotlin"
			"yml", "yaml" -> "yaml"
			"sh" -> "bash"
			"md" -> "markdown"
			else -> ext
		}

		private fun defaultLinkLabel(target: String, resolved: File): String {
			val clean = target.substringAfter(':').trimStart('/')
			return if ('/' in clean) clean else resolved.name
		}

		private fun formatFileLink(fromDir: File, targetFile: File, template: File, lineNo: Int): String? {
			val mode = linkModeVal?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "relative"
			if (mode !in setOf("relative", "scm")) {
				recordError(template, lineNo, "Invalid reactor.docs.link.mode '$mode'; expected 'relative' or 'scm' in gradle/reactor.properties.")
				return null
			}
			val scm = scmBaseVal?.trim()?.trimEnd('/').orEmpty()
			val owner = resolver.ownerModule(targetFile)
			if (mode == "scm" && owner != projDir.name) {
				if (scm.isBlank()) {
					recordError(template, lineNo, "reactor.docs.link.mode=scm requires 'reactor.scm.url' to be configured in gradle/reactor.properties.")
					return null
				}
				val branch = scmBranchVal?.trim()?.takeIf { it.isNotEmpty() }
				if (branch == null) {
					recordError(template, lineNo, "reactor.docs.link.mode=scm requires 'reactor.docs.scm.branch' to be configured in gradle/reactor.properties.")
					return null
				}
				val rel = targetFile.canonicalFile.relativeTo(resolver.rootFor(owner)).invariantSeparatorsPath
				return "$scm/$owner/blob/$branch/$rel"
			}
			return relativeLink(fromDir, targetFile)
		}

		private fun relativeLink(fromDir: File, targetFile: File): String =
			fromDir.canonicalFile.toPath().relativize(targetFile.canonicalFile.toPath()).toString().replace(File.separatorChar, '/')

		private fun extractHeadings(markdown: String): List<HeadingInfo> {
			val headings = mutableListOf<HeadingInfo>()
			val seen = HashSet<String>()
			forEachMarkdownLine(markdown.lines()) { _, line ->
				val match = HEADING_REGEX.matchEntire(line.trim()) ?: return@forEachMarkdownLine
				val title = match.groupValues[1].trim().trimEnd('#').trim()
				val key = normalizeHeadingKey(title)
				if (seen.add(key)) {
					headings += HeadingInfo(title, key, toGithubAnchor(title))
				}
			}
			return headings
		}

		private fun normalizeHeadingKey(heading: String): String = heading.replace("`", "").trim().lowercase()

		private fun toGithubAnchor(heading: String): String =
			heading.trim().lowercase().replace(Regex("[^a-z0-9\\s-]"), "").replace(Regex("\\s+"), "-")

		private fun recordError(template: File, lineNo: Int, message: String) {
			errors += "${relativePath(template)}:$lineNo: $message"
		}

		private fun formatOptions(label: String, options: List<String>, limit: Int = 20): String {
			if (options.isEmpty()) return ""
			val shown = options.take(limit)
			val sb = StringBuilder("\n    ").append(label).append(':')
			shown.forEach { option -> sb.append("\n      - ").append(option) }
			if (options.size > limit) sb.append("\n      - ... (").append(options.size - limit).append(" more)")
			return sb.toString()
		}

		private fun suggestStrings(query: String, candidates: List<String>, limit: Int): List<String> {
			if (candidates.isEmpty()) return emptyList()
			val qTokens = tokenize(query)
			val scored = candidates.mapNotNull { candidate ->
				val score = similarityScore(query, qTokens, candidate)
				if (score > 0) candidate to score else null
			}.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
				.map { it.first }
				.take(limit)
			return if (scored.isNotEmpty()) scored else candidates.take(limit)
		}

		private fun tokenize(text: String): Set<String> =
			text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }.toSet()

		private fun similarityScore(query: String, qTokens: Set<String>, candidate: String): Int {
			val qLow = query.lowercase()
			val cLow = candidate.lowercase()
			var score = 0
			if (cLow == qLow) score += 100
			if (cLow.contains(qLow) || qLow.contains(cLow)) score += 30
			val cTokens = tokenize(candidate)
			val overlap = qTokens.intersect(cTokens).size
			score += overlap * 15
			return score
		}

		private inner class FileResolver(
			private val currentDir: File,
			private val moduleRoots: Map<String, File>
		) {
			private val skippedDirs = ReactorConfig.GENERATED_DIRS + setOf(ReactorConfig.DIR_GIT, ReactorConfig.DEFAULT_MANIFEST_DIR, "node_modules")
			private val fileCache = LinkedHashMap<String, List<File>>()

			fun rootFor(moduleName: String): File = moduleRoots.getValue(moduleName)

			fun ownerModule(file: File): String {
				val canonical = file.canonicalFile.toPath()
				return moduleRoots.entries.firstOrNull { (_, root) -> canonical.startsWith(root.toPath()) }?.key ?: currentDir.name
			}

			fun resolveSource(target: String, template: File, lineNo: Int): File? {
				if (target.endsWith(".java") || target.endsWith(".kt")) return resolve(target, template, lineNo)
				tryResolveSilent("$target.java")?.let { return it }
				tryResolveSilent("$target.kt")?.let { return it }
				val suggestions = suggestFiles(target, extensions = setOf("java", "kt"))
				recordError(template, lineNo, "Source file for '$target' not found." + formatOptions("Similar source files", suggestions, 10))
				return null
			}

			fun resolve(rawTarget: String, template: File, lineNo: Int): File? {
				val target = rawTarget.trim().replace('\\', '/')
				parseExplicitModule(target)?.let { (modName, innerPath) ->
					val modRoot = moduleRoots[modName]
					if (modRoot == null) {
						recordError(
							template,
							lineNo,
							"Unknown module '$modName' in '$rawTarget'." + formatOptions("Available modules", moduleRoots.keys.sorted(), 30)
						)
						return null
					}
					return resolveInRoot(modName, modRoot, innerPath, template, lineNo)
				}
				File(currentDir, target).takeIf { it.isFile }?.let { return it.canonicalFile }
				val localMatches = searchRoot(currentDir.name, currentDir, target)
				if (localMatches.isNotEmpty()) return pickUnique(localMatches, rawTarget, template, lineNo)
				val crossMatches = moduleRoots.entries.filter { it.key != currentDir.name }
					.flatMap { (name, root) -> searchRoot(name, root, target) }
				if (crossMatches.isNotEmpty()) return pickUnique(crossMatches, rawTarget, template, lineNo)
				val suggestions = suggestFiles(target)
				recordError(template, lineNo, "Could not resolve '$rawTarget'." + formatOptions("Closest matching files", suggestions, 10))
				return null
			}

			fun suggestFiles(query: String, onlyModule: String? = null, extensions: Set<String>? = null): List<String> {
				val clean = query.substringAfter(':').trim().replace('\\', '/').trimStart('/')
				val fileNameQuery = clean.substringAfterLast('/')
				val qTokens = tokenize(clean)
				val rootsToSearch = if (onlyModule != null) {
					listOfNotNull(moduleRoots[onlyModule]?.let { onlyModule to it })
				} else {
					moduleRoots.entries.map { it.key to it.value }
				}
				val candidates = mutableListOf<Pair<String, Int>>()
				rootsToSearch.forEach { (modName, root) ->
					filesIn(modName, root).forEach { file ->
						if (extensions != null && file.extension.lowercase() !in extensions) return@forEach
						val rel = file.relativeTo(root).invariantSeparatorsPath
						val label = if (modName == currentDir.name) rel else "$modName:$rel"
						var score = similarityScore(fileNameQuery, qTokens, file.name) + similarityScore(clean, qTokens, rel) / 2
						if (modName == currentDir.name && score > 0) score += 10
						if (score > 0) candidates += label to score
					}
				}
				return candidates
					.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
					.map { it.first }
					.distinct()
					.take(10)
			}

			private fun tryResolveSilent(rawTarget: String): File? {
				val target = rawTarget.trim().replace('\\', '/')
				parseExplicitModule(target)?.let { (modName, innerPath) ->
					val modRoot = moduleRoots[modName] ?: return null
					File(modRoot, innerPath).takeIf { it.isFile }?.let { return it.canonicalFile }
					val matches = searchRoot(modName, modRoot, innerPath)
					return if (matches.size == 1) matches.single() else null
				}
				File(currentDir, target).takeIf { it.isFile }?.let { return it.canonicalFile }
				val local = searchRoot(currentDir.name, currentDir, target)
				if (local.size == 1) return local.single()
				if (local.size > 1) return null
				val cross = moduleRoots.entries.filter { it.key != currentDir.name }
					.flatMap { (name, root) -> searchRoot(name, root, target) }
				return if (cross.size == 1) cross.single() else null
			}

			private fun pickUnique(matches: List<File>, label: String, template: File, lineNo: Int): File? = when (matches.size) {
				0 -> null
				1 -> matches.single()
				else -> {
					recordError(template, lineNo, "Ambiguous reference '$label'." + formatOptions("Matching files", matches.map { relativePath(it) }, 20))
					null
				}
			}

			private fun parseExplicitModule(target: String): Pair<String, String>? {
				if (target.startsWith(":")) {
					val body = target.removePrefix(":")
					val sep = body.indexOf('/')
					if (sep > 0) return body.substring(0, sep) to body.substring(sep + 1)
				}
				val colon = target.indexOf(':')
				if (colon > 0 && !target.contains("://")) {
					val prefix = target.substring(0, colon)
					if (prefix in moduleRoots || !prefix.contains('/')) return prefix to target.substring(colon + 1)
				}
				return null
			}

			private fun resolveInRoot(modName: String, root: File, innerPath: String, template: File, lineNo: Int): File? {
				File(root, innerPath).takeIf { it.isFile }?.let { return it.canonicalFile }
				val matches = searchRoot(modName, root, innerPath)
				if (matches.isNotEmpty()) return pickUnique(matches, "$modName:$innerPath", template, lineNo)
				val suggestions = suggestFiles(innerPath, onlyModule = modName)
				recordError(
					template,
					lineNo,
					"Could not resolve '$innerPath' in module '$modName'." + formatOptions("Closest matching files in $modName", suggestions, 10)
				)
				return null
			}

			private fun filesIn(name: String, root: File): List<File> = fileCache.getOrPut(name) {
				root.walkTopDown()
					.onEnter { dir -> dir == root || dir.name !in skippedDirs }
					.filter { it.isFile }
					.map { it.canonicalFile }
					.toList()
			}

			private fun searchRoot(name: String, root: File, query: String): List<File> {
				val files = filesIn(name, root)
				val normalized = query.trimStart('/')
				if ('/' in normalized) {
					return files.filter {
						val rel = it.relativeTo(root).invariantSeparatorsPath
						rel == normalized || rel.endsWith("/$normalized")
					}
				}
				if ('.' in normalized && !KNOWN_EXTENSIONS.any { normalized.endsWith(it, ignoreCase = true) }) {
					val relPath = normalized.replace('.', '/')
					return files.filter {
						val rel = it.relativeTo(root).invariantSeparatorsPath
						rel.endsWith("/$relPath.java") || rel.endsWith("/$relPath.kt")
					}
				}
				val candidates = if ('.' in normalized) listOf(normalized) else listOf(normalized, "$normalized.java", "$normalized.kt")
				return files.filter { it.name in candidates }
			}
		}
	}

	companion object {
		private const val STATE_RELATIVE_PATH = "build/render-docs/state.properties"
		private val DIRECTIVE_CALL = Regex("""^@@([A-Z_]+)\((.*)\)$""")
		private val UNKNOWN_INLINE_DIRECTIVE = Regex("""@@([A-Z_]+)\(""")
		private val KNOWN_INLINE_DIRECTIVES = setOf("SECTION_LINK", "LINK", "PROPERTY")
		private val CROSS_SECTION_LINK = Regex("""^([^,]+\.md)\s*,\s*(.+)$""", RegexOption.IGNORE_CASE)
		private val HEADING_REGEX = Regex("""^#{1,6}\s+(.+)$""")
		private val MARKDOWN_LINK = Regex("""!?\[[^\]]*]\(([^)]+)\)""")
		private val CODE_START_TAG_REGEX = Regex("""##CODE_START:([A-Za-z0-9_.:-]+)""")
		private val KNOWN_EXTENSIONS = listOf(
			".java", ".kt", ".kts", ".md", ".txt", ".properties", ".toml", ".yml", ".yaml",
			".xml", ".json", ".html", ".css", ".js", ".sh", ".bat", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp"
		)

		/// Renders all templates for `projDir` (or verifies zero drift when `checkOnlyMode` is true) and validates relative links.
		fun renderAndVerify(
			projDir: File,
			reactorRoot: File,
			buildRoot: File,
			ignored: Set<String>,
			templatesRel: String,
			outputRel: String,
			version: String,
			props: Map<String, String>,
			linkModeVal: String?,
			scmBaseVal: String?,
			scmBranchVal: String?,
			checkOnlyMode: Boolean,
			logger: Logger
		) {
			val templatesDir = resolvePath(projDir, templatesRel).canonicalFile
			val outputDir = resolvePath(projDir, outputRel).canonicalFile
			RenderEngine(
				projDir = projDir,
				reactorRoot = reactorRoot,
				buildRoot = buildRoot,
				ignored = ignored,
				templatesDir = templatesDir,
				outputDir = outputDir,
				version = version,
				props = props,
				linkModeVal = linkModeVal,
				scmBaseVal = scmBaseVal,
				scmBranchVal = scmBranchVal,
				checkOnlyMode = checkOnlyMode,
				logger = logger
			).execute()
		}

		/// Copies non-injected prose edits from `existingLines` back into `segments` while preserving every `@@...` directive.
		internal fun reverseSyncProse(segments: List<TemplateSegment>, existingLines: List<String>): ReverseSyncResult {
			val matchedAnchors = LinkedHashMap<Int, IntRange>()
			var searchPos = 0
			segments.forEachIndexed { idx, segment ->
				if (segment is TemplateSegment.Injected) {
					val found = findSublist(existingLines, segment.renderedLines, searchPos)
					if (found >= 0) {
						matchedAnchors[idx] = found until (found + segment.renderedLines.size)
						searchPos = found + segment.renderedLines.size
					}
				}
			}

			val anchorIndices = matchedAnchors.keys.sorted()
			val outLines = mutableListOf<String>()
			val unbackportable = mutableListOf<String>()
			var proseChanged = false

			fun processGap(segStart: Int, segEnd: Int, lineStart: Int, lineEnd: Int) {
				val gapSegments = if (segStart < segEnd) segments.subList(segStart, segEnd) else emptyList()
				val existingSlice = if (lineStart < lineEnd) existingLines.subList(lineStart, lineEnd) else emptyList()
				val unmatchedInjected = gapSegments.filterIsInstance<TemplateSegment.Injected>()

				if (unmatchedInjected.isEmpty()) {
					val expectedProse = gapSegments.filterIsInstance<TemplateSegment.Prose>().flatMap { it.templateLines }
					if (existingSlice != expectedProse) proseChanged = true
					outLines += existingSlice
					return
				}

				unmatchedInjected.forEach { inj ->
					unbackportable += "line ${inj.lineNo}: ${inj.templateLine.trim()}"
				}

				if (unmatchedInjected.size == 1 && isCodeFenceBlock(unmatchedInjected.single().renderedLines)) {
					val fenceRange = findCodeFenceRange(existingSlice)
					if (fenceRange != null) {
						val inj = unmatchedInjected.single()
						val injIdx = gapSegments.indexOf(inj)
						val expectedBefore = gapSegments.subList(0, injIdx).filterIsInstance<TemplateSegment.Prose>().flatMap { it.templateLines }
						val expectedAfter = gapSegments.subList(injIdx + 1, gapSegments.size).filterIsInstance<TemplateSegment.Prose>().flatMap { it.templateLines }
						val actualBefore = existingSlice.subList(0, fenceRange.first)
						val actualAfter = existingSlice.subList(fenceRange.last + 1, existingSlice.size)
						if (actualBefore != expectedBefore || actualAfter != expectedAfter) proseChanged = true
						outLines += actualBefore
						outLines += inj.templateLine
						outLines += actualAfter
						return
					}
				}

				gapSegments.forEach { seg ->
					when (seg) {
						is TemplateSegment.Prose -> outLines += seg.templateLines
						is TemplateSegment.Injected -> outLines += seg.templateLine
					}
				}
			}

			var prevSegEnd = 0
			var prevLineEnd = 0
			anchorIndices.forEach { anchorIdx ->
				val range = matchedAnchors.getValue(anchorIdx)
				processGap(prevSegEnd, anchorIdx, prevLineEnd, range.first)
				val anchor = segments[anchorIdx] as TemplateSegment.Injected
				outLines += anchor.templateLine
				prevSegEnd = anchorIdx + 1
				prevLineEnd = range.last + 1
			}
			processGap(prevSegEnd, segments.size, prevLineEnd, existingLines.size)

			return ReverseSyncResult(outLines, proseChanged, unbackportable)
		}

		private fun isCodeFenceBlock(lines: List<String>): Boolean =
			lines.size >= 2 && lines.first().trim().startsWith("```") && lines.last().trim() == "```"

		private fun findCodeFenceRange(lines: List<String>): IntRange? {
			val start = lines.indexOfFirst { it.trim().startsWith("```") }
			if (start < 0) return null
			val endOffset = lines.drop(start + 1).indexOfFirst { it.trim() == "```" }
			if (endOffset < 0) return null
			return start..(start + 1 + endOffset)
		}

		private fun findSublist(haystack: List<String>, needle: List<String>, startIndex: Int): Int {
			if (needle.isEmpty()) return startIndex
			val limit = haystack.size - needle.size
			var i = startIndex
			while (i <= limit) {
				var match = true
				var j = 0
				while (j < needle.size) {
					if (haystack[i + j] != needle[j]) {
						match = false
						break
					}
					j++
				}
				if (match) return i
				i++
			}
			return -1
		}

		private fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace("\r", "\n")

		private fun splitNormalizedLines(text: String): List<String> {
			if (text.isEmpty()) return emptyList()
			val stripped = text.trimEnd('\n')
			return if (stripped.isEmpty()) emptyList() else stripped.split('\n')
		}

		private fun sha256(text: String): String {
			val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
			return digest.joinToString("") { "%02x".format(it) }
		}

		private fun writeStateFile(stateFile: File, state: Map<String, String>) {
			PropertiesFile.create().setAll(state).save(stateFile, sorted = true)
		}
	}
}
