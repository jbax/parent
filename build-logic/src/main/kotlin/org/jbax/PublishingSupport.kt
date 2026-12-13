package org.jbax

import aQute.bnd.gradle.*
import groovy.util.*
import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.artifacts.component.*
import org.gradle.api.artifacts.repositories.*
import org.gradle.api.component.*
import org.gradle.api.file.*
import org.gradle.api.logging.*
import org.gradle.api.provider.*
import org.gradle.api.publish.*
import org.gradle.api.publish.maven.*
import org.gradle.api.publish.maven.tasks.*
import org.gradle.api.publish.tasks.*
import org.gradle.api.tasks.*
import org.gradle.jvm.tasks.*
import org.gradle.plugins.signing.*
import java.io.*
import java.time.*
import java.util.*
import java.util.concurrent.*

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

		fun load(rootDir: File, config: ReactorConfig, logger: Logger): ReactorSecrets {
			val rawFile = config[ReactorConfig.KEY_SECRETS_FILE] ?: return ReactorSecrets(emptyMap(), null, logger)
			val env = resolveEnv(config)
			var spec = expandPath(rawFile, env)
			if (spec.startsWith(PREFIX_ENV)) {
				val variable = spec.removePrefix(PREFIX_ENV).trim()
				if (variable.isEmpty()) fail("${ReactorConfig.KEY_SECRETS_FILE} uses $PREFIX_ENV but names no environment variable.")
				spec = expandPath(System.getenv(variable) ?: fail("${ReactorConfig.KEY_SECRETS_FILE} references environment variable '$variable', which is not set."), env)
			}
			if (spec.isBlank()) fail("${ReactorConfig.KEY_SECRETS_FILE} resolved to an empty path.")
			val resolved = resolvePath(rootDir, spec).canonicalFile
			if (!resolved.isFile) fail("Configured secrets file does not exist or is not a file: ${resolved.absolutePath}")

			val allowInRepo = config.strictBoolean(ReactorConfig.KEY_SECRETS_ALLOW_IN_REPO) ?: parseOptionalBoolean(config.rawValue("allow.secrets.in.repo"), "allow.secrets.in.repo")
			if (!allowInRepo) {
				GitRepo.findEnclosingRepo(resolved)?.let { repo ->
					fail("Secrets file '${resolved.absolutePath}' is inside a Git worktree ('${repo.absolutePath}'). Move it outside the repository or set ${ReactorConfig.KEY_SECRETS_ALLOW_IN_REPO}=true deliberately.")
				}
			}
			return ReactorSecrets(readPropertiesFile(resolved), resolved, logger)
		}

		private fun resolveEnv(config: ReactorConfig): String {
			val raw = config[ReactorConfig.KEY_SECRETS_ENV] ?: config["env"] ?: return ""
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

/// Records published OSS release versions and commit changelogs under `reactor.publish.manifest.dir`.
abstract class RecordReleaseManifestTask : DefaultTask() {
	@get:Internal abstract val manifestDir: DirectoryProperty
	@get:Internal abstract val moduleDir: DirectoryProperty
	@get:Input abstract val moduleName: Property<String>
	@get:Input abstract val publishedArtifactId: Property<String>
	@get:Input abstract val currentVersion: Property<String>

	@TaskAction
	fun recordRelease() {
		val baseDir = manifestDir.file
		val versionsDir = (baseDir / "versions").ensureDir()
		val changelogDir = (baseDir / "changelogs").ensureDir()
		val artifactId = publishedArtifactId.get()
		val versionValue = currentVersion.get()
		val propsFile = versionsDir / "$artifactId.properties"
		val latestManifest = baseDir.childFiles.filter { it.name.startsWith("manifest-") && it.name.endsWith(".toml") }.maxByOrNull { it.lastModified() }?.name?.removePrefix("manifest-")?.removeSuffix(".toml") ?: "none"
		val existingLines = if (propsFile.exists()) propsFile.readUtf8Lines() else emptyList()
		val lastManifestTimestamp = existingLines.lastOrNull()?.split("=")?.getOrNull(1)
		val newEntry = "$versionValue=$latestManifest"
		val changelogText = resolveChangelog(baseDir, lastManifestTimestamp, moduleName.get(), GitRepo(moduleDir.file))

		(changelogDir / "$artifactId-$versionValue.txt").writeUtf8("Release: $versionValue\nDate: ${LocalDateTime.now()}\nBase Manifest: $lastManifestTimestamp\n-------------------------------------------\n$changelogText")
		if (existingLines.none { it.trim() == newEntry }) {
			propsFile.appendText("$newEntry\n")
			println("[RECORD] Release recorded and changelog generated for: $newEntry")
		} else println("[INFO] Release $versionValue already indexed for manifest $latestManifest. Skipping.")
	}

	private fun resolveChangelog(baseDir: File, lastManifestTimestamp: String?, module: String, repo: GitRepo): String {
		if (lastManifestTimestamp.isNullOrBlank() || lastManifestTimestamp == "none") return "Initial release."
		val lastManifestFile = (baseDir / "manifest-$lastManifestTimestamp.toml").ifFile() ?: return "Previous manifest not found."
		val lastSha = TomlDocument.read(lastManifestFile).get(module, "commit") ?: return "Previous commit not found."
		return repo.runOrNull("log", "$lastSha..${ReactorConfig.HEAD}", "--oneline", "--no-merges").orEmpty()
	}
}

internal fun isRemotePublishTask(task: Task): Boolean = task is PublishToMavenRepository || task.name == "publish"

/// Wires POM metadata, remote publish gates, in-memory PGP signing, repositories, test jars, and manifest recording.
private fun Project.publishingExtension(): PublishingExtension = extensions.getByType(PublishingExtension::class.java)

internal fun Project.configureReactorPublishing(componentName: String = "java") {
	if (extraBoolean(ReactorConfig.EXTRA_PUBLISHING_CONFIGURED)) return
	extensions.extraProperties[ReactorConfig.EXTRA_PUBLISHING_CONFIGURED] = true
	val config = getReactorConfig()
	config.group?.let { project.group = it }

	val targetJdk = targetJdk()
	val artifactSuffix = artifactIdSuffix()
	val publishedArtifactId = publishedArtifactId()
	val requireTag = config.boolean(ReactorConfig.KEY_PUBLISH_REQUIRE_TAG, true)
	val recordManifest = config.boolean(ReactorConfig.KEY_PUBLISH_RECORD_MANIFEST)
	val configuredTagFormat = configuredReleaseTagFormat()
	val publishGateTasks = config.csvList(ReactorConfig.KEY_PUBLISH_TASKS)
	val backportBuild = isBackportBuild()

	if (ReactorConfig.TASK_RENDER_DOCS in publishGateTasks) registerRenderDocsTask()

	val reactorView = config.value(ReactorConfig.KEY_VIEW)
	val viewKind = reactorViewKind()
	val moduleName = name
	val moduleDir = projectDir
	val buildRootDir = rootDir
	val rootReactorConfig = rootProject.getReactorConfig()
	val rootLogger = rootProject.logger
	val moduleGitRepo = GitRepo(moduleDir)
	val loadSecrets = { ReactorSecrets.load(buildRootDir, rootReactorConfig, rootLogger) }

	val currentVersionProp = objects.property(String::class.java)
	val currentGroupProp = objects.property(String::class.java)
	val isOssProp = objects.property(Boolean::class.java)
	val allowQualifiedVersionProp = objects.property(Boolean::class.java).convention(false)
	val disableSigningProp = objects.property(Boolean::class.java).convention(false)
	val afterPublishGates = mutableListOf<() -> Unit>()
	extensions.extraProperties["reactor.publish.afterGates"] = afterPublishGates
	gradle.projectsEvaluated {
		currentVersionProp.set(version.toString())
		currentGroupProp.set(group.toString())
		isOssProp.set(extraBoolean("isOss"))
		allowQualifiedVersionProp.set(extraBoolean("reactor.publish.allowQualifiedVersion"))
		disableSigningProp.set(extraBoolean("reactor.publish.disableSigning"))
	}

	val centralUrl = config["reactor.publish.central.url"]
	val explicitSignSetting = config.strictBoolean(ReactorConfig.KEY_PUBLISH_SIGN)
	val remoteSignActive = objects.property(Boolean::class.java).convention(false)
	val signingExt = extensions.getByType(SigningExtension::class.java)
	signingExt.isRequired = false

	val projectPath = path
	gradle.taskGraph.whenReady {
		val hasRemotePublish = allTasks.any { isRemotePublishTask(it) && it.project.path == projectPath }
		val active = (explicitSignSetting ?: (!backportBuild && !disableSigningProp.get() && centralUrl != null)) && hasRemotePublish
		remoteSignActive.set(active)
		signingExt.isRequired = active
		if (hasRemotePublish) validateAndWireGateTasks("Remote publish on '$projectPath'", ReactorConfig.KEY_PUBLISH_TASKS, publishGateTasks)
	}

	fun verifyRemoteGates() {
		verifyRemotePublishGates(config, moduleName, viewKind, targetJdk, configuredTagFormat, allowQualifiedVersionProp.get(), currentVersionProp.get(), moduleGitRepo)
		afterPublishGates.forEach { it.invoke() }
	}

	tasks.matching { it.name == "publish" || it.name == "publishToMavenLocal" || it.name.startsWith("publishMavenPublication") }.configureEach {
		doFirst {
			if (viewKind == ReactorViewKind.SHARED) fail("Refusing to publish '$moduleName': shared view (${ReactorConfig.KEY_VIEW}=$reactorView) is read-only. Use a worktree clone for local development or a release-tag view/reactor for a release.")
		}
	}

	val publishInternalLocal = config.boolean(ReactorConfig.KEY_PUBLISH_INTERNAL_LOCAL, true)
	val publishTestFixtures = config.boolean(ReactorConfig.KEY_PUBLISH_TEST_FIXTURES, false)
	val publishPomOptional = config.boolean(ReactorConfig.KEY_PUBLISH_POM_OPTIONAL, false)
	val osgiEnabled = config.boolean(ReactorConfig.KEY_OSGI_ENABLED, false)

	if (componentName == "java" && !publishTestFixtures) {
		plugins.withId("java-test-fixtures") {
			(components.findByName("java") as? AdhocComponentWithVariants)?.let { javaComponent ->
				listOf("testFixturesApiElements", "testFixturesRuntimeElements").forEach { configName ->
					configurations.findByName(configName)?.let { cfg ->
						javaComponent.withVariantsFromConfiguration(cfg) { skip() }
					}
				}
			}
		}
	}

	tasks.withType(PublishToMavenRepository::class.java).configureEach {
		onlyIf { isOssProp.get() }
	}
	tasks.withType(PublishToMavenLocal::class.java).configureEach {
		onlyIf { isOssProp.get() || publishInternalLocal }
	}

	val remoteCredentialConfigurators = linkedMapOf<String, () -> Unit>()
	tasks.matching(::isRemotePublishTask).configureEach {
		doFirst {
			verifyRemoteGates()
			if (this is PublishToMavenRepository) remoteCredentialConfigurators[repository.name]?.invoke()
		}
	}

	afterEvaluate {
		forEachExistingGateTask(publishGateTasks) { gateName -> tasks.matching(::isRemotePublishTask).configureEach { dependsOn(gateName) } }
		if (componentName == "java") {
			configureBundledLicenseAndTestJar()
			if (osgiEnabled && extraBoolean("isOss")) configureOsgiBundle(config)
		}
	}

	val publishing = publishingExtension()
	publishing.publications.maybeCreate("maven", MavenPublication::class.java).apply {
		artifactId = publishedArtifactId
		from(components.getByName(componentName))
		if (componentName == "java") {
			versionMapping {
				usage("java-api") { fromResolutionOf("runtimeClasspath") }
				usage("java-runtime") { fromResolutionResult() }
			}
		}
		configureStandardPom(this@configureReactorPublishing, config, pom)
		if (componentName == "java" && publishPomOptional) {
			pom.withXml {
				val optionalCoords = collectOptionalPomDependencies(currentGroupProp.get(), currentVersionProp.get())
				if (optionalCoords.isNotEmpty()) injectOptionalPomDependencies(asNode(), optionalCoords)
			}
		}
		if (artifactSuffix.isNotEmpty()) pom.withXml { rewriteBackportDependencies(asNode(), currentGroupProp.get(), artifactSuffix) }
	}

	signingExt.sign(publishing.publications.getByName("maven"))
	configureInMemorySigning(signingExt, remoteSignActive, moduleName, loadSecrets, ::verifyRemoteGates)

	fun registerRemoteRepo(repoName: String, repoUrl: String, allowInsecureKey: String, credentialPrefix: String) {
		var creds: PasswordCredentials? = null
		publishing.repositories.maven {
			name = repoName
			url = uri(repoUrl)
			isAllowInsecureProtocol = config.boolean(allowInsecureKey)
			credentials { creds = this; username = ""; password = "" }
		}
		remoteCredentialConfigurators[repoName] = {
			val secrets = loadSecrets()
			val username = secrets.required("$credentialPrefix.username")
			val password = secrets.required("$credentialPrefix.password")
			if (username.isBlank() || password.isBlank()) fail("Refusing to publish '$moduleName' to the $repoName repository: $credentialPrefix.username/password are not set in the configured secrets file.")
			creds?.username = username
			creds?.password = password
		}
	}

	if (backportBuild) {
		tasks.withType(GenerateModuleMetadata::class.java).configureEach { enabled = false }
		config["reactor.publish.backport.url"]?.let { registerRemoteRepo("backport", it, "reactor.publish.backport.allow-insecure", "reactor.publish.backport") }
	} else if (centralUrl != null) {
		registerRemoteRepo("central", centralUrl, "reactor.publish.central.allow-insecure", "central.portal")
	}

	tasks.register("recordReleaseToManifest", RecordReleaseManifestTask::class.java) {
		group = "publishing"
		manifestDir.set(rootProject.layout.projectDirectory.dir(config.manifestDir))
		this.moduleDir.set(moduleDir)
		this.moduleName.set(moduleName)
		this.publishedArtifactId.set(publishedArtifactId)
		this.currentVersion.set(currentVersionProp)
		onlyIf {
			isOssProp.get() && recordManifest && viewKind == ReactorViewKind.REACTOR &&
				(!requireTag || (moduleGitRepo.isClean() && moduleGitRepo.releaseInfo(moduleName, targetJdk, configuredTagFormat).let { it.tagProblem == null && it.exactTag != null }))
		}
	}
	if (recordManifest) tasks.named("publish") { finalizedBy("recordReleaseToManifest") }
}

private fun verifyRemotePublishGates(config: ReactorConfig, moduleName: String, viewKind: ReactorViewKind, targetJdk: Int, configuredTagFormat: String?, allowQualifiedVersion: Boolean, currentVersion: String, moduleGitRepo: GitRepo) {
	config.binaryDeps?.let { fail("Refusing to release '$moduleName' while ${ReactorConfig.KEY_DEPS_BINARY}='$it' is active. Clear ${ReactorConfig.KEY_DEPS_BINARY} to release against source.") }
	if (viewKind == ReactorViewKind.SHARED || viewKind == ReactorViewKind.WORKTREE) {
		fail("Refusing to release '$moduleName' from ${viewKind.id} view (${ReactorConfig.KEY_VIEW}=${config.value(ReactorConfig.KEY_VIEW)}, qualifier=${config.versionQualifier}). Only the reactor or a release-tag view may publish remotely.")
	}
	if (config.boolean(ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW) && viewKind != ReactorViewKind.RELEASE_TAG) {
		fail("Refusing to release '$moduleName' from ${viewKind.id}: ${ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW}=true requires publishing from a detached viewFromTag (release-tag) view.")
	}
	if (!moduleGitRepo.isClean()) fail("Refusing to release '$moduleName': the working tree is not clean.")
	if (config.boolean(ReactorConfig.KEY_PUBLISH_REQUIRE_TAG, true)) {
		val info = moduleGitRepo.releaseInfo(moduleName, targetJdk, configuredTagFormat)
		if (info.tagProblem != null) fail("Refusing to release '$moduleName': ${info.tagProblem}")
		if (info.exactTag == null) fail("Refusing to release '$moduleName': HEAD is not on an exact tag. Tag the commit first.")
	}
	if (currentVersion.contains('-') && !allowQualifiedVersion && !config.boolean(ReactorConfig.KEY_PUBLISH_ALLOW_PRERELEASE)) {
		fail("Refusing to publish '$moduleName': version '$currentVersion' has a qualifier.")
	}
}

internal fun Project.isMonorepoModule(config: ReactorConfig): Boolean = when (val raw = config[ReactorConfig.KEY_SCM_MONOREPO]?.lowercase() ?: "auto") {
	"true" -> true
	"false" -> false
	"auto" -> !projectDir.gitDir.exists() && GitRepo.findEnclosingRepo(projectDir) != null
	else -> fail("Invalid ${ReactorConfig.KEY_SCM_MONOREPO} '$raw'; expected auto, true, or false.")
}

internal data class PomDeveloper(val id: String, val name: String, val email: String)

internal fun parseConfiguredDevelopers(config: ReactorConfig): List<PomDeveloper> {
	val multi = config[ReactorConfig.KEY_DEVELOPERS]
	if (multi != null) {
		return multi.split(';').mapNotNull { entry ->
			val trimmed = entry.trim()
			if (trimmed.isEmpty()) return@mapNotNull null
			val parts = trimmed.split(':', limit = 3).map { it.trim() }
			if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
				fail("Invalid ${ReactorConfig.KEY_DEVELOPERS} entry '$trimmed'; expected 'id:Name' or 'id:Name:email'.")
			}
			PomDeveloper(id = parts[0], name = parts[1], email = parts.getOrElse(2) { "" })
		}
	}
	val developerId = config.value(ReactorConfig.KEY_DEVELOPER_ID, config.value("reactor.vendor.id"))
	val developerName = config.value(ReactorConfig.KEY_DEVELOPER_NAME, config.value(ReactorConfig.KEY_VENDOR_NAME))
	val developerEmail = config.value("reactor.developer.email", config.value("reactor.vendor.email"))
	return listOf(PomDeveloper(developerId, developerName, developerEmail))
}

