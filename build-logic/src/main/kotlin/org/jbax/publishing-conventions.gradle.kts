package org.jbax

import groovy.util.*
import org.gradle.api.*
import org.gradle.api.artifacts.repositories.*
import org.gradle.api.publish.maven.tasks.*
import org.gradle.api.publish.tasks.*
import org.gradle.jvm.tasks.*
import org.gradle.plugins.signing.*
import org.jbax.plan.*
import java.io.*
import java.time.*

plugins {
	`java-library`
	`maven-publish`
	signing
}

val reactorConfig = getReactorConfig()
val reactorVendorUrl = reactorConfig.value("reactor.vendor.url", "https://example.com").trimEnd('/')
val reactorLicenseName = reactorConfig.value("reactor.license.name", "MIT")
val reactorLicenseUrl = reactorConfig.value("reactor.license.url", "https://opensource.org/licenses/MIT")
val reactorDeveloperId = reactorConfig.value("reactor.developer.id", reactorConfig.value("reactor.vendor.id", ""))
val reactorDeveloperName = reactorConfig.value("reactor.developer.name", reactorConfig.value("reactor.vendor.name", ""))
val reactorDeveloperEmail = reactorConfig.value("reactor.developer.email", reactorConfig.value("reactor.vendor.email", ""))
val reactorDescriptionPrefix = reactorConfig.value("reactor.description.prefix", "")
reactorConfig.value(ReactorConfig.KEY_GROUP, "").takeIf { it.isNotEmpty() }?.let { project.group = it }

val targetJdk = project.targetJdk()
val artifactSuffix = project.artifactIdSuffix()
val publishedArtifactId = project.publishedArtifactId()
val requireTag = reactorConfig.value("reactor.publish.require-tag", "true").toBoolean()
val requireReleaseTagView = reactorConfig.strictBoolean(ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW) ?: false
val configuredTagFormat = project.configuredReleaseTagFormat()
val publishGateTasks = parseCsvList(reactorConfig.rawValue(ReactorConfig.KEY_PUBLISH_TASKS).orEmpty())
val backportBuild = project.isBackportBuild()

if (ReactorConfig.TASK_RENDER_DOCS in publishGateTasks) {
	registerRenderDocsTask()
}

val reactorView = reactorConfig.value(ReactorConfig.KEY_VIEW, "")
val reactorVersionQualifier = reactorConfig.value(ReactorConfig.KEY_VERSION_QUALIFIER, "")
val reactorViewKind = project.reactorViewKind()
val moduleName = project.name
val moduleDir = project.projectDir
val buildRootDir = project.rootDir
val rootReactorConfig = project.rootProject.getReactorConfig()
val rootLogger = project.rootProject.logger
val moduleGitRepo = GitRepo(moduleDir)
val currentVersionProp = objects.property(String::class.java)
val currentGroupProp = objects.property(String::class.java)
val isOssProp = objects.property(Boolean::class.java)
val allowQualifiedVersionProp = objects.property(Boolean::class.java).convention(false)
val disableSigningProp = objects.property(Boolean::class.java).convention(false)
val afterPublishGates = mutableListOf<() -> Unit>()
extensions.extraProperties["reactor.publish.afterGates"] = afterPublishGates
gradle.projectsEvaluated {
	currentVersionProp.set(project.version.toString())
	currentGroupProp.set(project.group.toString())
	isOssProp.set(project.extraBoolean("isOss"))
	allowQualifiedVersionProp.set(project.extraBoolean("reactor.publish.allowQualifiedVersion"))
	disableSigningProp.set(project.extraBoolean("reactor.publish.disableSigning"))
}

val centralUrl = reactorConfig.value("reactor.publish.central.url", "").trim()
val explicitSignSetting = reactorConfig.rawValue("reactor.publish.sign")?.trim()?.takeIf { it.isNotEmpty() }
val remoteSignActive = objects.property(Boolean::class.java).convention(false)
val signingExt = signing
signingExt.isRequired = false
val projectPathForPublish = project.path
gradle.taskGraph.whenReady {
	val hasRemotePublish = allTasks.any { (it is PublishToMavenRepository || it.name == "publish") && it.project.path == projectPathForPublish }
	val signRequired = explicitSignSetting?.toBoolean() ?: (!backportBuild && !disableSigningProp.get() && centralUrl.isNotBlank())
	val active = signRequired && hasRemotePublish
	remoteSignActive.set(active)
	signingExt.isRequired = active
	if (hasRemotePublish) {
		validateAndWireGateTasks("Remote publish on '$projectPathForPublish'", ReactorConfig.KEY_PUBLISH_TASKS, publishGateTasks)
	}
}

