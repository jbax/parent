package org.jbax

import org.gradle.api.logging.*
import java.io.*
import java.util.*

/// Drift detection, rendered-doc prose rescue, and state persistence for `render-docs`.
internal object DocsReverseSync {
	private const val STATE_RELATIVE_PATH = "build/render-docs/state.properties"

	/// Reconciles rendered output with existing files on disk, rescues direct prose edits back into templates,
	/// and writes updated docs + `build/render-docs/state.properties` unless running in `--check` mode.
	fun reconcileAndWrite(projDir: File, templatesDir: File, renderedByTemplate: Map<File, Pair<File, RenderedDocument>>, checkOnlyMode: Boolean, logger: Logger) {
		val stateFile = projDir / STATE_RELATIVE_PATH
		val state = LinkedHashMap(readPropertiesFile(stateFile))
		val git = GitRepo(projDir)
		val inGitRepo = git.isGitRepo()
		val driftFailures = mutableListOf<String>()
		var stateModified = false
		fun saveStateIfModified() { if (stateModified) PropertiesFile.create().setAll(state).save(stateFile, sorted = true) }

		renderedByTemplate.forEach { (template, pair) ->
			val (destFile, doc) = pair
			val templateRel = template.invariantRelativePath(projDir)
			val destRel = destFile.invariantRelativePath(projDir)
			val relKey = template.relativeTo(templatesDir).unixPath

			if (!destFile.isFile) {
				if (checkOnlyMode) driftFailures += "Missing rendered document '$destRel' for template '$templateRel'. Run './gradlew render-docs'."
				return@forEach
			}

			val existingContent = normalizeNewlines(destFile.readUtf8())
			if (existingContent == doc.rendered) return@forEach

			val currentTemplateHash = sha256Hex(normalizeNewlines(template.readUtf8()))
			val existingHash = sha256Hex(existingContent)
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

			when {
				renderedEdited && templateEdited -> driftFailures += "Conflict detected between template '$templateRel' and rendered document '$destRel': both were modified since the last render. No template changes were overwritten. Keep your desired edits in '$templateRel', then revert or delete '$destRel' and re-run './gradlew render-docs'."
				renderedEdited -> {
					val rescue = reverseSyncProse(doc.segments, splitNormalizedLines(existingContent))
					val msg = StringBuilder("Direct edit detected in rendered document '$destRel'.")
					val templateHashToRecord = if (rescue.proseChanged) {
						val updatedTemplateText = rescue.updatedTemplateLines.joinToString("\n") + "\n"
						template.writeUtf8(updatedTemplateText)
						msg.append("\n  - Copied non-injected prose changes back into template '$templateRel'.")
						sha256Hex(updatedTemplateText)
					} else currentTemplateHash
					if (!checkOnlyMode) {
						state["$relKey.template"] = templateHashToRecord
						state["$relKey.rendered"] = existingHash
						stateModified = true
					}
					if (rescue.unbackportableEdits.isNotEmpty()) {
						msg.append("\n  - Could not backport edits inside injected region(s) (directives preserved in '$templateRel'):")
						rescue.unbackportableEdits.forEach { msg.append("\n      * ").append(it) }
					}
					msg.append("\n  - Review '$templateRel' and re-run './gradlew render-docs'.")
					driftFailures += msg.toString()
				}
				checkOnlyMode -> driftFailures += "Rendered document '$destRel' is out of date with template '$templateRel'. Run './gradlew render-docs' and commit the updated documentation."
			}
		}

		saveStateIfModified()
		if (driftFailures.isNotEmpty()) fail("render-docs drift detected:\n" + driftFailures.joinToString("\n\n"))

		renderedByTemplate.forEach { (template, pair) ->
			val (destFile, doc) = pair
			if (!checkOnlyMode) {
				destFile.writeUtf8(doc.rendered)
				val relKey = template.relativeTo(templatesDir).unixPath
				state["$relKey.template"] = sha256Hex(normalizeNewlines(template.readUtf8()))
				state["$relKey.rendered"] = sha256Hex(doc.rendered)
				stateModified = true
			}
			logger.lifecycle("render-docs: {} -> {}", template.invariantRelativePath(projDir), destFile.invariantRelativePath(projDir))
		}
		saveStateIfModified()
	}