private fun configureStandardPom(project: Project, config: ReactorConfig, pom: MavenPom) {
	val monorepo = project.isMonorepoModule(config)
	val vendorUrl = config.value(ReactorConfig.KEY_VENDOR_URL, "https://example.com").trimEnd('/')
	val licenseName = config.value(ReactorConfig.KEY_LICENSE_NAME, "MIT")
	val licenseUrl = config.value(ReactorConfig.KEY_LICENSE_URL, "https://opensource.org/licenses/MIT")
	val descriptionPrefix = config.value(ReactorConfig.KEY_DESCRIPTION_PREFIX)
	val hasMultiDevelopers = config[ReactorConfig.KEY_DEVELOPERS] != null

	fun moduleScmSetting(baseKey: String, suffix: String, fallback: String): String {
		val base = config.value(baseKey).trimEnd('/')
		val defaultVal = when {
			base.isBlank() -> fallback
			monorepo -> if (suffix.isNotEmpty() && !base.endsWith(suffix)) "$base$suffix" else base
			else -> "$base/${project.name}$suffix"
		}
		return config.value("$baseKey.${project.name}", defaultVal)
	}

	val defaultProjectUrl = if (monorepo) vendorUrl else "$vendorUrl/${project.name}"
	val moduleScm = moduleScmSetting(ReactorConfig.KEY_SCM_URL, "", defaultProjectUrl)
	val scmFallbackGit = if (moduleScm.endsWith(".git")) "scm:git:$moduleScm" else "scm:git:$moduleScm.git"
	pom.name.set(project.name)
	pom.description.set(project.description ?: "$descriptionPrefix${project.name}")
	pom.url.set(config.value("${ReactorConfig.KEY_VENDOR_URL}.${project.name}", defaultProjectUrl))
	pom.licenses { license { name.set(licenseName); url.set(licenseUrl) } }
	pom.developers {
		parseConfiguredDevelopers(config).forEach { dev ->
			developer {
				id.set(dev.id)
				name.set(dev.name)
				if (dev.email.isNotEmpty() || !hasMultiDevelopers) email.set(dev.email)
			}
		}
	}
	pom.scm {
		url.set(moduleScm)
		connection.set(moduleScmSetting(ReactorConfig.KEY_SCM_CONNECTION, ".git", scmFallbackGit))
		developerConnection.set(moduleScmSetting(ReactorConfig.KEY_SCM_DEV_CONNECTION, ".git", scmFallbackGit))
	}
}

