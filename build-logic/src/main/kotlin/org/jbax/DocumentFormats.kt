package org.jbax

import com.fasterxml.jackson.annotation.*
import org.apache.commons.configuration2.*
import org.apache.commons.configuration2.convert.*
import org.apache.commons.text.*
import org.apache.commons.text.lookup.*
import tools.jackson.core.util.*
import tools.jackson.databind.*
import tools.jackson.databind.json.*
import tools.jackson.dataformat.toml.*
import tools.jackson.module.kotlin.*
import java.io.*

private val JSON_PRETTY_PRINTER: DefaultPrettyPrinter = DefaultPrettyPrinter(
	Separators.createDefaultInstance()
		.withObjectNameValueSpacing(Separators.Spacing.AFTER)
		.withObjectEmptySeparator("")
		.withArrayEmptySeparator("")
).withObjectIndenter(DefaultIndenter("  ", "\n"))
	.withArrayIndenter(DefaultIndenter("  ", "\n"))

private val NON_NULL_INCLUSION: JsonInclude.Value = JsonInclude.Value.construct(JsonInclude.Include.NON_NULL, JsonInclude.Include.NON_NULL)

/// Shared Jackson 3 JSON mapper with Kotlin data-class support, strict trailing-token rejection, and non-null inclusion.
@PublishedApi internal val JSON_MAPPER: JsonMapper = JsonMapper.builder()
	.addModule(kotlinModule())
	.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
	.defaultPrettyPrinter(JSON_PRETTY_PRINTER)
	.changeDefaultPropertyInclusion { NON_NULL_INCLUSION }
	.build()

/// Shared Jackson 3 TOML mapper with Kotlin data-class support and non-null inclusion.
@PublishedApi internal val TOML_MAPPER: TomlMapper = TomlMapper.builder()
	.addModule(kotlinModule())
	.changeDefaultPropertyInclusion { NON_NULL_INCLUSION }
	.build()

/// Serializes `value` as deterministic pretty or compact JSON using Jackson 3.
fun toJson(value: Any, pretty: Boolean = true): String =
	if (pretty) JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n"
	else JSON_MAPPER.writeValueAsString(value)

/// Parses JSON `text` into typed Kotlin class `T` using Jackson 3.
inline fun <reified T> parseJson(text: String): T = JSON_MAPPER.readValue(text)

/// Reads JSON `file` into typed Kotlin class `T` using Jackson 3.
inline fun <reified T> readJson(file: File): T = JSON_MAPPER.readValue(file)

/// Serializes `value` as TOML 1.0 using Jackson 3.
fun toToml(value: Any): String = TOML_MAPPER.writeValueAsString(value)

/// Parses TOML `text` into typed Kotlin class `T` using Jackson 3.
inline fun <reified T> parseToml(text: String): T = TOML_MAPPER.readValue(text)

/// Reads TOML `file` into typed Kotlin class `T` using Jackson 3.
inline fun <reified T> readToml(file: File): T = TOML_MAPPER.readValue(file)

/// Creates an Apache Commons Configuration 2 `PropertiesConfiguration` in JDK `java.util.Properties` compatibility mode (comment-preserving, lossless escaping, no interpolation).
internal fun newPropertiesConfig(): PropertiesConfiguration = PropertiesConfiguration().apply {
	listDelimiterHandler = DisabledListDelimiterHandler.INSTANCE
	ioFactory = PropertiesConfiguration.JupIOFactory(true)
	layout.globalSeparator = "="
	layout.lineSeparator = "\n"
	isIncludesAllowed = false
	interpolator = null
}

/// Loads `file` into a comment-preserving `PropertiesConfiguration` (empty when absent).
internal fun loadPropertiesConfig(file: File): PropertiesConfiguration = newPropertiesConfig().apply {
	if (file.isFile) {
		val normalized = normalizeNewlines(file.readUtf8())
		if (normalized.isNotBlank()) read(StringReader(normalized))
	}
}

