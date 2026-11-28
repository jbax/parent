package org.jbax

import java.io.*

/// Stateful fluent TOML document supporting reading, in-place section/key updates, and deterministic rendering.
class TomlDocument private constructor() {
	private sealed class SectionLine {
		data class Comment(val text: String) : SectionLine()
		data class Entry(val key: String, var rawValue: String) : SectionLine()
	}

	private class Section(val name: String) {
		val lines = mutableListOf<SectionLine>()
		val index = LinkedHashMap<String, SectionLine.Entry>()

		fun setRaw(key: String, rawValue: String) {
			val existing = index[key]
			if (existing != null) {
				existing.rawValue = rawValue
			} else {
				val entry = SectionLine.Entry(key, rawValue)
				lines += entry
				index[key] = entry
			}
		}

		fun getUnquoted(key: String): String? = index[key]?.let { unquote(it.rawValue) }

		fun entries(): List<Pair<String, String>> =
			index.values.map { it.key to unquote(it.rawValue) }
	}

	private val headerComments = mutableListOf<String>()
	private val sections = LinkedHashMap<String, Section>()
	private var activeSection: Section? = null

	/// Appends a `#` comment to the document header (before any section) or to the active section.
	fun comment(line: String): TomlDocument {
		val section = activeSection
		if (section == null) headerComments += line
		else section.lines += SectionLine.Comment(line)
		return this
	}

	/// Selects an existing `[name]` section or creates a new one and makes it active.
	fun section(name: String): TomlDocument {
		activeSection = sections.getOrPut(name) { Section(name) }
		return this
	}

	/// Sets or rewrites a quoted string `key = "..."` in the active section; skips when `value` is null.
	fun set(key: String, value: String?): TomlDocument {
		if (value == null) return this
		requireActiveSection().setRaw(key, quote(value))
		return this
	}

	/// Sets or rewrites a quoted string `key = "..."` in the active section only when `value` is non-blank.
	fun setIfNotBlank(key: String, value: String?): TomlDocument =
		if (value.isNullOrBlank()) this else set(key, value)

	/// Sets or rewrites an integer `key = <n>` in the active section.
	fun set(key: String, value: Int): TomlDocument {
		requireActiveSection().setRaw(key, value.toString())
		return this
	}

	/// Sets or rewrites a boolean `key = true|false` in the active section.
	fun set(key: String, value: Boolean): TomlDocument {
		requireActiveSection().setRaw(key, value.toString())
		return this
	}

	/// Sets all string entries in the active section (sorted by key by default for deterministic output).
	fun setAll(entries: Map<String, String>, sorted: Boolean = true): TomlDocument {
		val ordered = if (sorted) entries.toSortedMap() else entries
		ordered.forEach { (k, v) -> set(k, v) }
		return this
	}

	/// Reads a string value from `[section]`, or null if missing.
	fun get(section: String, key: String): String? = sections[section]?.getUnquoted(key)

	/// Reads an integer value from `[section]`, or null if missing or non-numeric.
	fun getInt(section: String, key: String): Int? = get(section, key)?.toIntOrNull()

	/// Returns all key/value pairs in `[section]` in declaration order.
	fun entries(section: String): List<Pair<String, String>> = sections[section]?.entries().orEmpty()

	/// Renders the complete TOML document with a trailing newline.
	fun render(): String = buildString {
		headerComments.forEach { append("# ").append(it).append('\n') }
		var wroteAny = headerComments.isNotEmpty()
		sections.values.forEach { sec ->
			if (wroteAny) append('\n')
			append('[').append(sec.name).append("]\n")
			sec.lines.forEach { line ->
				when (line) {
					is SectionLine.Comment -> append("# ").append(line.text).append('\n')
					is SectionLine.Entry -> append(line.key).append(" = ").append(line.rawValue).append('\n')
				}
			}
			wroteAny = true
		}
	}

