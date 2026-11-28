package org.jbax

import org.gradle.api.*
import java.time.*
import java.time.format.*

/// Renders configurable version templates with lazy placeholder resolution.
object VersionFormat {
	private val tokenPattern = Regex("\\{([A-Za-z][A-Za-z0-9_]*)(?::([^}]+))?}")

	fun render(
		template: String,
		values: Map<String, () -> String>,
		now: LocalDateTime = LocalDateTime.now()
	): String {
		if (template.isBlank()) throw GradleException("Version format template must not be blank.")
		val cache = HashMap<String, String>()
		val rendered = tokenPattern.replace(template) { match ->
			val name = match.groupValues[1]
			val arg = match.groupValues[2]
			if (name == "date") {
				val pattern = arg.ifEmpty { "yyyy.MM.dd" }
				try {
					now.format(DateTimeFormatter.ofPattern(pattern))
				} catch (e: IllegalArgumentException) {
					throw GradleException("Invalid date pattern '$pattern' in version format '$template': ${e.message}", e)
				}
			} else {
				if (arg.isNotEmpty()) {
					throw GradleException("Version format token '{$name}' does not accept a pattern argument in '$template'.")
				}
				val supplier = values[name]
					?: throw GradleException(
						"Unknown version format token '{$name}' in '$template'. " +
							"Supported tokens: ${values.keys.plus("date").sorted().joinToString(", ") { "{$it}" }}."
					)
				cache.getOrPut(name) { supplier() }
			}
		}
		if (rendered.contains('{') || rendered.contains('}')) {
			throw GradleException("Unmatched or malformed brace in version format '$template' (rendered '$rendered').")
		}
		return rendered
	}

	fun sanitizeSegment(raw: String): String =
		raw.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.').ifEmpty { "unknown" }
}