/// Renders a `PropertiesConfiguration` with Unix newlines, optionally sorted by key.
internal fun PropertiesConfiguration.renderProperties(sorted: Boolean = false): String {
	val src = this
	val target = if (sorted) newPropertiesConfig().apply {
		src.keys.asSequence().toList().sorted().forEach { k -> src.getProperty(k)?.let { setProperty(k, it) } }
	} else src
	val out = normalizeNewlines(StringWriter().also { target.write(it) }.toString())
	return if (out.isEmpty()) "\n" else if (out.endsWith("\n")) out else "$out\n"
}

/// Atomically writes `values` to `file` as a standard `.properties` file.
fun writePropertiesFile(file: File, values: Map<String, String>, sorted: Boolean = false): File =
	writeFileAtomically(file, newPropertiesConfig().apply { values.forEach { (k, v) -> setProperty(k, v) } }.renderProperties(sorted))

/// Reads `file` (when present), applies `edit`, and atomically writes the comment-preserving result to `target`.
fun editPropertiesFile(file: File, target: File = file, edit: PropertiesConfiguration.() -> Unit): File =
	writeFileAtomically(target, loadPropertiesConfig(file).apply(edit).renderProperties())

private val PROPERTY_REF_REGEX = Regex("""(?<!\$)\$\(([^()]+)\)""")

/// Extracts unescaped `$(key)` names referenced directly in `value` (stripping any `:-default` suffix).
internal fun referencedPropertyKeys(value: String): Set<String> =
	if ("$(" !in value) emptySet()
	else PROPERTY_REF_REGEX.findAll(value).map { it.groupValues[1].substringBefore(":-").trim() }.filter { it.isNotEmpty() }.toSet()

/// Returns all keys transitively referenced via `$(key)` starting from `roots` in `entries`.
internal fun transitiveReferencedKeys(roots: Collection<String>, entries: Map<String, String>): Set<String> {
	val visited = LinkedHashSet<String>()
	val queue = ArrayDeque(roots)
	while (queue.isNotEmpty()) {
		val key = queue.removeFirst()
		val raw = entries[key] ?: continue
		for (ref in referencedPropertyKeys(raw)) {
			if (visited.add(ref)) queue.addLast(ref)
		}
	}
	return visited
}

/// Stores `key = rawValue` into `target`, expanding unescaped self-references `$(key)` against any lower-layer value already in `target`.
internal fun putLayeredProperty(target: MutableMap<String, String>, key: String, rawValue: String) {
	val previous = target[key]
	val expanded = if (previous != null && "$($key)" in rawValue) {
		Regex("""(?<!\$)\$\(${Regex.escape(key)}\)""").replace(rawValue) { Regex.escapeReplacement(previous) }
	} else rawValue
	target[key] = expanded
}

/// Overlays `source` onto `target` using [putLayeredProperty] so self-references `$(key)` compose with lower layers.
internal fun putAllLayeredProperties(target: MutableMap<String, String>, source: Map<String, String>) {
	source.forEach { (k, v) -> putLayeredProperty(target, k, v) }
}

/// Resolves `$(key)` references across `entries` (with optional `fallback` lookup) via Apache Commons Text [StringSubstitutor].
/// Supports transitive chains, `$(key:-default)` defaults, and `$$(` literal escaping; fails fast on unknown keys or cycles.
internal fun resolvePropertyReferences(
	entries: Map<String, String>,
	fallback: Map<String, String> = emptyMap(),
	label: String
): LinkedHashMap<String, String> {
	if (entries.values.none { "$(" in it }) return LinkedHashMap(entries)
	val substitutor = StringSubstitutor(StringLookup { key -> entries[key] ?: fallback[key] }, "$(", ")", '$').apply {
		isEnableSubstitutionInVariables = false
		isEnableUndefinedVariableException = true
	}
	val resolved = LinkedHashMap<String, String>(entries.size)
	entries.forEach { (key, raw) ->
		resolved[key] = if ("$(" !in raw) raw else try {
			substitutor.replace(raw)
		} catch (e: IllegalStateException) {
			fail("Circular property reference in $label property '$key': ${e.message}")
		} catch (e: IllegalArgumentException) {
			fail("Unknown property reference in $label property '$key': ${e.message}")
		}
	}
	return resolved
}
