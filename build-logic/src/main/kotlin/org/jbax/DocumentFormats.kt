package org.jbax

import com.fasterxml.jackson.annotation.*
import org.apache.commons.configuration2.*
import org.apache.commons.configuration2.convert.*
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