val remoteCredentialConfigurators = linkedMapOf<String, () -> Unit>()

fun verifyRemotePublishGates() {
	val binaryDeps = reactorConfig.rawValue(ReactorConfig.KEY_DEPS_BINARY)?.trim().orEmpty()
	if (binaryDeps.isNotEmpty()) {
		throw GradleException(
			"Refusing to release '$moduleName' while ${ReactorConfig.KEY_DEPS_BINARY}='$binaryDeps' is active. Clear ${ReactorConfig.KEY_DEPS_BINARY} to release against source."
		)
	}
	if (reactorViewKind == ReactorViewKind.SHARED || reactorViewKind == ReactorViewKind.WORKTREE) {
		throw GradleException(
			"Refusing to release '$moduleName' from ${reactorViewKind.id} view " +
				"(${ReactorConfig.KEY_VIEW}=$reactorView, qualifier=$reactorVersionQualifier). " +
				"Only the reactor or a release-tag view may publish remotely."
		)
	}
	if (requireReleaseTagView && reactorViewKind != ReactorViewKind.RELEASE_TAG) {
		throw GradleException(
			"Refusing to release '$moduleName' from ${reactorViewKind.id}: " +
				"${ReactorConfig.KEY_PUBLISH_REQUIRE_RELEASE_TAG_VIEW}=true requires publishing from a detached viewFromTag (release-tag) view."
		)
	}
	if (!moduleGitRepo.isClean()) {
		throw GradleException("Refusing to release '$moduleName': the working tree is not clean.")
	}
	if (requireTag) {
		val info = moduleGitRepo.releaseInfo(moduleName, targetJdk, configuredTagFormat)
		if (info.tagProblem != null) throw GradleException("Refusing to release '$moduleName': ${info.tagProblem}")
		if (info.exactTag == null) throw GradleException("Refusing to release '$moduleName': HEAD is not on an exact tag. Tag the commit first.")
	}
	val currentVersion = currentVersionProp.get()
	if (currentVersion.contains('-') && !allowQualifiedVersionProp.get() && !reactorConfig.value("reactor.publish.allow-prerelease", "false").toBoolean()) {
		throw GradleException("Refusing to publish '$moduleName': version '$currentVersion' has a qualifier.")
	}
}

tasks.matching {
	it.name == "publish" || it.name == "publishToMavenLocal" || it.name.startsWith("publishMavenPublication")
}.configureEach {
	doFirst {
		if (reactorViewKind == ReactorViewKind.SHARED) {
			throw GradleException(
				"Refusing to publish '$moduleName': shared view (${ReactorConfig.KEY_VIEW}=$reactorView) is read-only. " +
					"Use a worktree clone for local development or a release-tag view/reactor for a release."
			)
		}
	}
}

/// Remote publication requires configured publish tasks, an exact tag, and a clean tree; publishToMavenLocal stays available.
tasks.matching { it is PublishToMavenRepository || it.name == "publish" }.configureEach {
	doFirst {
		verifyRemotePublishGates()
		afterPublishGates.forEach { it.invoke() }
		if (this is PublishToMavenRepository) {
			remoteCredentialConfigurators[repository.name]?.invoke()
		}
	}
}

afterEvaluate {
	publishGateTasks.forEach { gateName ->
		if (tasks.findByName(gateName) != null) {
			tasks.matching { it is PublishToMavenRepository || it.name == "publish" }.configureEach {
				dependsOn(gateName)
			}
		}
	}
}

