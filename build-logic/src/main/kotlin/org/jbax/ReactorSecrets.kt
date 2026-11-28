package org.jbax

import org.gradle.api.*
import org.gradle.api.logging.*
import java.io.*
import java.util.concurrent.*

/// External credentials loaded once from a properties file outside every Git worktree.
class ReactorSecrets private constructor(
	private val values: Map<String, String>,
	val file: File?,
	private val logger: Logger
) {
	private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

	fun value(key: String): String = values[key].orEmpty()

	fun optional(key: String): String = value(key)

	fun required(key: String): String {
		val keyValue = value(key)
		if (keyValue.isBlank() && warned.add(key)) {
			if (file == null) logger.warn("Required secret '{}' is unavailable: no reactor secrets file is configured.", key)
			else logger.warn("Required secret '{}' is missing from the configured secrets file: {}", key, file.absolutePath)
		}
		return keyValue
	}

	companion object {
		internal const val EXTRA_KEY = "org.jbax.reactorSecrets"

		internal fun load(project: Project): ReactorSecrets =
			load(project.rootDir, project.rootProject.getReactorConfig(), project.rootProject.logger)

		fun load(rootDir: File, config: ReactorConfig, logger: Logger): ReactorSecrets {
			val rawFile = config.value(ReactorConfig.KEY_SECRETS_FILE, "").trim()
			if (rawFile.isBlank()) return ReactorSecrets(emptyMap(), null, logger)

			val env = resolveEnv(config)
			var spec = expandPath(rawFile, env)
			if (spec.startsWith(PREFIX_ENV)) {
				val variable = spec.removePrefix(PREFIX_ENV).trim()
				if (variable.isEmpty()) throw GradleException("${ReactorConfig.KEY_SECRETS_FILE} uses $PREFIX_ENV but names no environment variable.")
				spec = System.getenv(variable)
					?: throw GradleException("${ReactorConfig.KEY_SECRETS_FILE} references environment variable '$variable', which is not set.")
				spec = expandPath(spec, env)
			}
			if (spec.isBlank()) throw GradleException("${ReactorConfig.KEY_SECRETS_FILE} resolved to an empty path.")

			val resolved = resolvePath(rootDir, spec).canonicalFile
			if (!resolved.isFile) throw GradleException("Configured secrets file does not exist or is not a file: ${resolved.absolutePath}")

			val allowInRepo = config.value(ReactorConfig.KEY_SECRETS_ALLOW_IN_REPO, config.value("allow.secrets.in.repo", "false")).toBoolean()
			if (!allowInRepo) assertOutsideGitRepository(resolved)

			return ReactorSecrets(readPropertiesFile(resolved), resolved, logger)
		}

		private const val PREFIX_ENV = "env:"
		private const val PREFIX_SYS = "sys:"

		private fun resolveEnv(config: ReactorConfig): String {
			val raw = config.value(ReactorConfig.KEY_SECRETS_ENV, config.value("env", ""))
			return when {
				raw.isBlank() -> ""
				raw.startsWith(PREFIX_SYS) -> System.getProperty(raw.removePrefix(PREFIX_SYS), "")
				raw.startsWith(PREFIX_ENV) -> System.getenv(raw.removePrefix(PREFIX_ENV)) ?: ""
				else -> raw
			}
		}

		private fun expandPath(spec: String, env: String): String {
			var result = expandHomePath(spec.replace("#{env}", env))
			Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}").findAll(result).forEach { match ->
				result = result.replace(match.value, System.getenv(match.groupValues[1]) ?: "")
			}
			return result
		}

		private fun assertOutsideGitRepository(file: File) {
			var dir: File? = file.parentFile
			while (dir != null) {
				if (GitRepo(dir).isGitRepo()) {
					throw GradleException(
						"Secrets file '${file.absolutePath}' is inside a Git worktree ('${dir.absolutePath}'). " +
							"Move it outside the repository or set reactor.secrets.allow.in.repo=true deliberately."
					)
				}
				dir = dir.parentFile
			}
		}
	}
}

/// One secrets file per build, loaded once at the root project and shared by every module/plugin.
fun Project.getReactorSecrets(): ReactorSecrets {
	val root = rootProject
	return synchronized(root) {
		val extra = root.extensions.extraProperties
		if (extra.has(ReactorSecrets.EXTRA_KEY)) {
			extra.get(ReactorSecrets.EXTRA_KEY) as ReactorSecrets
		} else {
			ReactorSecrets.load(this).also { extra.set(ReactorSecrets.EXTRA_KEY, it) }
		}
	}
}