private fun Project.configureOsgiBundle(config: ReactorConfig) {
	pluginManager.apply("biz.aQute.bnd.builder")
	val exportContents = config[ReactorConfig.KEY_OSGI_EXPORT] ?: "!*.internal,!*.internal.*,*;-noimport:=true"
	val importPackage = config[ReactorConfig.KEY_OSGI_IMPORT] ?: "*"
	val bundleDescription = config[ReactorConfig.KEY_OSGI_DESCRIPTION]
		?: project.description
		?: "${config.value(ReactorConfig.KEY_DESCRIPTION_PREFIX)}${project.name}"
	val docUrl = config[ReactorConfig.KEY_SCM_URL] ?: config[ReactorConfig.KEY_VENDOR_URL]
	val bndProps = linkedMapOf(
		"-exportcontents" to exportContents,
		"Import-Package" to importPackage,
		"Bundle-Description" to bundleDescription,
		"Bundle-Name" to project.name,
		"Bundle-SymbolicName" to "${project.group}.${project.name}",
		"-reproducible" to "true",
		"-noextraheaders" to "true"
	).apply {
		if (!docUrl.isNullOrBlank()) put("Bundle-DocURL", docUrl)
	}
	tasks.named("jar", Jar::class.java).configure {
		extensions.getByType(BundleTaskExtension::class.java).bnd(bndProps)
	}
}

