package org.jbax

import groovy.json.*
import java.io.*

/// Stateful fluent JSON object document supporting reading, in-place mutation, and deterministic rendering.
class JsonDocument private constructor(private val values: LinkedHashMap<String, Any?>) {

	/// Sets or rewrites `key` to `value` (unwrapping nested [JsonDocument]s automatically).
	fun set(key: String, value: Any?): JsonDocument {
		values[key] = unwrap(value)
		return this
	}

	/// Sets or rewrites `key` only when `value` is non-null.
	fun setIfNotNull(key: String, value: Any?): JsonDocument =
		if (value == null) this else set(key, value)

	/// Sets or rewrites `key` to a nested [JsonDocument] populated by `configure`.
	fun setObject(key: String, configure: JsonDocument.() -> Unit): JsonDocument =
		set(key, create().apply(configure))

	/// Removes `key` if present.
	fun remove(key: String): JsonDocument {
		values.remove(key)
		return this
	}

	/// Returns the raw value associated with `key`, or null.
	fun get(key: String): Any? = values[key]

	/// Returns `key` as a string, or null if absent.
	fun string(key: String): String? = values[key]?.toString()

	/// Returns `key` as a list of strings (empty if absent or not a list).
	fun strings(key: String): List<String> =
		(values[key] as? List<*>)?.map { it.toString() }.orEmpty()

	/// Returns `key` as a list of nested [JsonDocument] objects (empty if absent).
	@Suppress("UNCHECKED_CAST")
	fun objects(key: String): List<JsonDocument> =
		(values[key] as? List<*>)?.mapNotNull { (it as? Map<String, Any?>)?.let(::of) }.orEmpty()

	/// Returns the underlying ordered map representation.
	fun toMap(): LinkedHashMap<String, Any?> = LinkedHashMap(values)

	/// Renders this JSON object with deterministic 2-space indentation, keeping flat primitive arrays inline.
	fun render(): String = buildString {
		renderValue(values, 0, this)
		append('\n')
	}

	/// Writes the rendered JSON document to `file` as UTF-8, creating parent directories if needed.
	fun writeTo(file: File): File {
		file.parentFile?.mkdirs()
		file.writeText(render(), Charsets.UTF_8)
		return file
	}

	companion object {
		/// Creates an empty [JsonDocument].
		fun create(): JsonDocument = JsonDocument(LinkedHashMap())

		/// Creates a [JsonDocument] initialized from an existing map (shallow copy for isolated edits).
		fun of(map: Map<String, Any?>): JsonDocument = JsonDocument(LinkedHashMap(map))

		/// Parses a JSON object from `text`.
		@Suppress("UNCHECKED_CAST")
		fun parse(text: String): JsonDocument =
			of(JsonSlurper().parseText(text) as Map<String, Any?>)

		/// Reads a JSON object from `file`.
		@Suppress("UNCHECKED_CAST")
		fun read(file: File): JsonDocument =
			of(JsonSlurper().parse(file) as Map<String, Any?>)

		/// Reads a JSON object from `file`, or returns null if missing or malformed.
		fun readOrNull(file: File): JsonDocument? = runCatching { read(file) }.getOrNull()

		/// Renders a top-level JSON array of [JsonDocument]s with deterministic formatting.
		fun renderArray(items: List<JsonDocument>): String = buildString {
			renderValue(items.map { it.values }, 0, this)
			append('\n')
		}

		private fun unwrap(value: Any?): Any? = when (value) {
			is JsonDocument -> value.values
			is List<*> -> value.map(::unwrap)
			is Map<*, *> -> LinkedHashMap<Any?, Any?>().apply {
				value.forEach { (k, v) -> put(k, unwrap(v)) }
			}
			else -> value
		}

		private fun isPrimitive(value: Any?): Boolean =
			value == null || value is String || value is Number || value is Boolean

		private fun renderValue(value: Any?, indent: Int, out: StringBuilder) {
			when (value) {
				null -> out.append("null")
				is Boolean, is Number -> out.append(value)
				is String -> out.append(TomlDocument.quote(value))
				is JsonDocument -> renderObject(value.values, indent, out)
				is Map<*, *> -> renderObject(value, indent, out)
				is List<*> -> renderList(value, indent, out)
				else -> out.append(TomlDocument.quote(value.toString()))
			}
		}

		private fun renderObject(map: Map<*, *>, indent: Int, out: StringBuilder) {
			if (map.isEmpty()) {
				out.append("{}")
				return
			}
			val childIndent = indent + 2
			val pad = " ".repeat(childIndent)
			out.append("{\n")
			val entries = map.entries.toList()
			entries.forEachIndexed { idx, (k, v) ->
				if (idx > 0) out.append(",\n")
				out.append(pad).append(TomlDocument.quote(k.toString())).append(": ")
				renderValue(v, childIndent, out)
			}
			out.append('\n').append(" ".repeat(indent)).append('}')
		}

		private fun renderList(list: List<*>, indent: Int, out: StringBuilder) {
			if (list.isEmpty()) {
				out.append("[]")
				return
			}
			if (list.all(::isPrimitive)) {
				out.append('[')
				list.forEachIndexed { idx, item ->
					if (idx > 0) out.append(", ")
					renderValue(item, indent, out)
				}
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