	private fun List<TemplateSegment>.proseLines(): List<String> = filterIsInstance<TemplateSegment.Prose>().flatMap { it.templateLines }

	/// Copies non-injected prose edits from `existingLines` back into `segments` while preserving every `@@...` directive.
	fun reverseSyncProse(segments: List<TemplateSegment>, existingLines: List<String>): ReverseSyncResult {
		val matchedAnchors = LinkedHashMap<Int, IntRange>()
		var searchPos = 0
		segments.forEachIndexed { idx, segment ->
			if (segment is TemplateSegment.Injected) {
				val found = findSublistFrom(existingLines, segment.renderedLines, searchPos)
				if (found >= 0) {
					matchedAnchors[idx] = found until (found + segment.renderedLines.size)
					searchPos = found + segment.renderedLines.size
				}
			}
		}

		val outLines = mutableListOf<String>()
		val unbackportable = mutableListOf<String>()
		var proseChanged = false

		fun processGap(segStart: Int, segEnd: Int, lineStart: Int, lineEnd: Int) {
			val gapSegments = if (segStart < segEnd) segments.subList(segStart, segEnd) else emptyList()
			val existingSlice = if (lineStart < lineEnd) existingLines.subList(lineStart, lineEnd) else emptyList()
			val unmatchedInjected = gapSegments.filterIsInstance<TemplateSegment.Injected>()

			if (unmatchedInjected.isEmpty()) {
				if (existingSlice != gapSegments.proseLines()) proseChanged = true
				outLines += existingSlice
				return
			}

			unmatchedInjected.forEach { unbackportable += "line ${it.lineNo}: ${it.templateLine.trim()}" }

			if (unmatchedInjected.size == 1 && isCodeFenceBlock(unmatchedInjected.single().renderedLines)) {
				val fenceRange = findCodeFenceRange(existingSlice)
				if (fenceRange != null) {
					val inj = unmatchedInjected.single()
					val injIdx = gapSegments.indexOf(inj)
					val actualBefore = existingSlice.subList(0, fenceRange.first)
					val actualAfter = existingSlice.subList(fenceRange.last + 1, existingSlice.size)
					if (actualBefore != gapSegments.subList(0, injIdx).proseLines() || actualAfter != gapSegments.subList(injIdx + 1, gapSegments.size).proseLines()) proseChanged = true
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
		matchedAnchors.keys.sorted().forEach { anchorIdx ->
			val range = matchedAnchors.getValue(anchorIdx)
			processGap(prevSegEnd, anchorIdx, prevLineEnd, range.first)
			outLines += (segments[anchorIdx] as TemplateSegment.Injected).templateLine
			prevSegEnd = anchorIdx + 1
			prevLineEnd = range.last + 1
		}
		processGap(prevSegEnd, segments.size, prevLineEnd, existingLines.size)
		return ReverseSyncResult(outLines, proseChanged, unbackportable)
	}

	private fun isCodeFenceBlock(lines: List<String>): Boolean = lines.size >= 2 && lines.first().trim().startsWith("```") && lines.last().trim() == "```"

	private fun findCodeFenceRange(lines: List<String>): IntRange? {
		val start = lines.indexOfFirst { it.trim().startsWith("```") }
		if (start < 0) return null
		val endOffset = lines.drop(start + 1).indexOfFirst { it.trim() == "```" }
		return if (endOffset < 0) null else start..(start + 1 + endOffset)
	}

	private fun findSublistFrom(haystack: List<String>, needle: List<String>, startIndex: Int): Int {
		if (needle.isEmpty()) return startIndex
		if (startIndex >= haystack.size) return -1
		val rel = Collections.indexOfSubList(haystack.subList(startIndex, haystack.size), needle)
		return if (rel < 0) -1 else startIndex + rel
	}
}