private fun Project.collectOptionalPomDependencies(currentGroup: String, currentVersion: String): List<Triple<String, String, String>> {
	val optionalDeps = listOf(ReactorConfig.CONFIG_OPTIONAL_IMPLEMENTATION, ReactorConfig.CONFIG_OPTIONAL_API)
		.mapNotNull { configurations.findByName(it) }
		.flatMap { it.dependencies }
	if (optionalDeps.isEmpty()) return emptyList()
	val resolvedVersions = linkedMapOf<Pair<String, String>, String>()
	configurations.findByName("compileClasspath")?.incoming?.resolutionResult?.allComponents?.forEach { component ->
		val id = component.id as? ModuleComponentIdentifier ?: return@forEach
		resolvedVersions[id.group to id.module] = id.version
	}
	val seen = linkedSetOf<Pair<String, String>>()
	return buildList {
		optionalDeps.forEach { dep ->
			val groupId = when (dep) {
				is ProjectDependency -> dep.group.trimmedOrNull() ?: currentGroup
				else -> dep.group.trimmedOrNull()
			} ?: return@forEach
			val artifactId = dep.name
			if (!seen.add(groupId to artifactId)) return@forEach
			val resolvedVersion = when (dep) {
				is ProjectDependency -> dep.version.trimmedOrNull() ?: currentVersion
				else -> dep.version.trimmedOrNull() ?: resolvedVersions[groupId to artifactId]
			} ?: return@forEach
			add(Triple(groupId, artifactId, resolvedVersion))
		}
	}
}