publishing {
	publications {
		create<MavenPublication>("maven") {
			artifactId = publishedArtifactId
			from(components["java"])
			versionMapping {
				usage("java-api") { fromResolutionOf("runtimeClasspath") }
				usage("java-runtime") { fromResolutionResult() }
			}

			pom {
				name.set(project.name)
				description.set(project.description ?: "$reactorDescriptionPrefix${project.name}")
				url.set("$reactorVendorUrl/${project.name}")
				licenses { license { name.set(reactorLicenseName); url.set(reactorLicenseUrl) } }
				developers { developer { id.set(reactorDeveloperId); name.set(reactorDeveloperName); email.set(reactorDeveloperEmail) } }
				val scmBase = reactorConfig.value(ReactorConfig.KEY_SCM_URL, "").trimEnd('/')
				val moduleScm = reactorConfig.value(
					"${ReactorConfig.KEY_SCM_URL}.${project.name}",
					if (scmBase.isBlank()) "$reactorVendorUrl/${project.name}" else "$scmBase/${project.name}"
				)
				val baseConnection = reactorConfig.value("reactor.scm.connection", "").trimEnd('/')
				val baseDeveloper = reactorConfig.value("reactor.scm.developer.connection", "").trimEnd('/')
				scm {
					url.set(moduleScm)
					connection.set(reactorConfig.value("reactor.scm.connection.${project.name}", if (baseConnection.isBlank()) "scm:git:$moduleScm.git" else "$baseConnection/${project.name}.git"))
					developerConnection.set(reactorConfig.value("reactor.scm.developer.connection.${project.name}", if (baseDeveloper.isBlank()) "scm:git:$moduleScm.git" else "$baseDeveloper/${project.name}.git"))
				}
			}

			if (artifactSuffix.isNotEmpty()) {
				pom.withXml {
					val dependencies = (asNode().get("dependencies") as? NodeList)?.filterIsInstance<Node>()?.firstOrNull() ?: return@withXml
					(dependencies.get("dependency") as? NodeList)?.filterIsInstance<Node>()?.forEach { dependency ->
						val group = ((dependency.get("groupId") as? NodeList)?.firstOrNull() as? Node)?.text()
						val artifact = (dependency.get("artifactId") as? NodeList)?.firstOrNull() as? Node
						if (group == currentGroupProp.get() && artifact != null && !artifact.text().endsWith(artifactSuffix)) {
							artifact.setValue("${artifact.text()}$artifactSuffix")
						}
					}
				}
			}
		}
	}
}

signingExt.sign(publishing.publications["maven"])

tasks.withType<Sign>().configureEach {
	onlyIf { remoteSignActive.get() }
	doFirst {
		verifyRemotePublishGates()
		afterPublishGates.forEach { it.invoke() }
		val secrets = ReactorSecrets.load(buildRootDir, rootReactorConfig, rootLogger)
		val signingKey = secrets.required("signing.key")
		val signingPassword = secrets.optional("signing.password")
		if (signingKey.isBlank()) {
			throw GradleException("Refusing to publish '$moduleName': signing.key is not set in the configured secrets file.")
		}
		val configured = try {
			signingExt.useInMemoryPgpKeys(signingKey, signingPassword)
			signingExt.signatory?.also {
				/// Force eager key parsing and passphrase decryption so bad keys fail here with sanitized errors.
				it.sign(ByteArrayInputStream(ByteArray(0)))
			}
		} catch (e: Exception) {
			val sanitized = (e.message ?: e.javaClass.simpleName)
				.replace(signingKey, "<redacted>")
				.let { msg -> if (signingPassword.isNotBlank()) msg.replace(signingPassword, "<redacted>") else msg }
			throw GradleException("Refusing to publish '$moduleName': invalid PGP signing key or passphrase ($sanitized).")
		} ?: throw GradleException("Refusing to publish '$moduleName': failed to initialize in-memory PGP signatory from signing.key.")
		signatory = configured
	}
}

fun registerRemoteRepo(
	repoName: String,
	repoUrl: String,
	allowInsecureKey: String,
	credentialPrefix: String
) {
	var creds: PasswordCredentials? = null
	publishing.repositories.maven {
		name = repoName
		url = uri(repoUrl)
		isAllowInsecureProtocol = reactorConfig.value(allowInsecureKey, "false").toBoolean()
		credentials {
			creds = this
			username = ""
			password = ""
		}
	}
	/// Invoked from the matching PublishToMavenRepository task's doFirst after gates pass.
	remoteCredentialConfigurators[repoName] = {
		val secrets = ReactorSecrets.load(buildRootDir, rootReactorConfig, rootLogger)
		val username = secrets.required("$credentialPrefix.username")
		val password = secrets.required("$credentialPrefix.password")
		if (username.isBlank() || password.isBlank()) {
			throw GradleException(
				"Refusing to publish '$moduleName' to the $repoName repository: $credentialPrefix.username/password are not set in the configured secrets file."
			)
		}
		creds?.username = username
		creds?.password = password
	}
}

