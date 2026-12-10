package org.jbax

import java.io.*

/// Resolves documentation file/class targets across the current module and sibling reactor modules,
/// with fuzzy candidate ranking for validation error hints.
internal class DocsFileResolver(private val currentDir: File, private val moduleRoots: Map<String, File>, private val recordError: (String) -> Unit) {
	private sealed class LookupResult {
		data class Found(val file: File) : LookupResult()
		data class Ambiguous(val label: String, val matches: List<File>) : LookupResult()
		data class UnknownModule(val modName: String) : LookupResult()
		data class NotFoundInModule(val modName: String, val innerPath: String) : LookupResult()
		data class NotFound(val query: String) : LookupResult()
	}

	private val skippedDirs = ReactorConfig.GENERATED_DIRS + setOf(ReactorConfig.DIR_GIT, ReactorConfig.DEFAULT_MANIFEST_DIR, "node_modules")
	private val fileCache = LinkedHashMap<String, List<File>>()

	fun rootFor(moduleName: String): File = moduleRoots.getValue(moduleName)

	fun ownerModule(file: File): String {
		val canonical = file.canonicalFile.toPath()
		return moduleRoots.entries.firstOrNull { (_, root) -> canonical.startsWith(root.toPath()) }?.key ?: currentDir.name
	}

	fun resolveSource(target: String): File? {
		if (target.endsWith(".java") || target.endsWith(".kt")) return resolve(target)
		(lookup("$target.java") as? LookupResult.Found)?.let { return it.file }
		(lookup("$target.kt") as? LookupResult.Found)?.let { return it.file }
		recordError("Source file for '$target' not found." + formatDocOptions("Similar source files", suggestFiles(target, extensions = setOf("java", "kt")), 10))
		return null
	}

	fun resolve(rawTarget: String): File? = when (val result = lookup(rawTarget)) {
		is LookupResult.Found -> result.file
		is LookupResult.Ambiguous -> { recordError("Ambiguous reference '${result.label}'." + formatDocOptions("Matching files", result.matches.map { it.invariantRelativePath(currentDir) }, 20)); null }
		is LookupResult.UnknownModule -> { recordError("Unknown module '${result.modName}' in '$rawTarget'." + formatDocOptions("Available modules", moduleRoots.keys.sorted(), 30)); null }
		is LookupResult.NotFoundInModule -> { recordError("Could not resolve '${result.innerPath}' in module '${result.modName}'." + formatDocOptions("Closest matching files in ${result.modName}", suggestFiles(result.innerPath, onlyModule = result.modName), 10)); null }
		is LookupResult.NotFound -> { recordError("Could not resolve '$rawTarget'." + formatDocOptions("Closest matching files", suggestFiles(result.query), 10)); null }
	}

	fun suggestFiles(query: String, onlyModule: String? = null, extensions: Set<String>? = null): List<String> {
		val clean = query.substringAfter(':').trim().replace('\\', '/').trimStart('/')
		val fileNameQuery = clean.substringAfterLast('/')
		val qTokens = tokenizeQuery(clean)
		val rootsToSearch = if (onlyModule != null) listOfNotNull(moduleRoots[onlyModule]?.let { onlyModule to it }) else moduleRoots.entries.map { it.key to it.value }
		val candidates = mutableListOf<Pair<String, Int>>()
		rootsToSearch.forEach { (modName, root) ->
			filesIn(modName, root).forEach { file ->
				if (extensions != null && file.extension.lowercase() !in extensions) return@forEach
				val rel = file.relativeTo(root).unixPath
				val label = if (modName == currentDir.name) rel else "$modName:$rel"
				var score = similarityScore(fileNameQuery, qTokens, file.name) + similarityScore(clean, qTokens, rel) / 2
				if (modName == currentDir.name && score > 0) score += 10
				if (score > 0) candidates += label to score
			}
		}
		return rankCandidates(candidates, 10)
	}

	private fun matchResult(matches: List<File>, label: String, onEmpty: () -> LookupResult): LookupResult = when (matches.size) {
		0 -> onEmpty()
		1 -> LookupResult.Found(matches.single())
		else -> LookupResult.Ambiguous(label, matches)
	}

