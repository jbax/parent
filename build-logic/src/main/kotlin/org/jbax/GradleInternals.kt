package org.jbax

import org.gradle.api.invocation.*
import org.gradle.api.tasks.testing.*
import org.gradle.plugins.signing.signatory.*
import org.gradle.plugins.signing.signatory.pgp.*
import java.lang.reflect.*

/// Quarantined reflective access to Gradle/Kotlin internals so future Gradle upgrades have one small audit surface.

/// Reads an internal `StartParameter` boolean option (e.g. `getConfigurationCache`) via reflection.
internal fun startParameterOptionBoolean(gradle: Gradle, getterName: String): Boolean? = runCatching {
	val sp = gradle.startParameter
	val valueObj = sp.javaClass.getMethod(getterName).invoke(sp) ?: return@runCatching null
	val getMethod = generateSequence<Class<*>>(valueObj.javaClass) { it.superclass }
		.mapNotNull { cls -> runCatching { cls.getDeclaredMethod("get") }.getOrNull()?.takeIf { Modifier.isPublic(cls.modifiers) && Modifier.isPublic(it.modifiers) } }
		.firstOrNull() ?: valueObj.javaClass.getMethod("get")
	getMethod.invoke(valueObj) as? Boolean
}.getOrNull()

/// True when Gradle configuration cache was requested (`--configuration-cache` or `org.gradle.configuration-cache=true`).
internal fun isConfigurationCacheRequested(gradle: Gradle): Boolean =
	startParameterOptionBoolean(gradle, "getConfigurationCache") == true

/// True when the current build is running without a reusable Gradle daemon (`--no-daemon` or `-Dorg.gradle.daemon=false`).
internal fun isSingleUseDaemon(gradle: Gradle, systemPropertyLookup: (String) -> String? = System::getProperty): Boolean {
	val daemonProp = gradle.startParameter.systemPropertiesArgs["org.gradle.daemon"] ?: systemPropertyLookup("org.gradle.daemon")
	if (daemonProp?.trim().equals("false", ignoreCase = true)) return true
	return runCatching {
		val loader = gradle.javaClass.classLoader
		val gradleInternal = Class.forName("org.gradle.api.internal.GradleInternal", false, loader)
		val serviceRegistry = Class.forName("org.gradle.internal.service.ServiceRegistry", false, loader)
		val scanInfoClass = Class.forName("org.gradle.launcher.daemon.server.scaninfo.DaemonScanInfo", false, loader)
		val services = gradleInternal.getMethod("getServices").invoke(gradle)
		val scanInfo = serviceRegistry.getMethod("find", Type::class.java).invoke(services, scanInfoClass)
		if (scanInfo != null) scanInfoClass.getMethod("isSingleUse").invoke(scanInfo) as? Boolean ?: false else false
	}.getOrDefault(false)
}

/// Reads Gradle's internal CLI `--tests` patterns from `DefaultTestFilter`, returning empty when unavailable.
internal fun commandLineTestIncludePatterns(filter: TestFilter): Collection<*> = runCatching {
	filter.javaClass.methods.firstOrNull { it.name == "getCommandLineIncludePatterns" && it.parameterCount == 0 }?.invoke(filter) as? Collection<*>
}.getOrNull().orEmpty()

/// Invokes `kotlin.jvmToolchain(targetJdk)` reflectively so `java-conventions` does not depend on the Kotlin Gradle plugin at compile time.
internal fun configureKotlinJvmToolchain(kotlinExt: Any, targetJdk: Int) {
	val jvmToolchainMethod = kotlinExt.javaClass.methods.firstOrNull { m ->
		m.name == "jvmToolchain" && m.parameterCount == 1 && (m.parameterTypes[0] == Int::class.javaPrimitiveType || m.parameterTypes[0] == Int::class.javaObjectType)
	}
	jvmToolchainMethod?.invoke(kotlinExt, targetJdk)
}

/// Constructs an in-memory PGP [Signatory] without touching `Project` or `SigningExtension` (configuration-cache safe).
internal fun createInMemoryPgpSignatory(signingKey: String, signingPassword: String): Signatory {
	val factory = PgpSignatoryFactory()
	val loader = factory.javaClass.classLoader
	val utilClass = Class.forName("org.gradle.plugins.signing.signatory.internal.pgp.PgpSignatoryUtil", false, loader)
	val secretKeyClass = Class.forName("org.bouncycastle.openpgp.PGPSecretKey", false, loader)
	val parseMethod = utilClass.getMethod("parseSecretKey", String::class.java, String::class.java)
	val createMethod = PgpSignatoryFactory::class.java.getMethod("createSignatory", String::class.java, secretKeyClass, String::class.java)
	val secretKey = try {
		parseMethod.invoke(null, null, signingKey)
	} catch (e: InvocationTargetException) {
		throw e.targetException
	}
	return try {
		createMethod.invoke(factory, "default", secretKey, signingPassword) as Signatory
	} catch (e: InvocationTargetException) {
		throw e.targetException
	}
}
