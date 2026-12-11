package org.jbax

import groovy.json.*
import java.io.*

/// Stateful fluent `.properties` manager supporting reading, comment-preserving in-place updates, and UTF-8 writing.
class PropertiesFile private constructor(private val sourceFile: File?) {
	private sealed class PropertyLine {
		data class Raw(val text: String) : PropertyLine()
		data class Entry(val key: String, var value: String) : PropertyLine()
	}

	private val lines = mutableListOf<PropertyLine>()
	private val index = LinkedHashMap<String, PropertyLine.Entry>()

	fun get(key: String): String? = index[key]?.value

	fun set(key: String, value: String?): PropertiesFile {
		if (value == null) return this
		index[key]?.let { it.value = value } ?: PropertyLine.Entry(key, value).also { lines += it; index[key] = it }
		return this
	}

	fun setIfNotBlank(key: String, value: String?): PropertiesFile = if (value.isNullOrBlank()) this else set(key, value)

	fun setAll(values: Map<String, String>): PropertiesFile = apply { values.forEach { (k, v) -> set(k, v) } }

	fun remove(key: String): PropertiesFile {
		index.remove(key)?.let { lines.remove(it) }
		return this
	}

	fun removeIf(predicate: (String) -> Boolean): PropertiesFile {
		val doomed = HashSet<PropertyLine.Entry>()
		val iter = index.entries.iterator()
		while (iter.hasNext()) {
			val entry = iter.next()
			if (predicate(entry.key)) { doomed += entry.value; iter.remove() }
		}
		if (doomed.isNotEmpty()) lines.removeAll { it in doomed }
		return this
	}

	fun toMap(): Map<String, String> = index.mapValuesTo(LinkedHashMap()) { it.value.value }

	fun render(sorted: Boolean = false): String {
		val rendered = if (sorted) {
			index.entries.sortedBy { it.key }.map { (k, entry) -> "$k=${entry.value}" }
		} else {
			lines.map { line ->
				when (line) {
					is PropertyLine.Raw -> line.text
					is PropertyLine.Entry -> "${line.key}=${line.value}"
				}
			}
		}
		return if (rendered.isEmpty()) "\n" else rendered.joinToString("\n") + "\n"
	}

	fun save(target: File? = sourceFile, sorted: Boolean = false): File {
		val dest = target ?: throw IllegalStateException("No target file specified for PropertiesFile.save().")
		return dest.writeUtf8(render(sorted))
	}

	companion object {
		fun create(): PropertiesFile = PropertiesFile(null)

		fun parse(text: String, sourceFile: File? = null): PropertiesFile {
			val doc = PropertiesFile(sourceFile)
			splitNormalizedLines(normalizeNewlines(text)).forEach { line ->
				val trimmed = line.trimStart()
				val eq = trimmed.indexOf('=')
				if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!") || eq <= 0) {
					doc.lines += PropertyLine.Raw(line)
				} else {
					doc.set(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1))
				}
			}
			return doc
		}

		fun read(file: File): PropertiesFile = file.ifFile()?.let { parse(it.readUtf8(), it) } ?: PropertiesFile(file)
	}
}

/// Stateful fluent JSON object document supporting reading, in-place mutation, and deterministic rendering.
class JsonDocument private constructor(private val values: LinkedHashMap<String, Any?>) {
	fun set(key: String, value: Any?): JsonDocument = apply { values[key] = unwrap(value) }
	fun setIfNotNull(key: String, value: Any?): JsonDocument = if (value == null) this else set(key, value)
	fun setObject(key: String, configure: JsonDocument.() -> Unit): JsonDocument = set(key, create().apply(configure))
	fun remove(key: String): JsonDocument = apply { values.remove(key) }
	fun get(key: String): Any? = values[key]
	fun string(key: String): String? = values[key]?.toString().trimmedOrNull()
	fun string(key: String, default: String): String = string(key) ?: default
	fun file(key: String): File? = string(key)?.let(::File)
	fun strings(key: String): List<String> = (values[key] as? List<*>)?.map { it.toString() }.orEmpty()

	@Suppress("UNCHECKED_CAST")
	fun objects(key: String): List<JsonDocument> = (values[key] as? List<*>)?.mapNotNull { (it as? Map<String, Any?>)?.let(::of) }.orEmpty()

	fun toMap(): LinkedHashMap<String, Any?> = LinkedHashMap(values)
	fun render(): String = buildString { renderValue(values, 0, this); append('\n') }
	fun writeTo(file: File): File = file.writeUtf8(render())

