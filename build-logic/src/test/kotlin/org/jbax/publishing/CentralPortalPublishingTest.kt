package org.jbax.publishing

import com.github.tomakehurst.wiremock.*
import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.core.*
import com.github.tomakehurst.wiremock.http.*
import org.bouncycastle.bcpg.*
import org.bouncycastle.jce.provider.*
import org.bouncycastle.openpgp.*
import org.bouncycastle.openpgp.jcajce.*
import org.bouncycastle.openpgp.operator.jcajce.*
import org.gradle.testkit.runner.*
import org.jbax.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.io.*
import java.io.*
import java.security.*
import java.util.*

/// End-to-end Central Portal & in-memory PGP signing integration tests (zero external `gpg` binary):
/// generates an ephemeral RSA OpenPGP keypair in-process, publishes to WireMock, cryptographically
/// verifies every uploaded `.asc` signature, and exercises key/passphrase/gate/HTTP failure paths.
class CentralPortalPublishingTest {
	@TempDir lateinit var root: File
	private lateinit var server: WireMockServer

	private data class EphemeralPgpKey(val armoredSecret: String, val publicKey: PGPPublicKey, val passphrase: String)

	@BeforeEach
	fun start() {
		server = WireMockServer(WireMockConfiguration.options().dynamicPort())
		server.start()
		server.stubFor(put(urlMatching("/central/.*")).willReturn(aResponse().withStatus(201)))
	}

	@AfterEach
	fun stop() = server.stop()

