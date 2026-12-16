package org.jbax

import org.gradle.api.*
import org.gradle.api.logging.*
import java.io.*
import java.util.concurrent.*

/// Serializable snapshot of secrets configuration keys resolved from [ReactorConfig] for configuration-cache-safe loading.
internal data class SecretsSpec(val file: String?, val env: String?, val allowInRepo: Boolean) : Serializable {
	fun load(rootDir: File, logger: Logger): ReactorSecrets = ReactorSecrets.load(rootDir, file, env, allowInRepo, logger)

	companion object {
		fun from(config: ReactorConfig): SecretsSpec = SecretsSpec(
			file = config[ReactorConfig.KEY_SECRETS_FILE],
			env = config[ReactorConfig.KEY_SECRETS_ENV] ?: config["env"],
			allowInRepo = config.strictBoolean(ReactorConfig.KEY_SECRETS_ALLOW_IN_REPO)
				?: parseOptionalBoolean(config.rawValue("allow.secrets.in.repo"), "allow.secrets.in.repo")
		)
	}
}

/// External credentials loaded once from a properties file outside every Git worktree.
class ReactorSecrets private constructor(private val values: Map<String, String>, val file: File?, private val logger: Logger) {
	private val warned: MutableSet<String> = ConcurrentHashMap.newKeySet()

	fun value(key: String): String = values[key].orEmpty()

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
		private const val PREFIX_ENV = "env:"
		private const val PREFIX_SYS = "sys:"
		private val ENV_VAR_REGEX = Regex("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}")

		internal fun load(project: Project): ReactorSecrets = load(project.rootDir, project.rootProject.getReactorConfig(), project.rootProject.logger)

		fun load(rootDir: File, config: ReactorConfig, logger: Logger): ReactorSecrets = SecretsSpec.from(config).load(rootDir, logger)

		internal fun load(rootDir: File, rawFile: String?, rawEnv: String?, allowInRepo: Boolean, logger: Logger): ReactorSecrets {
			if (rawFile == null) return ReactorSecrets(emptyMap(), null, logger)
			val env = resolveEnv(rawEnv)
			var spec = expandPath(rawFile, env)
			if (spec.startsWith(PREFIX_ENV)) {
				val variable = spec.removePrefix(PREFIX_ENV).trim()
				if (variable.isEmpty()) fail("${ReactorConfig.KEY_SECRETS_FILE} uses $PREFIX_ENV but names no environment variable.")
				spec = expandPath(System.getenv(variable) ?: fail("${ReactorConfig.KEY_SECRETS_FILE} references environment variable '$variable', which is not set."), env)
			}
			if (spec.isBlank()) fail("${ReactorConfig.KEY_SECRETS_FILE} resolved to an empty path.")
			val resolved = resolvePath(rootDir, spec).canonicalFile
			if (!resolved.isFile) fail("Configured secrets file does not exist or is not a file: ${resolved.absolutePath}")

			if (!allowInRepo) {
				GitRepo.findEnclosingRepo(resolved)?.let { repo ->
					fail("Secrets file '${resolved.absolutePath}' is inside a Git worktree ('${repo.absolutePath}'). Move it outside the repository or set ${ReactorConfig.KEY_SECRETS_ALLOW_IN_REPO}=true deliberately.")
				}
			}
			return ReactorSecrets(readPropertiesFile(resolved), resolved, logger)
		}

		private fun resolveEnv(raw: String?): String {
			if (raw == null) return ""
			return when {
				raw.startsWith(PREFIX_SYS) -> System.getProperty(raw.removePrefix(PREFIX_SYS), "")
				raw.startsWith(PREFIX_ENV) -> System.getenv(raw.removePrefix(PREFIX_ENV)) ?: ""
				else -> raw
			}
		}

		private fun expandPath(spec: String, env: String): String =
			ENV_VAR_REGEX.replace(expandHomePath(spec.replace("#{env}", env))) { System.getenv(it.groupValues[1]) ?: "" }
	}
}

/// One secrets file per build, loaded once at the root project and shared by every module/plugin.
fun Project.getReactorSecrets(): ReactorSecrets = rootProject.getOrPutExtra(ReactorSecrets.EXTRA_KEY) { ReactorSecrets.load(this) }