	private fun lookup(rawTarget: String): LookupResult {
		val target = rawTarget.trim().replace('\\', '/')
		parseExplicitModule(target)?.let { (modName, innerPath) ->
			val modRoot = moduleRoots[modName] ?: return LookupResult.UnknownModule(modName)
			(modRoot / innerPath).ifFile()?.let { return LookupResult.Found(it.canonicalFile) }
			return matchResult(searchRoot(modName, modRoot, innerPath), "$modName:$innerPath") { LookupResult.NotFoundInModule(modName, innerPath) }
		}
		(currentDir / target).ifFile()?.let { return LookupResult.Found(it.canonicalFile) }
		val localMatches = searchRoot(currentDir.name, currentDir, target)
		if (localMatches.isNotEmpty()) return matchResult(localMatches, rawTarget) { LookupResult.NotFound(target) }
		val crossMatches = moduleRoots.entries.filter { it.key != currentDir.name }.flatMap { (name, root) -> searchRoot(name, root, target) }
		return matchResult(crossMatches, rawTarget) { LookupResult.NotFound(target) }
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

	private fun filesIn(name: String, root: File): List<File> = fileCache.getOrPut(name) {
		root.walkTopDown().onEnter { dir -> dir == root || dir.name !in skippedDirs }.filter { it.isFile }.map { it.canonicalFile }.toList()
	}

	private fun searchRoot(name: String, root: File, query: String): List<File> {
		val files = filesIn(name, root)
		val normalized = query.trimStart('/')
		if ('/' in normalized) return files.filter { val rel = it.relativeTo(root).unixPath; rel == normalized || rel.endsWith("/$normalized") }
		if ('.' in normalized && KNOWN_EXTENSIONS.none { normalized.endsWith(it, ignoreCase = true) }) {
			val relPath = normalized.replace('.', '/')
			return files.filter { val rel = it.relativeTo(root).unixPath; rel.endsWith("/$relPath.java") || rel.endsWith("/$relPath.kt") }
		}
		val candidates = if ('.' in normalized) listOf(normalized) else listOf(normalized, "$normalized.java", "$normalized.kt")
		return files.filter { it.name in candidates }
	}

	companion object {
		private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
		private val KNOWN_EXTENSIONS = listOf(".java", ".kt", ".kts", ".md", ".txt", ".properties", ".toml", ".yml", ".yaml", ".xml", ".json", ".html", ".css", ".js", ".sh", ".bat", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp")

		internal fun formatDocOptions(label: String, options: List<String>, limit: Int = 20): String {
			if (options.isEmpty()) return ""
			val sb = StringBuilder("\n    ").append(label).append(':')
			options.take(limit).forEach { sb.append("\n      - ").append(it) }
			if (options.size > limit) sb.append("\n      - ... (").append(options.size - limit).append(" more)")
			return sb.toString()
		}

		internal fun suggestStrings(query: String, candidates: List<String>, limit: Int): List<String> {
			if (candidates.isEmpty()) return emptyList()
			val qTokens = tokenizeQuery(query)
			val scored = rankCandidates(candidates.mapNotNull { c -> similarityScore(query, qTokens, c).takeIf { it > 0 }?.let { c to it } }, limit)
			return scored.ifEmpty { candidates.take(limit) }
		}

		private fun rankCandidates(candidates: List<Pair<String, Int>>, limit: Int): List<String> =
			candidates.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first }).map { it.first }.distinct().take(limit)

		private fun tokenizeQuery(text: String): Set<String> = text.lowercase().split(NON_ALNUM_REGEX).filter { it.length >= 2 }.toSet()

		private fun similarityScore(query: String, qTokens: Set<String>, candidate: String): Int {
			val qLow = query.lowercase()
			val cLow = candidate.lowercase()
			var score = 0
			if (cLow == qLow) score += 100
			if (cLow.contains(qLow) || qLow.contains(cLow)) score += 30
			score += qTokens.intersect(tokenizeQuery(candidate)).size * 15
			return score
		}
	}
}