private fun injectOptionalPomDependencies(rootNode: Node, optionalCoords: List<Triple<String, String, String>>) {
	val depsNode = rootNode.childNodes("dependencies").firstOrNull() ?: rootNode.appendNode("dependencies")
	optionalCoords.forEach { (groupId, artifactId, version) ->
		val existing = depsNode.childNodes("dependency").firstOrNull { dep ->
			dep.childNodes("groupId").firstOrNull()?.text() == groupId &&
				dep.childNodes("artifactId").firstOrNull()?.text() == artifactId
		}
		if (existing != null) {
			if (existing.childNodes("optional").isEmpty()) existing.appendNode("optional", "true")
		} else {
			depsNode.appendNode("dependency").apply {
				appendNode("groupId", groupId)
				appendNode("artifactId", artifactId)
				appendNode("version", version)
				appendNode("scope", "compile")
				appendNode("optional", "true")
			}
		}
	}
}

private fun Node.childNodes(name: String): List<Node> = (get(name) as? NodeList)?.filterIsInstance<Node>().orEmpty()

private fun rewriteBackportDependencies(rootNode: Node, currentGroup: String, artifactSuffix: String) {
	fun rewriteList(dependenciesNode: Node?) {
		dependenciesNode?.childNodes("dependency")?.forEach { dependency ->
			val group = dependency.childNodes("groupId").firstOrNull()?.text()
			val artifact = dependency.childNodes("artifactId").firstOrNull()
			if (group == currentGroup && artifact != null && !artifact.text().endsWith(artifactSuffix)) artifact.setValue("${artifact.text()}$artifactSuffix")
		}
	}
	rewriteList(rootNode.childNodes("dependencies").firstOrNull())
	rootNode.childNodes("dependencyManagement").forEach { dm ->
		rewriteList(dm.childNodes("dependencies").firstOrNull())
	}
}