	/// Writes the rendered TOML document to `file` as UTF-8, creating parent directories if needed.
	fun writeTo(file: File): File {
		file.parentFile?.mkdirs()
		file.writeText(render(), Charsets.UTF_8)
		return file
	}

	private fun requireActiveSection(): Section =
		activeSection ?: throw IllegalStateException("Select a TOML section with section(\"...\") before setting keys.")

	companion object {
		/// Creates an empty [TomlDocument].
		fun create(): TomlDocument = TomlDocument()

		/// Parses a sectioned TOML document from `text`.
		fun parse(text: String): TomlDocument {
			val doc = TomlDocument()
			text.lineSequence().forEach { rawLine ->
				val trimmed = rawLine.trim()
				if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
				val stripped = stripTrailingComment(trimmed)
				if (stripped.startsWith("[") && stripped.endsWith("]")) {
					val name = stripped.substring(1, stripped.length - 1).trim()
					if (name.isNotEmpty()) doc.section(name)
					return@forEach
				}
				val eq = trimmed.indexOf('=')
				if (eq > 0 && doc.activeSection != null) {
					val key = trimmed.substring(0, eq).trim()
					val rawValue = stripTrailingComment(trimmed.substring(eq + 1).trim())
					if (key.isNotEmpty() && rawValue.isNotEmpty()) {
						doc.activeSection!!.setRaw(key, rawValue)
					}
				}
			}
			return doc
		}

		/// Parses a sectioned TOML document from `file` (empty document if the file does not exist).
		fun read(file: File): TomlDocument =
			if (file.isFile) parse(file.readText(Charsets.UTF_8)) else TomlDocument()

		/// Escapes and double-quotes a TOML/JSON basic string literal.
		fun quote(value: String): String = buildString {
			append('"')
			for (ch in value) {
				when (ch) {
					'\\' -> append("\\\\")
					'"' -> append("\\\"")
					'\n' -> append("\\n")
					'\r' -> append("\\r")
					'\t' -> append("\\t")
					else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
				}
			}
			append('"')
		}

		/// Unquotes a TOML basic or single-quoted string literal (unescaping standard sequences).
		fun unquote(raw: String): String {
			val trimmed = raw.trim()
			if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
				val body = trimmed.substring(1, trimmed.length - 1)
				if ('\\' !in body) return body
				val out = StringBuilder(body.length)
				var i = 0
				while (i < body.length) {
					val ch = body[i]
					if (ch == '\\' && i + 1 < body.length) {
						when (val next = body[i + 1]) {
							'\\' -> { out.append('\\'); i += 2 }
							'"' -> { out.append('"'); i += 2 }
							'n' -> { out.append('\n'); i += 2 }
							'r' -> { out.append('\r'); i += 2 }
							't' -> { out.append('\t'); i += 2 }
							'u' -> {
								val hex = if (i + 6 <= body.length) body.substring(i + 2, i + 6).toIntOrNull(16) else null
								if (hex != null) { out.append(hex.toChar()); i += 6 } else { out.append(ch); i++ }
							}
							else -> { out.append(next); i += 2 }
						}
					} else {
						out.append(ch)
						i++
					}
				}
				return out.toString()
			}
			if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) {
				return trimmed.substring(1, trimmed.length - 1)
			}
			return trimmed
		}

		private fun stripTrailingComment(rawValue: String): String {
			var inDouble = false
			var inSingle = false
			var escaped = false
			for (i in rawValue.indices) {
				val ch = rawValue[i]
				when {
					inDouble -> {
						if (escaped) escaped = false
						else if (ch == '\\') escaped = true
						else if (ch == '"') inDouble = false
					}
					inSingle -> if (ch == '\'') inSingle = false
					ch == '"' -> inDouble = true
					ch == '\'' -> inSingle = true
					ch == '#' -> return rawValue.substring(0, i).trim()
				}
			}
			return rawValue
		}
	}
}
