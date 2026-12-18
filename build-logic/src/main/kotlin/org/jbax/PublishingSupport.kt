package org.jbax

import aQute.bnd.gradle.*
import org.gradle.api.*
import org.gradle.api.artifacts.*
import org.gradle.api.artifacts.component.*
import org.gradle.api.artifacts.result.*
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
import org.w3c.dom.*
import java.io.*
import java.time.*
import java.util.*

/// Records published OSS release versions and commit changelogs under `reactor.publish.manifest.dir`.
abstract class RecordReleaseManifestTask : DefaultTask() {
	@get:Internal abstract val manifestDir: DirectoryProperty
	@get:Internal abstract val moduleDir: DirectoryProperty
	@get:Input abstract val moduleName: Property<String>
	@get:Input abstract val publishedArtifactId: Property<String>
	@get:Input abstract val currentVersion: Property<String>
	@get:Input @get:org.gradle.api.tasks.Optional abstract val targetJdk: Property<Int>
	@get:Input @get:org.gradle.api.tasks.Optional abstract val tagFormat: Property<String>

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
		if (lastManifestTimestamp.isNullOrBlank() || lastManifestTimestamp == "none") {
			val prevTag = previousMatchingReleaseTag(repo, module)
			return if (prevTag != null) repo.runOrNull("log", "$prevTag..${ReactorConfig.HEAD}", "--oneline", "--no-merges").orEmpty() else "Initial release."
		}
		val lastManifestFile = (baseDir / "manifest-$lastManifestTimestamp.toml").ifFile() ?: return "Previous manifest not found."
		val lastSha = readToml<Map<String, ModuleManifestEntry>>(lastManifestFile)[module]?.commit.trimmedOrNull() ?: return "Previous commit not found."
		return repo.runOrNull("log", "$lastSha..${ReactorConfig.HEAD}", "--oneline", "--no-merges").orEmpty()
	}

	private fun previousMatchingReleaseTag(repo: GitRepo, module: String): String? {
		val jdk = targetJdk.orNull ?: return null
		val (prefix, suffix) = GitRepo.tagAffixes(module, jdk, tagFormat.orNull)
		val pattern = "$prefix*$suffix"
		val exactAtHead = repo.exactTagsAtHead(pattern).toSet()
		return repo.runOrNull("tag", "--merged", ReactorConfig.HEAD, "--sort=-creatordate", "--list", pattern)
			?.nonBlankLines()
			?.firstOrNull { it !in exactAtHead }
	}
}

internal fun isRemotePublishTask(task: Task): Boolean = task is PublishToMavenRepository || task.name == "publish"

/// Wires POM metadata, remote publish gates, in-memory PGP signing, repositories, test jars, and manifest recording.
private fun Project.publishingExtension(): PublishingExtension = extensions.getByType(PublishingExtension::class.java)

private data class PublishGateSnapshot(
	val moduleName: String,
	val moduleDir: File,
	val buildRootDir: File,
	val viewKind: ReactorViewKind,
	val viewValue: String,
	val versionQualifier: String,
	val binaryDeps: String?,
	val requireReleaseTagView: Boolean,
	val requireTag: Boolean,
	val allowPrerelease: Boolean,
	val targetJdk: Int,
	val configuredTagFormat: String?,
	val secretsSpec: SecretsSpec
) : Serializable {
	fun loadSecrets(logger: Logger): ReactorSecrets = secretsSpec.load(buildRootDir, logger)

	fun verify(allowQualifiedVersion: Boolean, currentVersion: String) {
		binaryDeps?.let { fail("Refusing to release '$moduleName' while ${ReactorConfig.KEY_DEPS_BINARY}='$it' is active. Clear ${ReactorConfig.KEY_DEPS_BINARY} to release against source.") }
		if (viewKind == ReactorViewKind.SHARED || viewKind == ReactorViewKind.WORKTREE) {
			fail("Refusing to release '$moduleName' from ${viewKind.id} view (${ReactorConfig.KEY_VIEW}=$viewValue, qualifier=$versionQualifier). Only the reactor or a release-tag view may publish remotely.")
		}
		if (requireReleaseTagView && viewKind != ReactorViewKind.RELEASE_TAG) {
			fail("Refusing to release '$moduleName' from ${viewKind.id}: ${ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW}=true requires publishing from a detached viewFromTag (release-tag) view.")
		}
		val repo = GitRepo(moduleDir)
		if (!repo.isClean()) fail("Refusing to release '$moduleName': the working tree is not clean.")
		if (requireTag) {
			val info = repo.releaseInfo(moduleName, targetJdk, configuredTagFormat)
			if (info.tagProblem != null) fail("Refusing to release '$moduleName': ${info.tagProblem}")
			if (info.exactTag == null) fail("Refusing to release '$moduleName': HEAD is not on an exact tag. Tag the commit first.")
		}
		if (currentVersion.contains('-') && !allowQualifiedVersion && !allowPrerelease) {
			fail("Refusing to publish '$moduleName': version '$currentVersion' has a qualifier.")
		}
	}

	fun runGates(allowQualifiedVersionProp: Property<Boolean>, currentVersionProp: Property<String>, afterPublishGates: List<() -> Unit>) {
		verify(allowQualifiedVersionProp.get(), currentVersionProp.get())
		afterPublishGates.forEach { it.invoke() }
	}

	fun allowsManifestRecording(): Boolean {
		if (viewKind != ReactorViewKind.REACTOR) return false
		if (!requireTag) return true
		val repo = GitRepo(moduleDir)
		return repo.isClean() && repo.releaseInfo(moduleName, targetJdk, configuredTagFormat).let { it.tagProblem == null && it.exactTag != null }
	}
}