private fun Project.configureInMemorySigning(signingExt: SigningExtension, remoteSignActive: Property<Boolean>, moduleName: String, loadSecrets: () -> ReactorSecrets, verifyRemoteGates: () -> Unit) {
	tasks.withType(Sign::class.java).configureEach {
		onlyIf { remoteSignActive.get() }
		doFirst {
			verifyRemoteGates()
			val secrets = loadSecrets()
			val signingKey = secrets.required("signing.key")
			val signingPassword = secrets.value("signing.password")
			if (signingKey.isBlank()) fail("Refusing to publish '$moduleName': signing.key is not set in the configured secrets file.")
			signatory = try {
				signingExt.useInMemoryPgpKeys(signingKey, signingPassword)
				signingExt.signatory?.also { it.sign(ByteArrayInputStream(ByteArray(0))) }
			} catch (e: Exception) {
				val sanitized = (e.message ?: e.javaClass.simpleName).replace(signingKey, "<redacted>").let { if (signingPassword.isNotBlank()) it.replace(signingPassword, "<redacted>") else it }
				fail("Refusing to publish '$moduleName': invalid PGP signing key or passphrase ($sanitized).")
			} ?: fail("Refusing to publish '$moduleName': failed to initialize in-memory PGP signatory from signing.key.")
		}
	}
}