	companion object {
		fun create(): JsonDocument = JsonDocument(LinkedHashMap())
		fun of(map: Map<String, Any?>): JsonDocument = JsonDocument(LinkedHashMap(map))

		@Suppress("UNCHECKED_CAST")
		fun parse(text: String): JsonDocument = of(JsonSlurper().parseText(text) as Map<String, Any?>)

		@Suppress("UNCHECKED_CAST")
		fun read(file: File): JsonDocument = of(JsonSlurper().parse(file) as Map<String, Any?>)

		fun readOrNull(file: File): JsonDocument? = runCatching { read(file) }.getOrNull()
		fun renderArray(items: List<JsonDocument>): String = buildString { renderValue(items.map { it.values }, 0, this); append('\n') }

		private fun unwrap(value: Any?): Any? = when (value) {
			is JsonDocument -> value.values
			is List<*> -> value.map(::unwrap)
			is Map<*, *> -> LinkedHashMap<Any?, Any?>().apply { value.forEach { (k, v) -> put(k, unwrap(v)) } }
			else -> value
		}

		private fun isPrimitive(value: Any?): Boolean = value == null || value is String || value is Number || value is Boolean

		private fun renderValue(value: Any?, indent: Int, out: StringBuilder) {
			when (value) {
				null -> out.append("null")
				is Boolean, is Number -> out.append(value)
				is String -> out.append(quoteStringLiteral(value))
				is JsonDocument -> renderObject(value.values, indent, out)
				is Map<*, *> -> renderObject(value, indent, out)
				is List<*> -> renderList(value, indent, out)
				else -> out.append(quoteStringLiteral(value.toString()))
			}
		}

		private fun renderObject(map: Map<*, *>, indent: Int, out: StringBuilder) {
			if (map.isEmpty()) { out.append("{}"); return }
			val childIndent = indent + 2
			val pad = " ".repeat(childIndent)
			out.append("{\n")
			map.entries.forEachIndexed { idx, (k, v) ->
				if (idx > 0) out.append(",\n")
				out.append(pad).append(quoteStringLiteral(k.toString())).append(": ")
				renderValue(v, childIndent, out)
			}
			out.append('\n').append(" ".repeat(indent)).append('}')
		}

		private fun renderList(list: List<*>, indent: Int, out: StringBuilder) {
			if (list.isEmpty()) { out.append("[]"); return }
			if (list.all(::isPrimitive)) {
				out.append('[')
				list.forEachIndexed { idx, item -> if (idx > 0) out.append(", "); renderValue(item, indent, out) }
				out.append(']')
				return
			}
			val childIndent = indent + 2
			val pad = " ".repeat(childIndent)
			out.append("[\n")
			list.forEachIndexed { idx, item ->
				if (idx > 0) out.append(",\n")
				out.append(pad)
				renderValue(item, childIndent, out)
			}
			out.append('\n').append(" ".repeat(indent)).append(']')
		}
	}
}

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
			index[key]?.let { it.rawValue = rawValue } ?: SectionLine.Entry(key, rawValue).also { lines += it; index[key] = it }
		}

		fun getUnquoted(key: String): String? = index[key]?.let { unquote(it.rawValue) }
		fun entries(): List<Pair<String, String>> = index.values.map { it.key to unquote(it.rawValue) }
	}

	private val headerComments = mutableListOf<String>()
	private val sections = LinkedHashMap<String, Section>()
	private var activeSection: Section? = null

	fun comment(line: String): TomlDocument = apply {
		activeSection?.let { it.lines += SectionLine.Comment(line) } ?: run { headerComments += line }
	}

	fun section(name: String): TomlDocument = apply { activeSection = sections.getOrPut(name) { Section(name) } }

	fun set(key: String, value: String?): TomlDocument = apply { if (value != null) requireActiveSection().setRaw(key, quoteStringLiteral(value)) }
	fun setIfNotBlank(key: String, value: String?): TomlDocument = if (value.isNullOrBlank()) this else set(key, value)
	fun set(key: String, value: Int): TomlDocument = apply { requireActiveSection().setRaw(key, value.toString()) }
	fun set(key: String, value: Boolean): TomlDocument = apply { requireActiveSection().setRaw(key, value.toString()) }

	fun setAll(entries: Map<String, String>, sorted: Boolean = true): TomlDocument = apply {
		(if (sorted) entries.toSortedMap() else entries).forEach { (k, v) -> set(k, v) }
	}

	fun get(section: String, key: String): String? = sections[section]?.getUnquoted(key).trimmedOrNull()
	fun require(section: String, key: String, message: String): String = get(section, key) ?: fail(message)
	fun getInt(section: String, key: String): Int? = get(section, key)?.toIntOrNull()
	fun requireInt(section: String, key: String, message: String): Int = getInt(section, key) ?: fail(message)
	fun entries(section: String): List<Pair<String, String>> = sections[section]?.entries().orEmpty()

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

	fun writeTo(file: File): File = file.writeUtf8(render())

	private fun requireActiveSection(): Section = activeSection ?: throw IllegalStateException("Select a TOML section with section(\"...\") before setting keys.")

	companion object {
		fun create(): TomlDocument = TomlDocument()

		fun parse(text: String): TomlDocument {
			val doc = TomlDocument()
			text.lineSequence().forEach { rawLine ->
				val trimmed = rawLine.trim()
				if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
				val stripped = stripTrailingComment(trimmed)
				if (stripped.startsWith("[") && stripped.endsWith("]")) {
					stripped.substring(1, stripped.length - 1).trimmedOrNull()?.let(doc::section)
					return@forEach
				}
				val eq = trimmed.indexOf('=')
				if (eq > 0 && doc.activeSection != null) {
					val key = trimmed.substring(0, eq).trim()
					val rawValue = stripTrailingComment(trimmed.substring(eq + 1).trim())
					if (key.isNotEmpty() && rawValue.isNotEmpty()) doc.activeSection!!.setRaw(key, rawValue)
				}
			}
			return doc
		}

		fun read(file: File): TomlDocument = file.ifFile()?.let { parse(it.readUtf8()) } ?: TomlDocument()

		fun quote(value: String): String = quoteStringLiteral(value)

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
						out.append(ch); i++
					}
				}
				return out.toString()
			}
			if (trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'")) return trimmed.substring(1, trimmed.length - 1)
			return trimmed
		}

		private fun stripTrailingComment(rawValue: String): String {
			var inDouble = false
			var inSingle = false
			var escaped = false
			for (i in rawValue.indices) {
				val ch = rawValue[i]
				when {
					inDouble -> if (escaped) escaped = false else if (ch == '\\') escaped = true else if (ch == '"') inDouble = false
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