private fun configureSharedViewPublishGuard(task: Task, viewKind: ReactorViewKind, moduleName: String, reactorView: String) {
	task.doFirst {
		if (viewKind == ReactorViewKind.SHARED) fail("Refusing to publish '$moduleName': shared view (${ReactorConfig.KEY_VIEW}=$reactorView) is read-only. Use a worktree clone for local development or a release-tag view/reactor for a release.")
	}
}

private fun configureRemotePublishAction(
	task: Task,
	gate: PublishGateSnapshot,
	allowQualifiedVersionProp: Property<Boolean>,
	currentVersionProp: Property<String>,
	afterPublishGates: List<() -> Unit>,
	credentialPrefixes: Map<String, String>
) {
	task.doFirst {
		gate.runGates(allowQualifiedVersionProp, currentVersionProp, afterPublishGates)
		if (this is PublishToMavenRepository) {
			val prefix = credentialPrefixes[repository.name] ?: return@doFirst
			val secrets = gate.loadSecrets(logger)
			val username = secrets.required("$prefix.username")
			val password = secrets.required("$prefix.password")
			if (username.isBlank() || password.isBlank()) fail("Refusing to publish '${gate.moduleName}' to the ${repository.name} repository: $prefix.username/password are not set in the configured secrets file.")
			repository.credentials.username = username
			repository.credentials.password = password
		}
	}
}

private fun configureInMemorySigningTask(
	task: Sign,
	remoteSignActive: Property<Boolean>,
	gate: PublishGateSnapshot,
	allowQualifiedVersionProp: Property<Boolean>,
	currentVersionProp: Property<String>,
	afterPublishGates: List<() -> Unit>
) {
	task.onlyIf { remoteSignActive.get() }
	task.doFirst {
		gate.runGates(allowQualifiedVersionProp, currentVersionProp, afterPublishGates)
		val secrets = gate.loadSecrets(logger)
		val signingKey = secrets.required("signing.key")
		val signingPassword = secrets.value("signing.password")
		if (signingKey.isBlank()) fail("Refusing to publish '${gate.moduleName}': signing.key is not set in the configured secrets file.")
		val signTask = this as Sign
		signTask.signatory = try {
			createInMemoryPgpSignatory(signingKey, signingPassword).also { it.sign(ByteArrayInputStream(ByteArray(0))) }
		} catch (e: Exception) {
			val sanitized = (e.message ?: e.javaClass.simpleName).replace(signingKey, "<redacted>").let { if (signingPassword.isNotBlank()) it.replace(signingPassword, "<redacted>") else it }
			fail("Refusing to publish '${gate.moduleName}': invalid PGP signing key or passphrase ($sanitized).")
		}
	}
}

private fun configureOptionalPomXml(pom: MavenPom, optionalCoordsProp: ListProperty<String>) {
	pom.withXml {
		val coords = optionalCoordsProp.get().mapNotNull { encoded ->
			val parts = encoded.split('\u0000')
			if (parts.size == 3) Triple(parts[0], parts[1], parts[2]) else null
		}
		if (coords.isNotEmpty()) injectOptionalPomDependencies(asElement(), coords)
	}
}

private fun configureBackportPomXml(pom: MavenPom, currentGroupProp: Property<String>, artifactSuffix: String) {
	pom.withXml { rewriteBackportDependencies(asElement(), currentGroupProp.get(), artifactSuffix) }
}