if (backportBuild) {
	tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }

	val backportUrl = reactorConfig.value("reactor.publish.backport.url", "").trim()
	if (backportUrl.isNotBlank()) {
		registerRemoteRepo(
			repoName = "backport",
			repoUrl = backportUrl,
			allowInsecureKey = "reactor.publish.backport.allow-insecure",
			credentialPrefix = "reactor.publish.backport"
		)
	}
} else if (centralUrl.isNotBlank()) {
	registerRemoteRepo(
		repoName = "central",
		repoUrl = centralUrl,
		allowInsecureKey = "reactor.publish.central.allow-insecure",
		credentialPrefix = "central.portal"
	)
}

afterEvaluate {
	val extraName = project.extraString("bundledLicenseName")
	val extraUrl = project.extraString("bundledLicenseUrl")
	if (extraName != null && extraUrl != null) {
		publishing.publications.named<MavenPublication>("maven") {
			pom.licenses {
				license {
					name.set(extraName)
					url.set(extraUrl)
					project.extraString("bundledLicenseComments")?.let { comments.set(it) }
				}
			}
		}
	}

	if (project.extraBoolean("buildTestJar")) {
		val testJar = tasks.register<Jar>("testJar") {
			group = "build"
			description = "Assembles a JAR containing the test classes"
			archiveClassifier.set("tests")
			from(sourceSets["test"].output)
		}
		configurations.maybeCreate("testArtifacts").apply {
			isCanBeResolved = false
			isCanBeConsumed = true
			outgoing.artifact(testJar)
		}
		tasks.named("assemble") { dependsOn(testJar) }
	}
}

tasks.register("recordReleaseToManifest") {
	group = "publishing"
	val manifestDir = rootProject.layout.projectDirectory.dir(reactorConfig.value(ReactorConfig.KEY_MANIFEST_DIR, "manifests"))
	onlyIf {
		isOssProp.get() &&
			reactorConfig.value("reactor.publish.record-manifest", "false").toBoolean() &&
			reactorViewKind == ReactorViewKind.REACTOR &&
			(!requireTag || moduleGitRepo.isClean() && moduleGitRepo.releaseInfo(moduleName, targetJdk, configuredTagFormat).let { it.tagProblem == null && it.exactTag != null })
	}

	doLast {
		val versionsDir = manifestDir.dir("versions").asFile.apply { mkdirs() }
		val changelogDir = manifestDir.dir("changelogs").asFile.apply { mkdirs() }

		val currentVersion = currentVersionProp.get()
		val propsFile = File(versionsDir, "$publishedArtifactId.properties")
		val latestManifest = manifestDir.asFile.listFiles()
			?.filter { it.name.startsWith("manifest-") && it.name.endsWith(".toml") }
			?.maxByOrNull { it.lastModified() }
			?.name?.removePrefix("manifest-")?.removeSuffix(".toml") ?: "none"

		val existingLines = if (propsFile.exists()) propsFile.readLines() else emptyList()
		val lastManifestTimestamp = existingLines.lastOrNull()?.split("=")?.getOrNull(1)
		val newEntry = "$currentVersion=$latestManifest"

		val changelogText = if (!lastManifestTimestamp.isNullOrBlank() && lastManifestTimestamp != "none") {
			val lastManifestFile = File(manifestDir.asFile, "manifest-$lastManifestTimestamp.toml")
			if (!lastManifestFile.isFile) {
				"Previous manifest not found."
			} else {
				val lastSha = TomlDocument.read(lastManifestFile).get(moduleName, "commit")
				if (lastSha != null) {
					moduleGitRepo.runOrNull("log", "$lastSha..${ReactorConfig.HEAD}", "--oneline", "--no-merges").orEmpty()
				} else "Previous commit not found."
			}
		} else "Initial release."

		File(changelogDir, "$publishedArtifactId-$currentVersion.txt").writeText(
			"Release: $currentVersion\nDate: ${LocalDateTime.now()}\nBase Manifest: $lastManifestTimestamp\n-------------------------------------------\n$changelogText"
		)

		if (existingLines.none { it.trim() == newEntry }) {
			propsFile.appendText("$newEntry\n")
			println("[RECORD] Release recorded and changelog generated for: $newEntry")
		} else {
			println("[INFO] Release $currentVersion already indexed for manifest $latestManifest. Skipping.")
		}
	}
}

if (reactorConfig.value("reactor.publish.record-manifest", "false").toBoolean()) {
	tasks.named("publish") { finalizedBy("recordReleaseToManifest") }
}