private val LICENSE_FILE_PREFIXES = listOf("LICENSE", "COPYRIGHT", "NOTICE")

private fun findLicenseFiles(dirs: List<File>): List<File> {
	val seen = linkedSetOf<String>()
	val found = mutableListOf<File>()
	dirs.map { it.canonicalFile }.distinct().forEach { dir ->
		if (!dir.isDirectory) return@forEach
		dir.childFiles.filter { file ->
			val upper = file.name.uppercase(Locale.ROOT)
			LICENSE_FILE_PREFIXES.any { prefix -> upper == prefix || upper.startsWith("$prefix.") || upper.startsWith("$prefix-") || upper.startsWith("${prefix}_") }
		}.forEach { file ->
			if (seen.add(file.name.lowercase(Locale.ROOT))) found += file
		}
	}
	return found
}

private fun Project.configureBundledLicenseAndTestJar() {
	val licenseFiles = findLicenseFiles(listOf(projectDir, reactorModulesRoot(), rootDir))
	if (licenseFiles.isNotEmpty()) {
		tasks.named("jar", Jar::class.java).configure {
			from(licenseFiles) { duplicatesStrategy = DuplicatesStrategy.EXCLUDE }
		}
	}
	val extraName = extraString("bundledLicenseName")
	val extraUrl = extraString("bundledLicenseUrl")
	if (extraName != null && extraUrl != null) {
		publishingExtension().publications.named("maven", MavenPublication::class.java) {
			pom.licenses { license { name.set(extraName); url.set(extraUrl); extraString("bundledLicenseComments")?.let { comments.set(it) } } }
		}
	}
	if (extraBoolean("buildTestJar")) {
		val sourceSets = extensions.getByType(SourceSetContainer::class.java)
		val testJar = tasks.register("testJar", Jar::class.java) {
			group = "build"
			description = "Assembles a JAR containing the test classes"
			archiveClassifier.set("tests")
			from(sourceSets.getByName("test").output)
		}
		configurations.maybeCreate("testArtifacts").apply { isCanBeResolved = false; isCanBeConsumed = true; outgoing.artifact(testJar) }
		tasks.named("assemble") { dependsOn(testJar) }
	}
}