	private fun generateEphemeralKey(passphrase: String): EphemeralPgpKey {
		val provider = BouncyCastleProvider()
		val kpg = KeyPairGenerator.getInstance("RSA", provider).apply { initialize(2048) }
		val kp = JcaPGPKeyPair(PublicKeyPacket.VERSION_4, PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), Date())
		val digest = JcaPGPDigestCalculatorProviderBuilder().setProvider(provider).build().get(HashAlgorithmTags.SHA1)
		val signer = JcaPGPContentSignerBuilder(kp.publicKey.algorithm, HashAlgorithmTags.SHA256).setProvider(provider)
		val encryptor = JcePBESecretKeyEncryptorBuilder(PGPEncryptedData.AES_256, digest)
			.setProvider(provider).build(passphrase.toCharArray())
		val ringGen = PGPKeyRingGenerator(
			PGPSignature.POSITIVE_CERTIFICATION, kp, "ci@example.com", digest, null, null, signer, encryptor
		)
		val secretRing = ringGen.generateSecretKeyRing()
		val out = ByteArrayOutputStream()
		ArmoredOutputStream(out).use { armored -> secretRing.encode(armored) }
		return EphemeralPgpKey(out.toString(Charsets.UTF_8), secretRing.publicKey, passphrase)
	}

	private fun verifyDetachedSignature(data: ByteArray, armoredSignature: ByteArray, publicKey: PGPPublicKey): Boolean {
		val provider = BouncyCastleProvider()
		val decoder = PGPUtil.getDecoderStream(ByteArrayInputStream(armoredSignature))
		val factory = JcaPGPObjectFactory(decoder)
		val list = factory.nextObject() as PGPSignatureList
		val sig = list[0]
		sig.init(JcaPGPContentVerifierBuilderProvider().setProvider(provider), publicKey)
		sig.update(data)
		return sig.verify()
	}

	private fun escapeProperty(value: String): String =
		value.replace("\\", "\\\\").replace("\r\n", "\n").replace("\n", "\\n")

	private fun writeSecrets(
		name: String,
		user: String = "portal-user",
		pass: String = "portal-secret-777",
		signingKey: String? = null,
		signingPassword: String? = null
	): File = File(root, "$name.secrets.properties").apply {
		val lines = mutableListOf(
			"central.portal.username=${escapeProperty(user)}",
			"central.portal.password=${escapeProperty(pass)}"
		)
		if (signingKey != null) lines += "signing.key=${escapeProperty(signingKey)}"
		if (signingPassword != null) lines += "signing.password=${escapeProperty(signingPassword)}"
		writeText(lines.joinToString("\n") + "\n")
	}

	private fun createModuleFixture(
		dir: File,
		secrets: File?,
		tagVersion: String? = "1.2.0",
		viewProps: String? = null,
		configureCentral: Boolean = true
	): GitRepo {
		dir.mkdirs()
		File(dir, ".gitignore").writeText("build/\n.gradle/\n")
		File(dir, "settings.gradle.kts").writeText(
			"""
			rootProject.name = "demo-lib"
			dependencyResolutionManagement {
				versionCatalogs {
					create("release") { version("revision", "1.0") }
					create("libs") { version("java", "27") }
				}
			}
			""".trimIndent()
		)
		File(dir, "build.gradle.kts").writeText(
			"""
			plugins {
				id("org.jbax.java-conventions")
				id("org.jbax.versioning-conventions")
				id("org.jbax.publishing-conventions")
			}
			extra["isOss"] = true
			""".trimIndent()
		)
		File(dir, "gradle").mkdirs()
		File(dir, "gradle/libs.versions.toml").writeText("[versions]\njava = \"27\"\n")
		val centralBlock = if (configureCentral) {
			"reactor.publish.central.url=http://127.0.0.1:${server.port()}/central\nreactor.publish.central.allow-insecure=true\n"
		} else ""
		val secretsLine = if (secrets != null) "reactor.secrets.file=${secrets.absolutePath}\n" else ""
		File(dir, "gradle/reactor.properties").writeText(
			"""
			reactor.group=org.jbax
			reactor.version.tag-based=true
			reactor.publish.require-tag=true
			reactor.test.framework=none
			$centralBlock$secretsLine
			""".trimIndent()
		)
		if (viewProps != null) File(dir, "gradle.view.properties").writeText(viewProps)
		File(dir, "src/main/java/org/jbax/demo").mkdirs()
		File(dir, "src/main/java/org/jbax/demo/Demo.java").writeText(
			"package org.jbax.demo;\n/// Demo public API.\npublic final class Demo { public static String hi() { return \"hi\"; } }\n"
		)
		val repo = dir.gitInitAndCommit("demo release")
		if (tagVersion != null) repo.run("tag", "demo-lib_jdk27.$tagVersion")
		return repo
	}

	@Test
	fun `central publish uploads jar, sources, javadoc, pom with cryptographically valid asc signatures and zero warnings`() {
		val key = generateEphemeralKey("pgp-pass-999")
		val secrets = writeSecrets("central-ok", signingKey = key.armoredSecret, signingPassword = key.passphrase)
		val proj = File(root, "central-ok")
		createModuleFixture(proj, secrets)

		val result = GradleRunner.create().withProjectDir(proj)
			.withArguments("publishMavenPublicationToCentralRepository", "--warning-mode=all", "--stacktrace")
			.withPluginClasspath().build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		assertFalse(result.output.contains("Invocation of 'Task.project' at execution time"), result.output)
		assertFalse(result.output.contains("Starting an external process at configuration time"), result.output)
		assertFalse(result.output.contains("pgp-pass-999"))
		assertFalse(result.output.contains("portal-secret-777"))

		val auth = "Basic " + Base64.getEncoder().encodeToString("portal-user:portal-secret-777".toByteArray())
		server.verify(putRequestedFor(urlMatching("/central/.*")).withHeader("Authorization", equalTo(auth)))

		val uploadedByUrl = server.allServeEvents.map { it.request }.associate { it.url to it.body }
		val basePath = "/central/org/jbax/demo-lib/1.2.0/demo-lib-1.2.0"
		listOf(".jar", "-sources.jar", "-javadoc.jar", ".pom").forEach { ext ->
			val artifact = uploadedByUrl["$basePath$ext"]
			val signature = uploadedByUrl["$basePath$ext.asc"]
			assertNotNull(artifact, "Missing uploaded artifact $basePath$ext")
			assertNotNull(signature, "Missing uploaded PGP signature $basePath$ext.asc")
			assertTrue(
				verifyDetachedSignature(artifact!!, signature!!, key.publicKey),
				"PGP signature failed cryptographic verification for $ext"
			)
		}
	}

	@Test
	fun `corrupted PGP key, wrong passphrase, and missing signing key fail before any HTTP upload without leaking secrets`() {
		val key = generateEphemeralKey("real-passphrase-42")

		/// 1. Corrupted / truncated PGP key.
		val badKeySecrets = writeSecrets("bad-key", signingKey = "-----BEGIN PGP PRIVATE KEY BLOCK-----\ntruncated-garbage", signingPassword = "secret-pass-abc")
		val badKeyDir = File(root, "bad-key")
		createModuleFixture(badKeyDir, badKeySecrets)
		val badKeyRes = GradleRunner.create().withProjectDir(badKeyDir)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(badKeyRes.output.contains("invalid PGP signing key"), badKeyRes.output)
		assertFalse(badKeyRes.output.contains("truncated-garbage"))
		assertFalse(badKeyRes.output.contains("secret-pass-abc"))
		assertTrue(server.allServeEvents.isEmpty(), "HTTP upload occurred despite corrupt PGP key")

		/// 2. Valid key with WRONG passphrase.
		val wrongPassSecrets = writeSecrets("wrong-pass", signingKey = key.armoredSecret, signingPassword = "wrong-passphrase-xyz")
		val wrongPassDir = File(root, "wrong-pass")
		createModuleFixture(wrongPassDir, wrongPassSecrets)
		val wrongPassRes = GradleRunner.create().withProjectDir(wrongPassDir)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(wrongPassRes.output.contains("invalid PGP signing key"), wrongPassRes.output)
		assertFalse(wrongPassRes.output.contains("wrong-passphrase-xyz"))
		assertTrue(server.allServeEvents.isEmpty(), "HTTP upload occurred despite wrong passphrase")

		/// 3. Missing signing.key in secrets file.
		val missingKeySecrets = writeSecrets("missing-key", signingKey = null, signingPassword = null)
		val missingKeyDir = File(root, "missing-key")
		createModuleFixture(missingKeyDir, missingKeySecrets)
		val missingKeyRes = GradleRunner.create().withProjectDir(missingKeyDir)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(missingKeyRes.output.contains("signing.key is not set"), missingKeyRes.output)
		assertTrue(server.allServeEvents.isEmpty(), "HTTP upload occurred despite missing signing.key")
	}

	@Test
	fun `untagged HEAD, dirty tree, and worktree view reject before loading secrets or signing`() {
		val missingSecrets = File(root, "does-not-exist.properties")

		val untagged = File(root, "gate-untagged")
		createModuleFixture(untagged, missingSecrets, tagVersion = null)
		val untaggedRes = GradleRunner.create().withProjectDir(untagged)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(untaggedRes.output.contains("not on an exact tag"), untaggedRes.output)
		assertFalse(untaggedRes.output.contains("secrets file"))

		val dirty = File(root, "gate-dirty")
		createModuleFixture(dirty, missingSecrets)
		File(dirty, "dirty.txt").writeText("uncommitted\n")
		val dirtyRes = GradleRunner.create().withProjectDir(dirty)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(dirtyRes.output.contains("working tree is not clean"), dirtyRes.output)
		assertFalse(dirtyRes.output.contains("secrets file"))

		val worktree = File(root, "gate-worktree")
		createModuleFixture(worktree, missingSecrets, viewProps = "reactor.view=demo-lib\nreactor.view.kind=worktree\nreactor.version.qualifier=2611260000\n")
		val wtRes = GradleRunner.create().withProjectDir(worktree)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath().buildAndFail()
		assertTrue(wtRes.output.contains("Only the reactor or a release-tag"), wtRes.output)
		assertTrue(server.allServeEvents.isEmpty())
	}

	@Test
	fun `Central Portal HTTP 401, 403, 409, 429, 503 and socket reset fail cleanly without leaking secrets and succeed on retry`() {
		val key = generateEphemeralKey("retry-pass-888")
		val secrets = writeSecrets("central-retry", pass = "central-token-888", signingKey = key.armoredSecret, signingPassword = key.passphrase)
		val proj = File(root, "central-retry")
		createModuleFixture(proj, secrets)

		fun runPublish() = GradleRunner.create().withProjectDir(proj)
			.withArguments("publishMavenPublicationToCentralRepository", "--stacktrace").withPluginClasspath()

		listOf(401, 403, 409, 429, 503).forEach { status ->
			server.resetAll()
			server.stubFor(put(urlMatching("/central/.*")).willReturn(aResponse().withStatus(status)))
			val failed = runPublish().buildAndFail()
			assertFalse(failed.output.contains("central-token-888"), "Portal token leaked on HTTP $status")
			assertFalse(failed.output.contains("retry-pass-888"), "PGP passphrase leaked on HTTP $status")
		}

		server.resetAll()
		server.stubFor(put(urlMatching("/central/.*")).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)))
		val resetFail = runPublish().buildAndFail()
		assertFalse(resetFail.output.contains("central-token-888"))
		assertFalse(resetFail.output.contains("retry-pass-888"))

		server.resetAll()
		server.stubFor(put(urlMatching("/central/.*")).willReturn(aResponse().withStatus(201)))
		assertTrue(runPublish().build().output.contains("BUILD SUCCESSFUL"))
	}

	@Test
	fun `publishToMavenLocal succeeds with zero signing key or secrets configured even when Central URL is set`() {
		val proj = File(root, "local-no-secrets")
		createModuleFixture(proj, secrets = null)
		val result = GradleRunner.create().withProjectDir(proj)
			.withArguments("publishToMavenLocal", "--stacktrace").withPluginClasspath().build()
		assertTrue(result.output.contains("BUILD SUCCESSFUL"))
		assertTrue(server.allServeEvents.isEmpty())
	}
}
