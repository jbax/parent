package org.jbax

import java.io.*

/// Stateful fluent `.properties` manager supporting reading, comment-preserving in-place updates, and UTF-8 writing.
class PropertiesFile private constructor(private val sourceFile: File?) {
	private sealed class PropertyLine {
		data class Raw(val text: String) : PropertyLine()
		data class Entry(val key: String, var value: String) : PropertyLine()
	}

	private val lines = mutableListOf<PropertyLine>()
	private val index = LinkedHashMap<String, PropertyLine.Entry>()

	/// Returns the value for `key`, or null if absent.
	fun get(key: String): String? = index[key]?.value

	/// Returns the value for `key`, or an empty string if absent.
	fun getOrEmpty(key: String): String = index[key]?.value.orEmpty()

	/// Sets or rewrites `key=value` in place; skips when `value` is null.
	fun set(key: String, value: String?): PropertiesFile {
		if (value == null) return this
		val existing = index[key]
		if (existing != null) {
			existing.value = value
		} else {
			val entry = PropertyLine.Entry(key, value)
			lines += entry
			index[key] = entry
		}
		return this
	}

	/// Sets or rewrites `key=value` only when `value` is non-blank.
	fun setIfNotBlank(key: String, value: String?): PropertiesFile =
		if (value.isNullOrBlank()) this else set(key, value)

	/// Sets all entries from `values` in iteration order.
	fun setAll(values: Map<String, String>): PropertiesFile {
		values.forEach { (k, v) -> set(k, v) }
		return this
	}

	/// Removes `key` if present.
	fun remove(key: String): PropertiesFile {
		val entry = index.remove(key) ?: return this
		lines.remove(entry)
		return this
	}

	/// Removes every key matching `predicate`.
	fun removeIf(predicate: (String) -> Boolean): PropertiesFile {
		val doomed = index.keys.filter(predicate)
		doomed.forEach(::remove)
		return this
	}

	/// Returns an ordered snapshot map of all key/value entries.
	fun toMap(): Map<String, String> = LinkedHashMap<String, String>().apply {
		index.forEach { (k, entry) -> put(k, entry.value) }
	}

	/// Renders the properties content (preserving comments/order unless `sorted` is true).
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

	/// Writes the rendered content to `target` (defaulting to the file passed to [read]).
	fun save(target: File? = sourceFile, sorted: Boolean = false): File {
		val dest = target ?: throw IllegalStateException("No target file specified for PropertiesFile.save().")
		dest.parentFile?.mkdirs()
		dest.writeText(render(sorted), Charsets.UTF_8)
		return dest
	}

	companion object {
		/// Creates an empty [PropertiesFile] not bound to an existing file.
		fun create(): PropertiesFile = PropertiesFile(null)

		/// Parses a line-oriented `key=value` properties document while preserving comments and blank lines.
		fun parse(text: String, sourceFile: File? = null): PropertiesFile {
			val doc = PropertiesFile(sourceFile)
			val body = text.trimEnd('\n', '\r')
			if (body.isEmpty()) return doc
			body.lines().forEach { line ->
				val trimmed = line.trimStart()
				val eq = trimmed.indexOf('=')
				if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!") || eq <= 0) {
					doc.lines += PropertyLine.Raw(line)
				} else {
					val key = trimmed.substring(0, eq).trim()
					val value = trimmed.substring(eq + 1)
					doc.set(key, value)
				}
			}
			return doc
		}

		/// Reads `file` if it exists, or returns an empty [PropertiesFile] bound to `file` for later [save].
		fun read(file: File): PropertiesFile =
			if (file.isFile) parse(file.readText(Charsets.UTF_8), file) else PropertiesFile(file)
	}
}