/// Applies `java-library`, `maven-publish`, `signing`, and reactor publishing conventions.
/// When applied directly to a reactor submodule, marks `isOss = true` and applies full standard module conventions.
class PublishingConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		if (!extensions.extraProperties.has("isOss")) extensions.extraProperties["isOss"] = true
		val standaloneTopLevel = project != rootProject &&
			rootProject.plugins.hasPlugin("org.jbax.reactor-conventions") &&
			!extraBoolean(ReactorConfig.EXTRA_STANDARD_CONVENTIONS_APPLIED) &&
			!plugins.hasPlugin("org.jbax.java-conventions") &&
			!plugins.hasPlugin("org.jbax.versioning-conventions")
		if (standaloneTopLevel) {
			applyStandardModuleConventions(defaultIsOss = true)
		} else {
			listOf("java-library", "maven-publish", "signing").forEach(pluginManager::apply)
			configureReactorPublishing()
		}
	}
}

@Suppress("UNCHECKED_CAST")
private fun Project.bomExcludedModules(): Set<String> =
	(extraPropertyOrNull(ReactorConfig.EXTRA_BOM_EXCLUDES) as? Set<String>).orEmpty()

private fun Project.resolveSiblingBomVersion(modDir: File, bomGitRoot: File?, bomVersion: String): String {
	val modGitRoot = gitRepo(modDir).showTopLevel()
	val sharesGitRepo = bomGitRoot != null && modGitRoot != null && bomGitRoot.canonicalFile == modGitRoot.canonicalFile
	if (sharesGitRepo) return bomVersion
	if (modGitRoot != null && versionStrOrNull(ReactorConfig.CATALOG_RELEASE, "revision") != null) {
		return resolveModuleVersionFor(moduleName = modDir.name, moduleDir = modDir, isOss = true, log = false)
	}
	return bomVersion
}

private fun Project.autoPopulateBomConstraints() {
	val config = getReactorConfig()
	if (!config.boolean(ReactorConfig.KEY_BOM_AUTO_INCLUDE, true)) return
	val reactorModules = getReactorModules()
	val allModuleNames = reactorModules.map { it.name }.toSet()
	val excluded = bomExcludedModules().mapTo(linkedSetOf()) { token ->
		resolveSiblingModuleNameOrNull(token, allModuleNames, config.baseReactorName, callerName = name) ?: token
	} + name
	val activeSubprojects = rootProject.subprojects.associateBy { it.name }
	val existingNames = configurations.findByName("api")?.dependencyConstraints?.map { it.name }?.toSet().orEmpty()
	val artifactSuffix = artifactIdSuffix()
	val groupStr = group.toString()
	val bomVersion = version.toString()
	val bomGitRoot by lazy { gitRepo(projectDir).showTopLevel() }
	reactorModules
		.asSequence()
		.filter { it.name !in excluded }
		.forEach { modDir ->
			val modName = modDir.name
			if (modName in existingNames || "$modName$artifactSuffix" in existingNames) return@forEach
			val activeSub = activeSubprojects[modName]
			if (activeSub != null) {
				if (activeSub.extraBoolean("isOss") && !activeSub.plugins.hasPlugin("org.jbax.bom-conventions")) {
					dependencies.constraints.add("api", dependencies.project(mapOf("path" to ":$modName")))
				}
			} else if (isPublishedOssModuleDir(modDir)) {
				val modVersion = resolveSiblingBomVersion(modDir, bomGitRoot, bomVersion)
				if (groupStr.isNotBlank() && modVersion.isNotBlank() && modVersion != Project.DEFAULT_VERSION) {
					dependencies.constraints.add("api", "$groupStr:$modName$artifactSuffix:$modVersion")
				}
			}
		}
}

/// Applies `java-platform`, `maven-publish`, `signing`, versioning, and reactor BOM publishing conventions.
class BomConventionsPlugin : Plugin<Project> {
	override fun apply(project: Project) = with(project) {
		if (!extensions.extraProperties.has("isOss")) extensions.extraProperties["isOss"] = true
		listOf("java-platform", "maven-publish", "signing", "org.jbax.versioning-conventions").forEach(pluginManager::apply)
		configureReactorPublishing(componentName = "javaPlatform")
		gradle.projectsEvaluated { autoPopulateBomConstraints() }
		registerReactorProfiles(isRoot = path == ":")
	}
}