private fun configureRecordManifestOnlyIf(task: RecordReleaseManifestTask, isOssProp: Property<Boolean>, gate: PublishGateSnapshot) {
	task.onlyIf { isOssProp.get() && gate.allowsManifestRecording() }
}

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
	val rootReactorConfig = rootProject.getReactorConfig()
	val gateSnapshot = PublishGateSnapshot(
		moduleName = moduleName,
		moduleDir = moduleDir,
		buildRootDir = rootDir,
		viewKind = viewKind,
		viewValue = reactorView,
		versionQualifier = config.versionQualifier,
		binaryDeps = config.binaryDeps,
		requireReleaseTagView = config.boolean(ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW),
		requireTag = requireTag,
		allowPrerelease = config.boolean(ReactorConfig.KEY_PUBLISH_ALLOW_PRERELEASE),
		targetJdk = targetJdk,
		configuredTagFormat = configuredTagFormat,
		secretsSpec = SecretsSpec.from(rootReactorConfig)
	)

	val moduleExt = reactorModuleExtension()
	val currentVersionProp = objects.property(String::class.java)
	val currentGroupProp = objects.property(String::class.java)
	val isOssProp = moduleExt.isOss
	val allowQualifiedVersionProp = moduleExt.allowQualifiedVersion
	val disableSigningProp = moduleExt.disableSigning
	val afterPublishGates = mutableListOf<() -> Unit>()
	extensions.extraProperties["reactor.publish.afterGates"] = afterPublishGates
	val publishInternalLocal = config.boolean(ReactorConfig.KEY_PUBLISH_INTERNAL_LOCAL, true)
	val publishTestFixtures = config.boolean(ReactorConfig.KEY_PUBLISH_TEST_FIXTURES, false)
	val publishPomOptional = config.boolean(ReactorConfig.KEY_PUBLISH_POM_OPTIONAL, false)
	val osgiEnabled = config.boolean(ReactorConfig.KEY_OSGI_ENABLED, false)
	val optionalCoordsProp = objects.listProperty(String::class.java).convention(emptyList())
	val compileRootComponent = if (componentName == "java" && publishPomOptional) {
		configurations.named("compileClasspath").flatMap { it.incoming.resolutionResult.rootComponent }
	} else null

	gradle.projectsEvaluated {
		val resolvedVersion = version.toString()
		val resolvedGroup = group.toString()
		currentVersionProp.set(resolvedVersion); currentVersionProp.finalizeValue()
		currentGroupProp.set(resolvedGroup); currentGroupProp.finalizeValue()
		if (compileRootComponent != null) {
			val declared = collectDeclaredOptionalPomDependencies(resolvedGroup, resolvedVersion)
			when {
				declared.isEmpty() -> { optionalCoordsProp.set(emptyList()); optionalCoordsProp.finalizeValue() }
				declared.all { it.third != null } -> {
					optionalCoordsProp.set(declared.map { (g, a, v) -> "$g\u0000$a\u0000$v" })
					optionalCoordsProp.finalizeValue()
				}
				else -> {
					optionalCoordsProp.set(compileRootComponent.map { root ->
						val resolvedVersions = resolveComponentVersions(root)
						declared.mapNotNull { (g, a, v) ->
							val ver = v ?: resolvedVersions[g to a] ?: return@mapNotNull null
							"$g\u0000$a\u0000$ver"
						}
					})
					optionalCoordsProp.finalizeValueOnRead()
				}
			}
		}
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

	tasks.matching { it.name == "publish" || it.name == "publishToMavenLocal" || it.name.startsWith("publishMavenPublication") }.configureEach {
		configureSharedViewPublishGuard(this, viewKind, moduleName, reactorView)
	}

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

	val credentialPrefixes = linkedMapOf<String, String>()
	val remotePublishTasks = tasks.matching(::isRemotePublishTask)
	remotePublishTasks.configureEach {
		configureRemotePublishAction(this, gateSnapshot, allowQualifiedVersionProp, currentVersionProp, afterPublishGates, credentialPrefixes)
	}

	afterEvaluate {
		forEachExistingGateTask(publishGateTasks) { gateName -> remotePublishTasks.configureEach { dependsOn(gateName) } }
		if (componentName == "java") {
			configureBundledLicenseAndTestJar()
			if (osgiEnabled && isModuleOss()) configureOsgiBundle(config)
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
		if (componentName == "java" && publishPomOptional) configureOptionalPomXml(pom, optionalCoordsProp)
		if (artifactSuffix.isNotEmpty()) configureBackportPomXml(pom, currentGroupProp, artifactSuffix)
	}

	signingExt.sign(publishing.publications.getByName("maven"))
	tasks.withType(Sign::class.java).configureEach {
		configureInMemorySigningTask(this, remoteSignActive, gateSnapshot, allowQualifiedVersionProp, currentVersionProp, afterPublishGates)
	}

	fun registerRemoteRepo(repoName: String, repoUrl: String, allowInsecureKey: String, credentialPrefix: String) {
		publishing.repositories.maven {
			name = repoName
			url = uri(repoUrl)
			isAllowInsecureProtocol = config.boolean(allowInsecureKey)
			credentials { username = ""; password = "" }
		}
		credentialPrefixes[repoName] = credentialPrefix
	}

	if (backportBuild) {
		tasks.withType(GenerateModuleMetadata::class.java).configureEach { enabled = false }
		config["reactor.publish.backport.url"]?.let { registerRemoteRepo("backport", it, "reactor.publish.backport.allow-insecure", "reactor.publish.backport") }
	} else if (centralUrl != null) {
		registerRemoteRepo("central", centralUrl, "reactor.publish.central.allow-insecure", "central.portal")
	}

	if (recordManifest) {
		tasks.register("recordReleaseToManifest", RecordReleaseManifestTask::class.java) {
			group = "publishing"
			manifestDir.set(rootProject.layout.projectDirectory.dir(config.manifestDir))
			this.moduleDir.set(moduleDir)
			this.moduleName.set(moduleName)
			this.publishedArtifactId.set(publishedArtifactId)
			this.currentVersion.set(currentVersionProp)
			this.targetJdk.set(targetJdk)
			configuredTagFormat?.let { this.tagFormat.set(it) }
			configureRecordManifestOnlyIf(this, isOssProp, gateSnapshot)
		}
		tasks.named("publish") { finalizedBy("recordReleaseToManifest") }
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
	val bndFile = layout.projectDirectory.file("bnd.bnd")
	tasks.named("jar", Jar::class.java).configure {
		val bundleExt = extensions.findByType(BundleTaskExtension::class.java)
			?: extensions.create(BundleTaskExtension.NAME, BundleTaskExtension::class.java, this).also { ext ->
				if (bndFile.asFile.isFile) ext.bndfile.convention(bndFile)
				doLast("buildBundle", ext.buildAction())
			}
		bundleExt.bnd(bndProps)
	}
}

private fun Project.collectDeclaredOptionalPomDependencies(currentGroup: String, currentVersion: String): List<Triple<String, String, String?>> {
	val optionalDeps = listOf(ReactorConfig.CONFIG_OPTIONAL_IMPLEMENTATION, ReactorConfig.CONFIG_OPTIONAL_API)
		.mapNotNull { configurations.findByName(it) }
		.flatMap { it.dependencies }
	if (optionalDeps.isEmpty()) return emptyList()
	val seen = linkedSetOf<Pair<String, String>>()
	return buildList {
		optionalDeps.forEach { dep ->
			val groupId = when (dep) {
				is ProjectDependency -> dep.group.trimmedOrNull() ?: currentGroup
				else -> dep.group.trimmedOrNull()
			} ?: return@forEach
			val artifactId = dep.name
			if (!seen.add(groupId to artifactId)) return@forEach
			val declaredVersion = when (dep) {
				is ProjectDependency -> dep.version.trimmedOrNull() ?: currentVersion
				else -> dep.version.trimmedOrNull()
			}
			add(Triple(groupId, artifactId, declaredVersion))
		}
	}
}

private fun resolveComponentVersions(root: ResolvedComponentResult): Map<Pair<String, String>, String> {
	val versions = linkedMapOf<Pair<String, String>, String>()
	val visited = hashSetOf<ComponentIdentifier>()
	val stack = ArrayDeque<ResolvedComponentResult>()
	stack.add(root)
	while (stack.isNotEmpty()) {
		val component = stack.removeFirst()
		if (!visited.add(component.id)) continue
		(component.id as? ModuleComponentIdentifier)?.let { id -> versions[id.group to id.module] = id.version }
		component.dependencies.forEach { dep ->
			if (dep is ResolvedDependencyResult) stack.add(dep.selected)
		}
	}
	return versions
}

private fun Element.directChildElements(tagName: String): List<Element> = buildList {
	val list = childNodes
	for (i in 0 until list.length) {
		val node = list.item(i)
		if (node is Element && (node.localName == tagName || node.tagName == tagName)) add(node)
	}
}

private fun Element.firstChildElement(tagName: String): Element? = directChildElements(tagName).firstOrNull()

private fun Element.appendTextElement(tagName: String, text: String? = null): Element {
	val doc = ownerDocument
	val child = if (namespaceURI != null) doc.createElementNS(namespaceURI, tagName) else doc.createElement(tagName)
	if (text != null) child.textContent = text
	appendChild(child)
	return child
}

internal fun injectOptionalPomDependencies(root: Element, optionalCoords: List<Triple<String, String, String>>) {
	val depsElem = root.firstChildElement("dependencies") ?: root.appendTextElement("dependencies")
	optionalCoords.forEach { (groupId, artifactId, version) ->
		val existing = depsElem.directChildElements("dependency").firstOrNull { dep ->
			dep.firstChildElement("groupId")?.textContent?.trim() == groupId &&
				dep.firstChildElement("artifactId")?.textContent?.trim() == artifactId
		}
		if (existing != null) {
			if (existing.firstChildElement("optional") == null) existing.appendTextElement("optional", "true")
		} else {
			depsElem.appendTextElement("dependency").apply {
				appendTextElement("groupId", groupId)
				appendTextElement("artifactId", artifactId)
				appendTextElement("version", version)
				appendTextElement("scope", "compile")
				appendTextElement("optional", "true")
			}
		}
	}
}

internal fun rewriteBackportDependencies(root: Element, currentGroup: String, artifactSuffix: String) {
	fun rewriteList(dependenciesElem: Element?) {
		dependenciesElem?.directChildElements("dependency")?.forEach { dependency ->
			val group = dependency.firstChildElement("groupId")?.textContent?.trim()
			val artifact = dependency.firstChildElement("artifactId")
			val artifactText = artifact?.textContent?.trim()
			if (group == currentGroup && artifact != null && artifactText != null && !artifactText.endsWith(artifactSuffix)) {
				artifact.textContent = "$artifactText$artifactSuffix"
			}
		}
	}
	rewriteList(root.firstChildElement("dependencies"))
	root.directChildElements("dependencyManagement").forEach { dm ->
		rewriteList(dm.firstChildElement("dependencies"))
	}
}

private val LICENSE_CANDIDATE_NAMES = listOf(
	"LICENSE", "LICENSE.txt", "LICENSE.TXT", "LICENSE.md", "LICENSE.MD",
	"LICENSE-APACHE", "LICENSE-APACHE.txt", "LICENSE-MIT", "LICENSE-MIT.txt", "LICENSE-BSD", "LICENSE-2.0.txt",
	"COPYRIGHT", "COPYRIGHT.txt", "COPYRIGHT.TXT", "COPYRIGHT.md",
	"NOTICE", "NOTICE.txt", "NOTICE.TXT", "NOTICE.md", "NOTICE.MD",
	"license", "license.txt", "license.md", "copyright", "copyright.txt", "notice", "notice.txt"
)

private fun findLicenseFiles(dirs: List<File>): List<File> {
	val seen = linkedSetOf<String>()
	val found = mutableListOf<File>()
	dirs.map { it.canonicalFile }.distinct().forEach { dir ->
		if (!dir.isDirectory) return@forEach
		LICENSE_CANDIDATE_NAMES.forEach { name ->
			val file = (dir / name).ifFile() ?: return@forEach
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
	val moduleExt = reactorModuleExtension()
	val extraName = moduleExt.bundledLicenseName.orNull.trimmedOrNull()
	val extraUrl = moduleExt.bundledLicenseUrl.orNull.trimmedOrNull()
	if (extraName != null && extraUrl != null) {
		publishingExtension().publications.named("maven", MavenPublication::class.java) {
			pom.licenses { license { name.set(extraName); url.set(extraUrl); moduleExt.bundledLicenseComments.orNull.trimmedOrNull()?.let { comments.set(it) } } }
		}
	}
	if (moduleExt.buildTestJar.get()) {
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
		markDefaultOss()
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
				if (activeSub.isModuleOss() && !activeSub.plugins.hasPlugin("org.jbax.bom-conventions")) {
					dependencies.constraints.add("api", dependencies.project(mapOf("path" to ":$modName")))
				}
			} else if (BuildScriptInspector.isPublishedOssLibrary(modDir)) {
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
		markDefaultOss()
		enforceModuleCustomTaskGuard()
		listOf("java-platform", "maven-publish", "signing", "org.jbax.versioning-conventions").forEach(pluginManager::apply)
		configureReactorPublishing(componentName = "javaPlatform")
		gradle.projectsEvaluated { autoPopulateBomConstraints() }
		registerReactorProfiles(isRoot = path == ":")
	}
}
